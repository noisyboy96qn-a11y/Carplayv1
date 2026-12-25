package com.otonoj1301.ytcar.dns;

import android.app.Application;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Installs the saved WebView-only DNS proxy before the app's first Activity creates a WebView. */
public final class DnsLifecycleApplication extends Application {
    private static final String TAG = "YTCar-NextDNS";
    private static final String PREFS = "ytcar_dns_settings";
    private static final String KEY_ENDPOINT = "dns_endpoint";

    @Override
    public void onCreate() {
        super.onCreate();

        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String endpoint = preferences.getString(KEY_ENDPOINT, "");
        if (DnsProxyManager.extractConfigId(endpoint) == null) return;

        CountDownLatch applied = new CountDownLatch(1);
        DnsProxyManager.apply(getApplicationContext(), endpoint, (success, message) -> {
            if (!success) Log.w(TAG, message);
            applied.countDown();
        });

        // ProxyController applies its configuration asynchronously. Wait briefly before
        // Android launches the first Activity/WebView so the first page uses the proxy.
        try {
            if (!applied.await(2500, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "WebView proxy setup is still pending during app startup.");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
