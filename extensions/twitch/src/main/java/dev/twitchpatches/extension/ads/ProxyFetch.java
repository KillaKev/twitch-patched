package dev.twitchpatches.extension.ads;

import android.util.Base64;
import dev.twitchpatches.extension.ads.hls.HlsPlaylist;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Lurk fork: fetches a Twitch playlist through an HTTP proxy (for example a TTV LOL PRO proxy), as a last-resort
 * backup during an ad break. The request is tunnelled with CONNECT and TLS is verified against Twitch's host, so the
 * proxy sees only the Twitch host name, never the signed playlist URL or token. Only Twitch playlist URLs are sent.
 */
final class ProxyFetch {
    private static final int LIMIT = 1 << 20;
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
        Connection reused = take(key);
        if (reused != null) {
            try {
                Response response = reused.get(host, path, agent, deadline);
                if (response != null) return finish(key, reused, response);
            } catch (IOException | RuntimeException stale) { }
            reused.close();
        }
        Connection fresh = null;
        try {
            fresh = Connection.open(proxy, host, port, deadline);
            if (fresh == null) { log("tunnel closed"); return null; }
            Response response = fresh.get(host, path, agent, deadline);
            if (response == null) { fresh.close(); log("incomplete response"); return null; }
            return finish(key, fresh, response);
        } catch (IOException | RuntimeException error) {
            if (fresh != null) fresh.close();
            log(error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage()));
            return null;
        }
    }

    private static String finish(String key, Connection connection, Response response) {
        if (response.keepAlive) give(key, connection); else connection.close();
        if (response.status != 200) { log("status " + response.status); return null; }
        return response.body;
    }

    private static final Map<String, Connection> idle = new HashMap<>();

    private static synchronized Connection take(String key) {
        Connection connection = idle.remove(key);
        if (connection != null && System.nanoTime() - connection.lastUsed > TimeUnit.SECONDS.toNanos(40)) {
            connection.close(); return null;
        }
        return connection;
    }

    private static synchronized void give(String key, Connection connection) {
        connection.lastUsed = System.nanoTime();
        Connection previous = idle.put(key, connection);
        if (previous != null) previous.close();
        while (idle.size() > 4) idle.remove(idle.keySet().iterator().next()).close();
    }

    private static final class Response {
        final int status; final String body; final boolean keepAlive;
        Response(int status, String body, boolean keepAlive) { this.status = status; this.body = body; this.keepAlive = keepAlive; }
    }

    private static final class Connection {
        final Socket raw; final SSLSocket tls; final InputStream in; final OutputStream out;
        volatile long lastUsed = System.nanoTime();

        private Connection(Socket raw, SSLSocket tls) throws IOException {
            this.raw = raw; this.tls = tls; in = tls.getInputStream(); out = tls.getOutputStream();
        }

        static Connection open(Config proxy, String host, int port, long deadline) throws IOException {
            Socket raw = new Socket();
            boolean ok = false;
            try {
                raw.connect(new InetSocketAddress(proxy.host, proxy.port), timeout(deadline));
                raw.setSoTimeout(timeout(deadline));
                raw.setTcpNoDelay(true);
                OutputStream rawOut = raw.getOutputStream();
                StringBuilder connect = new StringBuilder("CONNECT ").append(host).append(':').append(port)
                        .append(" HTTP/1.1\r\nHost: ").append(host).append(':').append(port).append("\r\n");
                if (proxy.authorization != null) connect.append("Proxy-Authorization: Basic ").append(proxy.authorization).append("\r\n");
                rawOut.write(connect.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
                rawOut.flush();
                InputStream rawIn = raw.getInputStream();
                String status = readLine(rawIn);
                if (status == null || !status.matches("HTTP/1\\.[01] 200.*")) { log("tunnel refused"); return null; }
                while (true) { String line = readLine(rawIn); if (line == null) return null; if (line.isEmpty()) break; }
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, port, true);
                tls.setSoTimeout(timeout(deadline));
                // The TLS layer checks the certificate chain and that it names this Twitch host during the handshake.
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                Connection connection = new Connection(raw, tls);
                ok = true;
                return connection;
            } finally {
                if (!ok) try { raw.close(); } catch (IOException ignored) { }
            }
        }

        Response get(String host, String path, String agent, long deadline) throws IOException {
            tls.setSoTimeout(timeout(deadline));
            StringBuilder request = new StringBuilder("GET ").append(path).append(" HTTP/1.1\r\nHost: ").append(host)
                    .append("\r\nAccept: application/vnd.apple.mpegurl\r\nAccept-Encoding: identity\r\nConnection: keep-alive\r\n");
            if (agent != null && agent.indexOf('\r') < 0 && agent.indexOf('\n') < 0) request.append("User-Agent: ").append(agent).append("\r\n");
            out.write(request.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String response = readLine(in);
            if (response == null || !response.matches("HTTP/1\\.[01] \\d{3}.*")) return null;
            int status = Integer.parseInt(response.substring(9, 12));
            boolean keepAlive = response.startsWith("HTTP/1.1");
            long length = -1; boolean chunked = false;
            while (true) {
                String line = readLine(in);
                if (line == null) return null;
                if (line.isEmpty()) break;
                String lower = line.toLowerCase(Locale.ROOT);
                if (lower.startsWith("content-length:")) length = Long.parseLong(lower.substring(15).trim());
                else if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true;
                else if (lower.startsWith("connection:") && lower.contains("close")) keepAlive = false;
            }
            if (!chunked && length < 0) keepAlive = false;
            byte[] body = chunked ? readChunked(in) : readBody(in, length);
            if (body == null) return null;
            return new Response(status, new String(body, StandardCharsets.UTF_8), keepAlive);
        }

        void close() { try { raw.close(); } catch (IOException ignored) { } }
    }

    private static Config config() {
        if (!parsed) {
            synchronized (ProxyFetch.class) {
                if (!parsed) { config = Config.parse(configured()); parsed = true; }
            }
        }
        return config;
    }

    private static int timeout(long deadline) throws IOException {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new IOException("deadline");
        return (int) Math.max(1, Math.min(remaining, 3000));
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int value;
        while ((value = in.read()) != -1) {
            if (value == '\n') return line.toString().endsWith("\r") ? line.substring(0, line.length() - 1) : line.toString();
            if (line.length() > 8192) throw new IOException("header too long");
            line.append((char) value);
        }
        return line.length() == 0 ? null : line.toString();
    }

    private static byte[] readBody(InputStream in, long length) throws IOException {
        if (length > LIMIT) return null;
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((length < 0 || data.size() < length) && (count = in.read(buffer, 0,
                (int) (length < 0 ? buffer.length : Math.min(buffer.length, length - data.size())))) != -1) {
            data.write(buffer, 0, count);
            if (data.size() > LIMIT) return null;
        }
        return length >= 0 && data.size() != length ? null : data.toByteArray();
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        while (true) {
            String size = readLine(in);
            if (size == null) return null;
            int semicolon = size.indexOf(';');
            int chunk = Integer.parseInt((semicolon >= 0 ? size.substring(0, semicolon) : size).trim(), 16);
            if (chunk == 0) {
                // Consume the trailer so a kept-alive connection starts the next response cleanly.
                while (true) { String line = readLine(in); if (line == null || line.isEmpty()) break; }
                return data.toByteArray();
            }
            if (data.size() + chunk > LIMIT) return null;
            byte[] part = readBody(in, chunk);
            if (part == null) return null;
            data.write(part, 0, part.length);
            readLine(in);
        }
    }

    private static void log(String category) { android.util.Log.i("TwitchPatchesAds", "Proxy backup: " + category); }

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
