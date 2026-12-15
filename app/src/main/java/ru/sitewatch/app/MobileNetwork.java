package ru.sitewatch.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One cellular request per batch. Never retry a connection through the default network. */
final class MobileNetwork extends ConnectivityManager.NetworkCallback
        implements AutoCloseable, Probe.Opener {
    private static final int TIMEOUT = 20_000;
    private final ConnectivityManager manager;
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile Network selected;
    private volatile boolean lost;
    private boolean registered;

    MobileNetwork(Context context) {
        manager = context.getSystemService(ConnectivityManager.class);
    }

    // Worker thread only. No subscription identifiers or phone permissions.
    void acquire() throws InterruptedException {
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
        try {
            manager.requestNetwork(request, this, TIMEOUT);
            registered = true;
            if (!ready.await(TIMEOUT + 1000, TimeUnit.MILLISECONDS)) lost = true;
        } catch (RuntimeException denied) {
            lost = true;
        }
    }

    static boolean cellular(NetworkCapabilities caps) {
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    }

    // Android 8+ delivers the capabilities immediately after onAvailable.
    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        if (lost) return;
        if (selected == null && cellular(caps)) {
            selected = network;
            ready.countDown();
        } else if (network.equals(selected) && !cellular(caps)) {
            lost = true;
        }
    }

    @Override public void onLost(Network network) {
        if (network.equals(selected)) lost = true;
    }

    @Override public void onUnavailable() {
        lost = true;
        ready.countDown();
    }

    boolean available() {
        if (lost || selected == null) return false;
        try { return cellular(manager.getNetworkCapabilities(selected)); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override public URLConnection open(URL url) throws IOException {
        if (!available()) throw new IOException("Cellular connection unavailable");
        return selected.openConnection(url);
    }

    // The actual document and all intercepted HTTP(S) resources go through open().
    // Also restrict any auxiliary WebView sockets to the same network while rendering.
    PageShot.Result render(Context context, String url) {
        if (!available()) return new PageShot.Result(null, CheckSummary.LOST);
        Network previous = manager.getBoundNetworkForProcess();
        boolean bound = false;
        try {
            bound = manager.bindProcessToNetwork(selected);
            if (bound) {
                PageShot.Result shot = PageShot.render(context, url, this);
                return available() ? shot : new PageShot.Result(null, CheckSummary.LOST);
            }
        } catch (RuntimeException cannotRoute) {
            // A failed screenshot must not change the measured HTTP result.
        } finally {
            if (bound) manager.bindProcessToNetwork(previous);
        }
        return new PageShot.Result(null, "Для снимка не удалось выбрать мобильную сеть");
    }

    @Override public void close() {
        lost = true;
        if (registered) {
            try { manager.unregisterNetworkCallback(this); }
            catch (IllegalArgumentException alreadyReleased) { }
        }
    }
}
