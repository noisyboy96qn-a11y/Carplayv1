package com.otonoj1301.ytcar.dns;

import android.content.Context;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DnsProxyManager {
    public interface Callback {
        void onComplete(boolean success, String message);
    }

    private static final ExecutorService CALLBACK_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "YTCar-ProxyController-Callback");
        thread.setDaemon(true);
        return thread;
    });
    private static final Object LOCK = new Object();

    private static NextDnsHttpProxy activeProxy;
    private static int generation = 0;
    private static boolean proxyApplied = false;

    private DnsProxyManager() {}

    public static String extractConfigId(String rawEndpoint) {
        if (rawEndpoint == null) return null;
        String value = rawEndpoint.trim();
        if (value.isEmpty()) return null;

        try {
            if (!value.contains("://")) value = "https://" + value;
            java.net.URI uri = new java.net.URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return null;
            if (uri.getUserInfo() != null || uri.getPort() != -1
                    || uri.getQuery() != null || uri.getFragment() != null) return null;

            String host = uri.getHost();
            if (host == null) return null;
            host = host.toLowerCase(java.util.Locale.ROOT);

            String configId;
            if (host.equals("dns.nextdns.io")) {
                String path = uri.getPath();
                if (path == null) return null;
                configId = path.replaceFirst("^/+", "").replaceFirst("/+$", "");
            } else if (host.endsWith(".dns.nextdns.io")) {
                configId = host.substring(0, host.length() - ".dns.nextdns.io".length());
            } else {
                return null;
            }

            if (!configId.matches("[a-z0-9]{4,32}")) return null;
            return configId;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static boolean isSupported() {
        try {
            return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void apply(Context context, String endpoint, Callback callback) {
        String configId = extractConfigId(endpoint);
        if (configId == null) {
            disable(context, callback);
            return;
        }

        if (!isSupported()) {
            complete(callback, false,
                    "Android System WebView chưa hỗ trợ Proxy Override; DNS tùy chỉnh chưa được áp dụng.");
            return;
        }

        final int requestGeneration;
        synchronized (LOCK) {
            requestGeneration = ++generation;
        }

        NextDnsHttpProxy next = new NextDnsHttpProxy(configId);
        try {
            int port = next.start();
            ProxyConfig config = new ProxyConfig.Builder()
                    .addProxyRule("127.0.0.1:" + port)
                    .addDirect()
                    .removeImplicitRules()
                    .build();

            ProxyController.getInstance().setProxyOverride(config, CALLBACK_EXECUTOR, () -> {
                NextDnsHttpProxy previous = null;
                boolean keep;
                synchronized (LOCK) {
                    keep = requestGeneration == generation;
                    if (keep) {
                        previous = activeProxy;
                        activeProxy = next;
                        proxyApplied = true;
                    }
                }
                if (!keep) {
                    next.close();
                    return;
                }
                if (previous != null && previous != next) previous.close();
                complete(callback, true, "NextDNS đang áp dụng cho WebView trong YTCar.");
            });
        } catch (Throwable error) {
            next.close();
            complete(callback, false, "Không thể bật DNS qua WebView proxy: " + safeMessage(error));
        }
    }

    public static void disable(Context context, Callback callback) {
        final int requestGeneration;
        final NextDnsHttpProxy previous;

        synchronized (LOCK) {
            requestGeneration = ++generation;
            previous = activeProxy;
            activeProxy = null;
            proxyApplied = false;
        }

        if (!isSupported()) {
            if (previous != null) previous.close();
            complete(callback, true, "DNS tùy chỉnh chưa được cấu hình.");
            return;
        }

        try {
            ProxyController.getInstance().clearProxyOverride(CALLBACK_EXECUTOR, () -> {
                boolean current;
                synchronized (LOCK) {
                    current = requestGeneration == generation;
                }
                if (previous != null) previous.close();
                if (current) complete(callback, true, "DNS tùy chỉnh đã được tắt.");
            });
        } catch (Throwable error) {
            if (previous != null) previous.close();
            complete(callback, false, "Không thể gỡ WebView proxy: " + safeMessage(error));
        }
    }

    public static boolean isProxyApplied() {
        synchronized (LOCK) {
            return proxyApplied && activeProxy != null && !activeProxy.isClosed();
        }
    }

    private static void complete(Callback callback, boolean success, String message) {
        if (callback != null) callback.onComplete(success, message);
    }

    private static String safeMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current != current.getCause()) current = current.getCause();
        String message = current.getMessage();
        return message == null || message.trim().isEmpty()
                ? current.getClass().getSimpleName() : message;
    }
}
