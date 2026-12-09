package dev.twitchpatches.extension.ads;

import android.util.Base64;
import dev.twitchpatches.extension.ads.hls.HlsPlaylist;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Lurk fork: fetches a Twitch playlist through an HTTP proxy (for example a TTV LOL PRO proxy), as a last-resort
 * backup during an ad break. The request is tunnelled with CONNECT and TLS is verified against Twitch's host, so the
 * proxy sees only the Twitch host name, never the signed playlist URL or token. Only Twitch playlist URLs are sent.
 */
final class ProxyFetch {
    private static volatile Config config;
    private static volatile boolean parsed;

    private ProxyFetch() { }

    /** Replaced at patch time with the proxy from the patch option ("user:password@host:port" or "host:port"). */
    static String configured() { return null; }

    static boolean available() { return config() != null; }

    static String playlist(String url, String agent, long deadline) {
        Config proxy = config();
        if (proxy == null) return null;
        URI uri;
        try { uri = URI.create(url); } catch (IllegalArgumentException error) { return null; }
        if (!HlsPlaylist.twitchUri(uri) || !"https".equalsIgnoreCase(uri.getScheme())) { log("not a Twitch https URL"); return null; }
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 443;
        String key = host + ':' + port;
        String path = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        // A kept-alive tunnel saves the CONNECT and TLS round trips; if it went stale, retry once on a fresh one.
        ProxyConnection.Connection reused = take(key);
        if (reused != null) {
            try {
                ProxyConnection.Response response = reused.get(host, path, agent, deadline);
                if (response != null) return finish(key, reused, response);
            } catch (IOException | RuntimeException stale) { }
            reused.close();
        }
        ProxyConnection.Connection fresh = null;
        try {
            fresh = ProxyConnection.Connection.open(proxy, host, port, deadline);
            if (fresh == null) { log("tunnel closed"); return null; }
            ProxyConnection.Response response = fresh.get(host, path, agent, deadline);
            if (response == null) { fresh.close(); log("incomplete response"); return null; }
            return finish(key, fresh, response);
        } catch (IOException | RuntimeException error) {
            if (fresh != null) fresh.close();
            log(error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage()));
            return null;
        }
    }

    private static String finish(String key, ProxyConnection.Connection connection, ProxyConnection.Response response) {
        if (response.keepAlive) give(key, connection); else connection.close();
        if (response.status != 200) { log("status " + response.status); return null; }
        return response.body;
    }

    private static final Map<String, ProxyConnection.Connection> idle = new HashMap<>();

    private static synchronized ProxyConnection.Connection take(String key) {
        ProxyConnection.Connection connection = idle.remove(key);
        if (connection != null && System.nanoTime() - connection.lastUsed > TimeUnit.SECONDS.toNanos(40)) {
            connection.close(); return null;
        }
        return connection;
    }

    private static synchronized void give(String key, ProxyConnection.Connection connection) {
        connection.lastUsed = System.nanoTime();
        ProxyConnection.Connection previous = idle.put(key, connection);
        if (previous != null) previous.close();
        while (idle.size() > 4) idle.remove(idle.keySet().iterator().next()).close();
    }


    private static Config config() {
        if (!parsed) {
            synchronized (ProxyFetch.class) {
                if (!parsed) { config = Config.parse(configured()); parsed = true; }
            }
        }
        return config;
    }




    static void log(String category) { android.util.Log.i("TwitchPatchesAds", "Proxy backup: " + category); }

    static final class Config {
        final String host;
        final int port;
        final String authorization;

        private Config(String host, int port, String authorization) {
            this.host = host; this.port = port; this.authorization = authorization;
        }

        static Config parse(String value) {
            if (value == null || value.trim().isEmpty()) return null;
            String text = value.trim();
            int at = text.lastIndexOf('@');
            String credentials = at >= 0 ? text.substring(0, at) : null;
            String address = at >= 0 ? text.substring(at + 1) : text;
            int colon = address.lastIndexOf(':');
            if (colon <= 0) return null;
            try {
                int port = Integer.parseInt(address.substring(colon + 1));
                if (port <= 0 || port > 65535) return null;
                String auth = credentials == null ? null : Base64.encodeToString(
                        credentials.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                return new Config(address.substring(0, colon), port, auth);
            } catch (NumberFormatException error) { return null; }
        }
    }
}
