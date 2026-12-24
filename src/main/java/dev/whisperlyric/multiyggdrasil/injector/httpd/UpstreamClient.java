package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * HTTP client used for every request this injector sends to a Yggdrasil source
 * or to another upstream. Unlike authlib-injector's YggdrasilClient and
 * URLProcessor.reverseProxy, every request has explicit timeouts, so a source
 * that never answers cannot pin a proxy thread forever.
 */
public final class UpstreamClient {

    private static final int TRANSFER_SIZE = 8192;

    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxResponseBytes;

    public UpstreamClient(int connectTimeoutMs, int readTimeoutMs) {
        this(connectTimeoutMs, readTimeoutMs, 1024 * 1024);
    }

    public UpstreamClient(int connectTimeoutMs, int readTimeoutMs, int maxResponseBytes) {
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.maxResponseBytes = maxResponseBytes;
    }

    /**
     * One upstream response, whatever its status.
     */
    public static final class Result {
        public final int status;
        /** the raw body; empty if there is none */
        public final byte[] data;
        /** the body decoded as UTF-8 */
        public final String body;
        public final Map<String, List<String>> headers;

        Result(int status, byte[] data, Map<String, List<String>> headers) {
            this.status = status;
            this.data = data;
            this.body = new String(data, UTF_8);
            this.headers = Collections.unmodifiableMap(headers);
        }

        public boolean isOk() {
            return status >= 200 && status < 300;
        }
    }

    public Result get(String url) throws IOException {
        return request("GET", url, null, null);
    }

    public Result post(String url, byte[] payload, String contentType) throws IOException {
        return request("POST", url, payload, contentType);
    }

    /**
     * Sends a request and reads the whole response into memory.
     *
     * @param payload request body, null for none
     * @return the response; error statuses (4xx/5xx) are returned, not thrown
     * @throws IOException the upstream could not be reached or did not answer in time
     */
    public Result request(String method, String url, byte[] payload, String contentType) throws IOException {
        URL target;
        try {
            target = new URI(url).toURL();
        } catch (URISyntaxException e) {
            throw new IOException("Invalid URL " + url, e);
        }
        HttpURLConnection conn = (HttpURLConnection) target.openConnection();
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        boolean connected = false;
        try {
            conn.setRequestMethod(method);
            if (payload != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", contentType);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(payload);
                }
            }

            int status = conn.getResponseCode();
            Map<String, List<String>> headers = conn.getHeaderFields();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] body;
            try {
                body = in == null ? new byte[0] : readLimited(in);
            } finally {
                if (in != null) {
                    in.close();
                }
            }
            // fully read: the connection can go back to the keep-alive cache
            connected = true;
            return new Result(status, body, headers);        } finally {
            if (!connected) {
                conn.disconnect();
            }
        }
    }

    private byte[] readLimited(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[TRANSFER_SIZE];
        int total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxResponseBytes) {
                throw new IOException("Response larger than " + maxResponseBytes + " bytes");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
