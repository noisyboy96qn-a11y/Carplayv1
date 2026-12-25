package com.otonoj1301.ytcar.dns;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HttpsURLConnection;

/**
 * Loopback HTTP CONNECT proxy. WebView sends its HTTP/HTTPS requests here;
 * the proxy resolves origin hostnames through the user's NextDNS profile.
 * It does not create a VPN interface or alter Android's DNS settings.
 */
public final class NextDnsHttpProxy implements Closeable {
    private static final String DOH_HOST = "dns.nextdns.io";
    private static final int DOH_TIMEOUT_MS = 7000;
    private static final int CONNECT_TIMEOUT_MS = 12000;
    private static final int MAX_HEADER_BYTES = 64 * 1024;

    private final String configId;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private static final int MAX_DNS_CACHE_ENTRIES = 512;
    private final Map<String, CacheEntry> dnsCache = new ConcurrentHashMap<>();
    private final Map<String, FutureTask<List<InetAddress>>> inFlightDns = new ConcurrentHashMap<>();

    // Bound concurrent sockets/threads so long-lived CONNECT tunnels cannot grow
    // the process without limit. Core threads may time out while the proxy is idle.
    private final ThreadPoolExecutor clients = new ThreadPoolExecutor(
            4, 32, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            runnable -> {
                Thread thread = new Thread(runnable, "YTCar-Proxy-Client");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService dnsQueries = Executors.newFixedThreadPool(8);
    private final ThreadPoolExecutor upstreamConnectors = new ThreadPoolExecutor(
            4, 16, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            runnable -> {
                Thread thread = new Thread(runnable, "YTCar-Proxy-Upstream");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());

    private ServerSocket serverSocket;
    private Thread acceptThread;

    private static final class CacheEntry {
        final List<InetAddress> addresses;
        final long expiresAt;
        CacheEntry(List<InetAddress> addresses, long expiresAt) {
            this.addresses = addresses;
            this.expiresAt = expiresAt;
        }
    }

    private static final class DnsTransportException extends IOException {
        DnsTransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class DnsServerException extends IOException {
        DnsServerException(String message) {
            super(message);
        }
    }

    private static final class DnsPolicyException extends IOException {
        DnsPolicyException(String message) {
            super(message);
        }
    }

    private static final class ProxyOverloadedException extends IOException {
        ProxyOverloadedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class DnsAnswer {
        final List<InetAddress> addresses = new ArrayList<>();
        final List<String> aliases = new ArrayList<>();
        long ttl = 3600;
    }

    private static final class NameResult {
        final String value;
        final int nextOffset;
        NameResult(String value, int nextOffset) {
            this.value = value;
            this.nextOffset = nextOffset;
        }
    }

    private static final class HostPort {
        final String host;
        final int port;
        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    public NextDnsHttpProxy(String configId) {
        this.configId = configId;
        clients.allowCoreThreadTimeOut(true);
        upstreamConnectors.allowCoreThreadTimeOut(true);
    }

    public synchronized int start() throws IOException {
        if (closed.get()) throw new IOException("Proxy has already been closed");
        if (serverSocket != null && serverSocket.isBound()) return serverSocket.getLocalPort();

        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0), 64);

        acceptThread = new Thread(this::acceptLoop, "YTCar-NextDNS-Proxy");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return serverSocket.getLocalPort();
    }

    public boolean isClosed() {
        return closed.get();
    }

    private void acceptLoop() {
        while (!closed.get()) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                try {
                    clients.execute(() -> handleClient(client));
                } catch (RejectedExecutionException overloaded) {
                    // Closing the socket would activate addDirect() and bypass NextDNS.
                    try {
                        BufferedOutputStream rejectedOutput =
                                new BufferedOutputStream(client.getOutputStream());
                        writeError(rejectedOutput, 503, "NextDNS proxy is busy");
                    } catch (IOException ignored) {
                    } finally {
                        try { client.close(); } catch (IOException ignored) {}
                    }
                }
            } catch (IOException error) {
                if (!closed.get()) {
                    // A transient accept error should not terminate the whole proxy.
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            } catch (RuntimeException ignored) {
                // Keep serving existing WebView connections.
            }
        }
    }

    private void handleClient(Socket client) {
        try (Socket clientSocket = client) {
            clientSocket.setSoTimeout(30000);
            BufferedInputStream input = new BufferedInputStream(clientSocket.getInputStream());
            BufferedOutputStream output = new BufferedOutputStream(clientSocket.getOutputStream());

            String requestLine = readLine(input, MAX_HEADER_BYTES);
            if (requestLine == null || requestLine.isEmpty()) return;

            List<String> headers = new ArrayList<>();
            int headerBytes = requestLine.length();
            String line;
            while ((line = readLine(input, MAX_HEADER_BYTES - headerBytes)) != null && !line.isEmpty()) {
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HEADER_BYTES) {
                    writeError(output, 431, "Request Header Fields Too Large");
                    return;
                }
                headers.add(line);
            }
            if (line == null) return;

            String[] parts = requestLine.split(" ", 3);
            if (parts.length != 3) {
                writeError(output, 400, "Bad Request");
                return;
            }

            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            if ("CONNECT".equals(method)) {
                HostPort authority = parseAuthority(target, 443);
                if (authority == null) {
                    writeError(output, 400, "Invalid CONNECT target");
                    return;
                }
                Socket upstream;
                try {
                    upstream = connect(authority.host, authority.port);
                } catch (DnsPolicyException blocked) {
                    writeError(output, 403, "Blocked by NextDNS");
                    return;
                } catch (ProxyOverloadedException overloaded) {
                    writeError(output, 503, "NextDNS proxy is busy");
                    return;
                }
                if (upstream == null) {
                    // Intentionally close without an HTTP response. ProxyConfig has
                    // an addDirect() fallback rule for unavailable proxy connections.
                    return;
                }
                try (Socket remote = upstream) {
                    output.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                    relayBidirectional(clientSocket, input, output, remote);
                }
                return;
            }

            URI uri = parseRequestUri(target, headers);
            if (uri == null || uri.getHost() == null) {
                writeError(output, 400, "Invalid HTTP request target");
                return;
            }

            String scheme = uri.getScheme() == null ? "http" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme)) {
                writeError(output, 400, "Use CONNECT for HTTPS requests");
                return;
            }
            String host = uri.getHost();
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            Socket upstream;
            try {
                upstream = connect(host, port);
            } catch (DnsPolicyException blocked) {
                writeError(output, 403, "Blocked by NextDNS");
                return;
            } catch (ProxyOverloadedException overloaded) {
                writeError(output, 503, "NextDNS proxy is busy");
                return;
            }
            if (upstream == null) {
                // Let the next DIRECT rule restore ordinary WebView connectivity.
                return;
            }

            try (Socket remote = upstream) {
                BufferedOutputStream upstreamOut = new BufferedOutputStream(remote.getOutputStream());
                BufferedInputStream upstreamIn = new BufferedInputStream(remote.getInputStream());

                boolean websocketUpgrade = hasHeader(headers, "upgrade", "websocket");
                String path = uri.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

                String rewritten = parts[0] + " " + path + " " + parts[2] + "\r\n";
                upstreamOut.write(rewritten.getBytes(StandardCharsets.ISO_8859_1));

                boolean hasExpect = hasHeaderPrefix(headers, "expect:");
                for (String header : headers) {
                    String lower = header.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("proxy-connection:") || lower.startsWith("proxy-authorization:") || lower.startsWith("expect:")) continue;
                    if (!websocketUpgrade && lower.startsWith("connection:")) continue;
                    upstreamOut.write((header + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                }
                if (!websocketUpgrade) {
                    upstreamOut.write("Connection: close\r\n".getBytes(StandardCharsets.US_ASCII));
                }
                upstreamOut.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                upstreamOut.flush();

                if (hasExpect) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    output.flush();
                }

                if (websocketUpgrade) {
                    relayBidirectional(clientSocket, input, output, remote);
                    return;
                }

                long contentLength = getContentLength(headers);
                boolean chunked = hasHeaderValue(headers, "transfer-encoding", "chunked");
                if (contentLength > 0) {
                    if (!copyExactly(input, upstreamOut, contentLength)) return;
                } else if (chunked) {
                    if (!copyChunked(input, upstreamOut)) return;
                }
                upstreamOut.flush();
                try { remote.shutdownOutput(); } catch (IOException ignored) {}

                copyUntilEof(upstreamIn, output);
                output.flush();
            }
        } catch (Exception ignored) {
            // A single malformed request or dropped connection must not stop the proxy.
        }
    }

    private Socket connect(String host, int port) throws DnsPolicyException, ProxyOverloadedException {
        List<InetAddress> nextDnsAddresses;
        try {
            nextDnsAddresses = resolve(host, 0);
        } catch (DnsPolicyException blocked) {
            throw blocked;
        } catch (Exception unavailable) {
            return null;
        }

        // Do not silently replace a valid NextDNS answer with a system-DNS answer.
        // If the resulting upstream is unreachable, closing the proxy socket allows
        // Chromium's configured addDirect() rule to recover normal connectivity.
        return connectAddresses(nextDnsAddresses, port);
    }

    private Socket connectAddresses(List<InetAddress> addresses, int port) throws ProxyOverloadedException {
        if (addresses == null || addresses.isEmpty()) return null;

        // Race a small set of A/AAAA results (Happy Eyeballs style) rather than
        // waiting up to 12 seconds for every unusable CDN address in sequence.
        final Object lock = new Object();
        final boolean[] accepting = new boolean[] {true};
        final Socket[] winner = new Socket[1];
        List<Future<?>> attempts = new ArrayList<>();
        int candidateCount = Math.min(4, addresses.size());

        for (int i = 0; i < candidateCount; i++) {
            final InetAddress address = addresses.get(i);
            try {
                attempts.add(upstreamConnectors.submit(() -> {
                    Socket socket = new Socket();
                    try {
                        socket.setTcpNoDelay(true);
                        socket.connect(new InetSocketAddress(address, port), 5000);
                        boolean keep;
                        synchronized (lock) {
                            keep = accepting[0] && winner[0] == null;
                            if (keep) winner[0] = socket;
                        }
                        if (!keep) {
                            try { socket.close(); } catch (IOException ignored) {}
                        }
                    } catch (IOException error) {
                        try { socket.close(); } catch (IOException ignored) {}
                    }
                }));
            } catch (RejectedExecutionException overloaded) {
                synchronized (lock) {
                    accepting[0] = false;
                }
                for (Future<?> attempt : attempts) attempt.cancel(true);
                throw new ProxyOverloadedException(
                        "NextDNS proxy reached its upstream connection limit", overloaded);
            }
        }

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5200);
        Socket connected;
        while (true) {
            synchronized (lock) {
                if (winner[0] != null) {
                    accepting[0] = false;
                    connected = winner[0];
                    break;
                }
                if (System.nanoTime() >= deadline) {
                    accepting[0] = false;
                    connected = winner[0];
                    break;
                }
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                synchronized (lock) {
                    accepting[0] = false;
                    connected = winner[0];
                }
                break;
            }
        }

        for (Future<?> attempt : attempts) attempt.cancel(true);
        return connected;
    }

    private void cacheDns(String host, CacheEntry entry) {
        long now = System.currentTimeMillis();
        if (dnsCache.size() >= MAX_DNS_CACHE_ENTRIES && !dnsCache.containsKey(host)) {
            dnsCache.entrySet().removeIf(item -> item.getValue().expiresAt <= now);
            if (dnsCache.size() >= MAX_DNS_CACHE_ENTRIES) {
                String oldestKey = null;
                long oldestExpiry = Long.MAX_VALUE;
                for (Map.Entry<String, CacheEntry> item : dnsCache.entrySet()) {
                    if (item.getValue().expiresAt < oldestExpiry) {
                        oldestExpiry = item.getValue().expiresAt;
                        oldestKey = item.getKey();
                    }
                }
                if (oldestKey != null) dnsCache.remove(oldestKey);
            }
        }
        dnsCache.put(host, entry);
    }

    private List<InetAddress> resolve(String host, int depth) throws IOException {
        if (depth > 5) throw new IOException("Too many DNS aliases");
        String normalized = stripBrackets(host).toLowerCase(Locale.ROOT);

        if (isIpLiteral(normalized)) {
            try {
                return Collections.singletonList(InetAddress.getByName(normalized));
            } catch (Exception e) {
                throw new IOException("Invalid IP literal", e);
            }
        }

        long now = System.currentTimeMillis();
        CacheEntry cached = dnsCache.get(normalized);
        if (cached != null && cached.expiresAt > now) {
            if (cached.addresses.isEmpty()) {
                throw new DnsPolicyException("Cached NextDNS negative answer for " + normalized);
            }
            return cached.addresses;
        }
        if (cached != null) dnsCache.remove(normalized, cached);

        // Coalesce simultaneous requests for the same hostname. A YouTube page can
        // create many parallel connections to one CDN host; only the first should query DoH.
        FutureTask<List<InetAddress>> candidate =
                new FutureTask<>(() -> resolveUncached(normalized, depth, now));
        FutureTask<List<InetAddress>> task = inFlightDns.putIfAbsent(normalized, candidate);
        if (task == null) {
            task = candidate;
            task.run();
        }

        try {
            return task.get(DOH_TIMEOUT_MS + 5000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            task.cancel(true);
            throw new DnsTransportException("Timed out resolving " + normalized, error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("DNS lookup interrupted", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof DnsPolicyException) throw (DnsPolicyException) cause;
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("DNS lookup failed for " + normalized, cause);
        } finally {
            if (task.isDone()) inFlightDns.remove(normalized, task);
        }
    }

    private List<InetAddress> resolveUncached(String normalized, int depth, long now) throws IOException {
        Future<DnsAnswer> aFuture = dnsQueries.submit(() -> queryDns(normalized, 1));
        Future<DnsAnswer> aaaaFuture = dnsQueries.submit(() -> queryDns(normalized, 28));

        DnsAnswer a = null;
        DnsAnswer aaaa = null;
        IOException aError = null;
        IOException aaaaError = null;

        try {
            a = aFuture.get(DOH_TIMEOUT_MS + 2000L, TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            aError = unwrapDnsError("A", error);
            aFuture.cancel(true);
        }
        try {
            aaaa = aaaaFuture.get(DOH_TIMEOUT_MS + 2000L, TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            aaaaError = unwrapDnsError("AAAA", error);
            aaaaFuture.cancel(true);
        }

        if (aError instanceof DnsPolicyException || aaaaError instanceof DnsPolicyException) {
            cacheDns(normalized, new CacheEntry(Collections.emptyList(), now + 60000L));
            throw new DnsPolicyException("NextDNS denied " + normalized);
        }

        // A valid answer from either family is enough to continue. If both DoH
        // requests failed at the transport/server level, retain the connectivity fallback.
        if (a == null && aaaa == null) {
            if (aError instanceof DnsTransportException || aError instanceof DnsServerException
                    || aaaaError instanceof DnsTransportException || aaaaError instanceof DnsServerException) {
                return resolveWithSystemDns(normalized, now);
            }
            throw aError != null ? aError : (aaaaError != null ? aaaaError
                    : new IOException("NextDNS returned no DNS answers"));
        }

        List<InetAddress> addresses = new ArrayList<>();
        if (a != null) addresses.addAll(a.addresses);
        if (aaaa != null) addresses.addAll(aaaa.addresses);

        long ttl;
        if (a != null && aaaa != null) ttl = Math.min(a.ttl, aaaa.ttl);
        else ttl = a != null ? a.ttl : aaaa.ttl;
        ttl = Math.max(15, Math.min(ttl, 3600));

        if (addresses.isEmpty()) {
            String alias = a != null && !a.aliases.isEmpty() ? a.aliases.get(0)
                    : (aaaa != null && !aaaa.aliases.isEmpty() ? aaaa.aliases.get(0) : null);
            if (alias != null && !alias.equalsIgnoreCase(normalized)) {
                List<InetAddress> result = resolve(alias, depth + 1);
                cacheDns(normalized, new CacheEntry(result, now + ttl * 1000L));
                return result;
            }

            if (aError != null || aaaaError != null) {
                return resolveWithSystemDns(normalized, now);
            }

            cacheDns(normalized, new CacheEntry(Collections.emptyList(), now + 15000L));
            throw new IOException("NextDNS returned no A/AAAA records for " + normalized);
        }

        // Treat the common all-zero sink addresses used by DNS block pages as a policy
        // denial so the DIRECT fallback cannot silently undo the user's NextDNS block.
        for (InetAddress address : addresses) {
            byte[] raw = address.getAddress();
            boolean allZero = true;
            for (byte value : raw) if (value != 0) { allZero = false; break; }
            if (allZero) {
                cacheDns(normalized, new CacheEntry(Collections.emptyList(), now + 60000L));
                throw new DnsPolicyException("NextDNS returned a null sink address for " + normalized);
            }
        }

        List<InetAddress> immutable = Collections.unmodifiableList(new ArrayList<>(addresses));
        cacheDns(normalized, new CacheEntry(immutable, now + ttl * 1000L));
        return immutable;
    }

    private static IOException unwrapDnsError(String recordType, Exception error) {
        if (error instanceof ExecutionException) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException) return (IOException) cause;
            return new IOException("NextDNS " + recordType + " query failed", cause);
        }
        if (error instanceof TimeoutException) {
            return new DnsTransportException("NextDNS " + recordType + " query timed out", error);
        }
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return new IOException("NextDNS " + recordType + " query interrupted", error);
        }
        if (error instanceof IOException) return (IOException) error;
        return new IOException("NextDNS " + recordType + " query failed", error);
    }

    private List<InetAddress> resolveWithSystemDns(String host, long now) throws IOException {
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved == null || resolved.length == 0) {
                throw new IOException("System DNS returned no addresses for " + host);
            }
            List<InetAddress> result = new ArrayList<>();
            Collections.addAll(result, resolved);
            List<InetAddress> immutable = Collections.unmodifiableList(result);
            cacheDns(host, new CacheEntry(immutable, now + 30000L));
            return immutable;
        } catch (IOException error) {
            throw new IOException("NextDNS DoH unavailable and system DNS fallback failed for " + host, error);
        }
    }

    private DnsAnswer queryDns(String host, int type) throws IOException {
        int id = (int) (System.nanoTime() & 0xffff);
        byte[] query = buildDnsQuery(host, type, id);
        URL url = new URL("https://" + DOH_HOST + "/" + configId);
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(DOH_TIMEOUT_MS);
        connection.setReadTimeout(DOH_TIMEOUT_MS);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Content-Type", "application/dns-message");
        connection.setRequestProperty("Accept", "application/dns-message");
        connection.setRequestProperty("Connection", "keep-alive");
        connection.setFixedLengthStreamingMode(query.length);

        boolean responseFullyConsumed = false;
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(query);
            } catch (IOException error) {
                throw new DnsTransportException("Could not connect to NextDNS DoH", error);
            }

            final int code;
            try {
                code = connection.getResponseCode();
            } catch (IOException error) {
                throw new DnsTransportException("No response from NextDNS DoH", error);
            }
            // Transient upstream/rate-limit responses may use the system resolver.
            if (code == 429 || code >= 500) {
                throw new DnsTransportException("NextDNS DoH temporarily returned HTTP " + code, null);
            }
            // Configuration/authentication errors do not silently bypass NextDNS.
            if (code != 200) throw new IOException("NextDNS DoH returned HTTP " + code);

            final byte[] response;
            try (InputStream in = connection.getInputStream()) {
                response = readAll(in, 65535);
                responseFullyConsumed = true;
            } catch (IOException error) {
                throw new DnsTransportException("Could not read NextDNS DoH response", error);
            }
            // Consume the full response and close the stream so the platform can reuse
            // the underlying TLS connection from its HTTP keep-alive pool.
            return parseDnsAnswer(response, id);
        } finally {
            // disconnect() on success prevents reuse of the connection pool.
            if (!responseFullyConsumed) connection.disconnect();
        }
    }

    private static byte[] buildDnsQuery(String host, int type, int id) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU16(out, id);
        writeU16(out, 0x0100); // recursion desired
        writeU16(out, 1);      // one question
        writeU16(out, 0);
        writeU16(out, 0);
        writeU16(out, 0);

        String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        for (String label : name.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            if (bytes.length == 0 || bytes.length > 63) throw new IOException("Invalid DNS label");
            out.write(bytes.length);
            out.write(bytes);
        }
        out.write(0);
        writeU16(out, type);
        writeU16(out, 1); // IN
        return out.toByteArray();
    }

    private static DnsAnswer parseDnsAnswer(byte[] message, int expectedId) throws IOException {
        if (message == null || message.length < 12) throw new IOException("Invalid DNS response");
        if (readU16(message, 0) != expectedId) throw new IOException("DNS transaction ID mismatch");
        int flags = readU16(message, 2);
        if ((flags & 0x8000) == 0) throw new IOException("Not a DNS response");
        int rcode = flags & 0x000f;
        if (rcode == 2) throw new DnsServerException("NextDNS returned SERVFAIL");
        if (rcode == 3 || rcode == 5) {
            throw new DnsPolicyException("NextDNS denied or did not resolve this hostname");
        }
        if (rcode != 0) throw new DnsServerException("NextDNS DNS response error " + rcode);

        int questions = readU16(message, 4);
        int answers = readU16(message, 6);
        int offset = 12;

        for (int i = 0; i < questions; i++) {
            NameResult name = readDnsName(message, offset);
            offset = name.nextOffset + 4;
            if (offset > message.length) throw new IOException("Truncated DNS question");
        }

        DnsAnswer result = new DnsAnswer();
        for (int i = 0; i < answers; i++) {
            NameResult name = readDnsName(message, offset);
            offset = name.nextOffset;
            if (offset + 10 > message.length) throw new IOException("Truncated DNS record");

            int type = readU16(message, offset);
            int recordClass = readU16(message, offset + 2);
            long ttl = readU32(message, offset + 4);
            int rdLength = readU16(message, offset + 8);
            offset += 10;
            if (rdLength < 0 || offset + rdLength > message.length) throw new IOException("Invalid DNS record length");

            if (recordClass == 1) {
                if (type == 1 && rdLength == 4) {
                    byte[] raw = new byte[4];
                    System.arraycopy(message, offset, raw, 0, 4);
                    result.addresses.add(InetAddress.getByAddress(raw));
                    result.ttl = Math.min(result.ttl, ttl);
                } else if (type == 28 && rdLength == 16) {
                    byte[] raw = new byte[16];
                    System.arraycopy(message, offset, raw, 0, 16);
                    result.addresses.add(InetAddress.getByAddress(raw));
                    result.ttl = Math.min(result.ttl, ttl);
                } else if (type == 5) {
                    NameResult alias = readDnsName(message, offset);
                    if (alias.value != null && !alias.value.isEmpty()) result.aliases.add(alias.value);
                    result.ttl = Math.min(result.ttl, ttl);
                }
            }
            offset += rdLength;
        }
        return result;
    }

    private static NameResult readDnsName(byte[] message, int start) throws IOException {
        StringBuilder name = new StringBuilder();
        int offset = start;
        int next = -1;
        int hops = 0;

        while (true) {
            if (offset < 0 || offset >= message.length || hops++ > 128) {
                throw new IOException("Malformed compressed DNS name");
            }
            int length = message[offset] & 0xff;
            if (length == 0) {
                if (next < 0) next = offset + 1;
                break;
            }
            if ((length & 0xc0) == 0xc0) {
                if (offset + 1 >= message.length) throw new IOException("Truncated DNS pointer");
                int pointer = ((length & 0x3f) << 8) | (message[offset + 1] & 0xff);
                if (next < 0) next = offset + 2;
                offset = pointer;
                continue;
            }
            if ((length & 0xc0) != 0 || offset + 1 + length > message.length) {
                throw new IOException("Invalid DNS label");
            }
            if (name.length() > 0) name.append('.');
            for (int i = 0; i < length; i++) {
                int value = message[offset + 1 + i] & 0xff;
                if (value < 33 || value > 126) throw new IOException("Unsupported DNS label byte");
                name.append((char) value);
            }
            offset += 1 + length;
        }
        return new NameResult(name.toString(), next);
    }

    private static byte[] readAll(InputStream in, int maximum) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = in.read(buffer)) != -1) {
            out.write(buffer, 0, count);
            if (out.size() > maximum) throw new IOException("Response too large");
        }
        return out.toByteArray();
    }

    private static void writeU16(OutputStream out, int value) throws IOException {
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    private static int readU16(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    private static long readU32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xff) << 24)
                | ((long) (data[offset + 1] & 0xff) << 16)
                | ((long) (data[offset + 2] & 0xff) << 8)
                | (long) (data[offset + 3] & 0xff);
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        return host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
    }

    private static String stripBrackets(String host) {
        if (host != null && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host == null ? "" : host;
    }

    private static HostPort parseAuthority(String authority, int defaultPort) {
        if (authority == null || authority.isEmpty()) return null;
        try {
            String host;
            int port = defaultPort;
            if (authority.startsWith("[")) {
                int end = authority.indexOf(']');
                if (end <= 1) return null;
                host = authority.substring(1, end);
                if (end + 1 < authority.length()) {
                    if (authority.charAt(end + 1) != ':') return null;
                    port = Integer.parseInt(authority.substring(end + 2));
                }
            } else {
                int colon = authority.lastIndexOf(':');
                if (colon > 0 && authority.indexOf(':') == colon) {
                    host = authority.substring(0, colon);
                    port = Integer.parseInt(authority.substring(colon + 1));
                } else {
                    host = authority;
                }
            }
            if (port < 1 || port > 65535 || host.isEmpty()) return null;
            return new HostPort(host, port);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static URI parseRequestUri(String target, List<String> headers) {
        try {
            URI uri = new URI(target);
            if (uri.isAbsolute()) return uri;
            String hostHeader = getHeader(headers, "host");
            if (hostHeader == null) return null;
            HostPort authority = parseAuthority(hostHeader, 80);
            if (authority == null) return null;
            URI relative = new URI(target);
            String path = relative.getPath();
            if (path == null || path.isEmpty()) path = "/";
            return new URI("http", null, authority.host, authority.port,
                    path, relative.getQuery(), null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String getHeader(List<String> headers, String name) {
        String prefix = name.toLowerCase(Locale.ROOT) + ":";
        for (String header : headers) {
            if (header.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return header.substring(header.indexOf(':') + 1).trim();
            }
        }
        return null;
    }

    private static boolean hasHeaderPrefix(List<String> headers, String prefix) {
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        for (String header : headers) if (header.toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) return true;
        return false;
    }

    private static boolean hasHeader(List<String> headers, String name, String expected) {
        String value = getHeader(headers, name);
        return value != null && value.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT));
    }

    private static boolean hasHeaderValue(List<String> headers, String name, String expected) {
        String value = getHeader(headers, name);
        return value != null && value.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT));
    }

    private static long getContentLength(List<String> headers) {
        try {
            String value = getHeader(headers, "content-length");
            return value == null ? 0 : Math.max(0, Long.parseLong(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String readLine(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (line.size() <= maximum) {
            int value = input.read();
            if (value == -1) return line.size() == 0 ? null : line.toString("ISO-8859-1");
            if (value == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') length--;
                return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
            }
            line.write(value);
        }
        throw new IOException("HTTP header line too long");
    }

    private static boolean copyExactly(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buffer = new byte[8192];
        long remaining = length;
        while (remaining > 0) {
            int count = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) return false;
            out.write(buffer, 0, count);
            remaining -= count;
        }
        return true;
    }

    private static boolean copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String sizeLine = readLine(in, 8192);
            if (sizeLine == null) return false;
            out.write((sizeLine + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String sizeToken = sizeLine.split(";", 2)[0].trim();
            long size;
            try { size = Long.parseLong(sizeToken, 16); }
            catch (Exception e) { return false; }

            if (size > 0) {
                if (!copyExactly(in, out, size)) return false;
                int cr = in.read();
                int lf = in.read();
                if (cr != '\r' || lf != '\n') return false;
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                continue;
            }

            String trailer;
            while ((trailer = readLine(in, 8192)) != null) {
                out.write((trailer + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                if (trailer.isEmpty()) break;
            }
            return trailer != null;
        }
    }

    private static void copyUntilEof(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int count;
        while ((count = in.read(buffer)) != -1) {
            out.write(buffer, 0, count);
            // Flush each tunnel chunk: CONNECT stays open for the life of TLS/HTTP2,
            // so waiting for EOF would otherwise buffer the first TLS response forever.
            out.flush();
        }
    }

    private static void relayBidirectional(Socket client, InputStream clientIn,
                                           OutputStream clientOut, Socket remote) throws IOException {
        // CONNECT tunnels can carry long-lived TLS/HTTP2/WebSocket sessions.
        // Do not impose the short header-read timeout on the tunnel itself.
        client.setSoTimeout(0);
        remote.setSoTimeout(0);
        InputStream remoteIn = remote.getInputStream();
        OutputStream remoteOut = remote.getOutputStream();

        Thread upload = new Thread(() -> {
            try {
                copyUntilEof(clientIn, remoteOut);
                remote.shutdownOutput();
            } catch (IOException ignored) {
                try { remote.shutdownOutput(); } catch (IOException ignoredAgain) {}
            }
        }, "YTCar-Proxy-Upload");

        Thread download = new Thread(() -> {
            try {
                copyUntilEof(remoteIn, clientOut);
                client.shutdownOutput();
            } catch (IOException ignored) {
                try { client.shutdownOutput(); } catch (IOException ignoredAgain) {}
            }
        }, "YTCar-Proxy-Download");

        upload.setDaemon(true);
        download.setDaemon(true);
        upload.start();
        download.start();

        try {
            upload.join();
            download.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Proxy tunnel interrupted", e);
        }
    }

    private static void writeError(OutputStream out, int code, String reason) {
        try {
            byte[] body = (reason + "\n").getBytes(StandardCharsets.US_ASCII);
            String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                    + "Connection: close\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        clients.shutdownNow();
        dnsQueries.shutdownNow();
        upstreamConnectors.shutdownNow();
        inFlightDns.values().forEach(task -> task.cancel(true));
        inFlightDns.clear();
        if (acceptThread != null) acceptThread.interrupt();
    }
}
