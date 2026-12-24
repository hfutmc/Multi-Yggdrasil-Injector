package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static moe.yushi.authlibinjector.util.IOUtils.CONTENT_TYPE_TEXT;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;
import moe.yushi.authlibinjector.httpd.URLFilter;
import moe.yushi.authlibinjector.httpd.URLProcessor;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.IHTTPSession;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.IStatus;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Response;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Status;

/**
 * Last resort for requests to the mapped Mojang domains that none of the filters before it
 * recognises: reverse-proxies them to the highest-priority source, with timeouts.
 * <p>
 * It has to sit at the end of the filter chain. Without it those requests end up in
 * URLProcessor's own reverse proxy, which waits on the upstream without any timeout.
 */
public class FallbackProxyFilter implements URLFilter {

    private static final Set<String> NOT_FORWARDED = new HashSet<>(Arrays.asList(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "expect", "host", "content-length"));

    private final MultiSourceURLRedirector redirector;
    private final UpstreamClient http;

    public FallbackProxyFilter(MultiSourceURLRedirector redirector, Settings settings) {
        this.redirector = redirector;
        this.http = new UpstreamClient(settings.getConnectTimeoutMs(), settings.getReadTimeoutMs(), 8 * 1024 * 1024);
    }

    @Override
    public boolean canHandle(String domain) {
        return redirector.maps(domain);
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session) {
        Optional<String> target = redirector.redirect(domain, path);
        if (!target.isPresent()) {
            return Optional.empty();
        }

        String method = session.getMethod();
        String query = session.getQueryParameterString();
        String url = query == null ? target.get() : target.get() + "?" + query;
        try {
            InputStream in = session.getInputStream();
            byte[] payload = in == null ? null : readAll(in);
            Map<String, String> headers = session.getHeaders();
            UpstreamClient.Result upstream = http.request(method, url, payload, headers.get("content-type"));

            MultiYggdrasilInjector.log("DEBUG", "Reverse proxy: " + method + " " + url + " -> HTTP " + upstream.status);
            Response response = Response.newFixedLength(
                    statusOf(upstream.status), null, new ByteArrayInputStream(upstream.data), upstream.data.length);
            upstream.headers.forEach((name, values) -> {
                if (name != null && !NOT_FORWARDED.contains(name.toLowerCase())) {
                    values.forEach(value -> response.addHeader(name, value));
                }
            });
            return Optional.of(response);
        } catch (IOException e) {
            MultiYggdrasilInjector.log("WARNING", "Reverse proxy: " + method + " " + url + " failed: " + e);
            return Optional.of(Response.newFixedLength(Status.BAD_GATEWAY, CONTENT_TYPE_TEXT, "Bad Gateway"));
        }
    }

    private static IStatus statusOf(int code) {
        return new IStatus() {
            @Override
            public int getRequestStatus() {
                return code;
            }

            @Override
            public String getDescription() {
                return String.valueOf(code);
            }
        };
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
