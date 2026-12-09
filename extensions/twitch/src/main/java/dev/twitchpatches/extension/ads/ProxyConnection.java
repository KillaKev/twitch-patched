package dev.twitchpatches.extension.ads;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Lurk fork: a CONNECT tunnel with verified TLS to one Twitch host, reused for keep-alive requests (see ProxyFetch). */
final class ProxyConnection {
    private static final int LIMIT = 1 << 20;

    private ProxyConnection() { }

    static final class Response {
        final int status; final String body; final boolean keepAlive;
        Response(int status, String body, boolean keepAlive) { this.status = status; this.body = body; this.keepAlive = keepAlive; }
    }

    static final class Connection {
        final Socket raw; final SSLSocket tls; final InputStream in; final OutputStream out;
        volatile long lastUsed = System.nanoTime();

        private Connection(Socket raw, SSLSocket tls) throws IOException {
            this.raw = raw; this.tls = tls; in = tls.getInputStream(); out = tls.getOutputStream();
        }

        static Connection open(ProxyFetch.Config proxy, String host, int port, long deadline) throws IOException {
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
                if (status == null || !status.matches("HTTP/1\\.[01] 200.*")) { ProxyFetch.log("tunnel refused"); return null; }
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

    static int timeout(long deadline) throws IOException {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new IOException("deadline");
        return (int) Math.max(1, Math.min(remaining, 3000));
    }

    static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int value;
        while ((value = in.read()) != -1) {
            if (value == '\n') return line.toString().endsWith("\r") ? line.substring(0, line.length() - 1) : line.toString();
            if (line.length() > 8192) throw new IOException("header too long");
            line.append((char) value);
        }
        return line.length() == 0 ? null : line.toString();
    }

    static byte[] readBody(InputStream in, long length) throws IOException {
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

    static byte[] readChunked(InputStream in) throws IOException {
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
}
