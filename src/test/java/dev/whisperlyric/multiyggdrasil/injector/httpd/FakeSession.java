package dev.whisperlyric.multiyggdrasil.injector.httpd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import moe.yushi.authlibinjector.internal.fi.iki.elonen.IHTTPSession;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Response;

/** A request as the embedded HTTP server would hand it to a URLFilter. */
final class FakeSession implements IHTTPSession {

    static FakeSession get(String query) {
        return new FakeSession("GET", query, null);
    }

    static FakeSession post(String json) {
        return new FakeSession("POST", null, json.getBytes(StandardCharsets.UTF_8));
    }

    private final String method;
    private final String query;
    private final byte[] body;
    private final Map<String, List<String>> parameters = new LinkedHashMap<>();

    private FakeSession(String method, String query, byte[] body) {
        this.method = method;
        this.query = query;
        this.body = body;
        if (query != null) {
            for (String pair : query.split("&")) {
                int i = pair.indexOf('=');
                String name = i < 0 ? pair : pair.substring(0, i);
                String value = i < 0 ? "" : pair.substring(i + 1);
                parameters.computeIfAbsent(name, k -> new java.util.ArrayList<>()).add(value);
            }
        }
    }

    String query() {
        return query;
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
        return new InetSocketAddress("127.0.0.1", 12345);
    }

    @Override
    public String getMethod() {
        return method;
    }

    @Override
    public String getUri() {
        return query == null ? "/https/example.com/" : "/https/example.com/?" + query;
    }

    @Override
    public String getQueryParameterString() {
        return query;
    }

    @Override
    public Map<String, List<String>> getParameters() {
        return Collections.unmodifiableMap(parameters);
    }

    @Override
    public Map<String, String> getHeaders() {
        return Collections.singletonMap("content-type", "application/json");
    }

    @Override
    public InputStream getInputStream() {
        return body == null ? null : new ByteArrayInputStream(body);
    }

    /** What a filter answered, with the body read out. */
    static final class Reply {
        final int status;
        final String body;
        final Map<String, String> headers = new LinkedHashMap<>();

        Reply(Response response) throws java.io.IOException {
            status = response.getStatus().getRequestStatus();
            try (InputStream in = response.getData()) {
                body = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
            }
            for (String header : new String[] { "Content-Type", "X-Test" }) {
                if (response.getHeader(header) != null) {
                    headers.put(header, response.getHeader(header));
                }
            }
            response.close();
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
