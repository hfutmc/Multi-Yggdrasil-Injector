package dev.whisperlyric.multiyggdrasil.injector.httpd;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.YggdrasilConfig;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * HTTP handler that proxies Yggdrasil API calls to configured sources.
 *
 * Path-based routing:
 *   /session/minecraft/*   → source.getSessionRoot() + path
 *   /profiles/*            → source.getProfilesRoot() + path (name→UUID lookup, merged)
 *   /minecraftservices/*   → source.getServicesRoot() + path
 *   /* (fallback)          → source.getServicesRoot() + path
 *
 * Fall-back strategy:
 *   - join (/session/minecraft/join):          try all, succeed if any 2xx
 *   - hasJoined (/session/minecraft/hasJoined): try all, first valid non-null wins
 *   - profile (/session/minecraft/profile/*):   try all, first valid non-empty wins
 *   - profiles (/profiles/minecraft):           merge results from all sources
 */
public class YggdrasilProxyHandler implements HttpHandler {

    private final List<BaseYggdrasilSource> sources;

    private static final int CONNECT_TIMEOUT = 5000;
    private static final int READ_TIMEOUT = 15000;

    public YggdrasilProxyHandler(YggdrasilConfig config) {
        this.sources = config.getSources();
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        // MC 1.21+ authlib URLs start with //session/... which java.net.URI
        // mis-parses as authority "session" + path "/minecraft/...".
        // Extract the raw path directly from the URI string.
        String fullURI = exchange.getRequestURI().toString();
        int qIdx = fullURI.indexOf('?');
        String rawPath = qIdx >= 0 ? fullURI.substring(0, qIdx) : fullURI;
        String path = rawPath;
        while (path.contains("//")) { path = path.replace("//", "/"); }
        if (path.length() > 1 && path.endsWith("/")) { path = path.substring(0, path.length() - 1); }
        String query = qIdx >= 0 ? fullURI.substring(qIdx + 1) : null;

        MultiYggdrasilInjector.log("INFO", ">>> " + method + " " + fullURI + " -> " + path);
        byte[] body = readBody(exchange);

        int code;
        byte[] respBody;
        Map<String, List<String>> respHeaders = Collections.emptyMap();

        try {
            if (path.equals("/publickeys")) {
                // MC 1.21+ key fetching — return empty key set to skip signature verification
                code = 200;
                respBody = "{\"profilePropertyKeys\":[],\"playerCertificateKeys\":[]}".getBytes(StandardCharsets.UTF_8);
                respHeaders = Collections.emptyMap();
            } else if (path.startsWith("/session/minecraft/profile/")) {
                // fetchProfile: first valid wins
                Result r = fetchProfile(path, query);
                code = r.code;
                respBody = r.body;
                respHeaders = r.headers;
            } else if (path.equals("/session/minecraft/join")) {
                // joinServer: any success is success
                Result r = joinServer(path, body);
                code = r.code;
                respBody = r.body;
                respHeaders = r.headers;
            } else if (path.equals("/session/minecraft/hasJoined")
                    || path.equals("/minecraft/hasJoined")) {
                // hasJoinedServer: first valid wins.
                // MC 1.21+ may use /minecraft/hasJoined; normalize to Yggdrasil std /session/minecraft/hasJoined.
                String forwardPath = path.equals("/minecraft/hasJoined")
                    ? "/session/minecraft/hasJoined" : path;
                Result r = hasJoined(forwardPath, query);
                // MC 1.21+ expects "profileActions" field
                if (r.body != null && r.isSuccess()) {
                    String rawBody = new String(r.body, StandardCharsets.UTF_8);
                    MultiYggdrasilInjector.log("INFO",
                        "  hasJoined raw body (" + r.body.length + " bytes): " +
                        (rawBody.length() > 800
                            ? rawBody.substring(0, 800) + "..."
                            : rawBody));
                    r = transformHasJoinedResponse(r);
                    String injectedBody = new String(r.body, StandardCharsets.UTF_8);
                    MultiYggdrasilInjector.log("INFO",
                        "  hasJoined after inject (" + r.body.length + " bytes): " +
                        (injectedBody.length() > 800
                            ? injectedBody.substring(0, 800) + "..."
                            : injectedBody));
                }
                code = r.code;
                respBody = r.body;
                respHeaders = r.headers;
            } else if (path.startsWith("/profiles/")) {
                // name→UUID lookup: merge results
                Result r = lookupNames(path, body);
                code = r.code;
                respBody = r.body;
                respHeaders = r.headers;
            } else {
                // other endpoints: first valid wins, use services root
                Result r = firstValid(BaseYggdrasilSource::getServicesRoot, path, query, method, body);
                code = r.code;
                respBody = r.body;
                respHeaders = r.headers;
            }
        } catch (Exception e) {
            MultiYggdrasilInjector.log("WARNING", "Proxy error for " + method + " " + path + ": " + e.getMessage());
            code = 500;
            respBody = "{}".getBytes(StandardCharsets.UTF_8);
        }

        // copy response headers
        for (Map.Entry<String, List<String>> h : respHeaders.entrySet()) {
            if ("Transfer-Encoding".equalsIgnoreCase(h.getKey())) continue;
            if ("Content-Length".equalsIgnoreCase(h.getKey())) continue;
            for (String v : h.getValue()) {
                exchange.getResponseHeaders().add(h.getKey(), v);
            }
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (respBody != null && respBody.length > 0) {
            exchange.sendResponseHeaders(code, respBody.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(respBody);
            }
        } else {
            exchange.sendResponseHeaders(code, -1);
        }
    }

    // ---------- endpoint-specific logic ----------

    private Result fetchProfile(String path, String query) {
        return firstValid(
                BaseYggdrasilSource::getSessionRoot,
            path, query, "GET", null
        );
    }

    private Result joinServer(String path, byte[] body) {
        boolean any = false;
        int lastCode = 500;
        byte[] lastBody = null;
        Map<String, List<String>> lastHeaders = Collections.emptyMap();
        for (BaseYggdrasilSource source : sources) {
            Result r = doRequest(source.getSessionRoot(), path, null, "POST", body);
            if (r.isSuccess()) { any = true; lastCode = r.code; lastBody = r.body; lastHeaders = r.headers; }
            // join needs to succeed on at least one source; don't break early
        }
        if (any) return new Result(lastCode, lastBody, lastHeaders);
        return new Result(lastCode, lastBody, lastHeaders);
    }

    private Result hasJoined(String path, String query) {
        // MC 1.21+ uses /minecraft/hasJoined (bare), older MC uses /session/minecraft/hasJoined.
        // Both are session operations → route to sessionRoot.
        return firstValid(
                BaseYggdrasilSource::getSessionRoot,
            path, query, "GET", null
        );
    }

    /**
     * MC 1.21+ HasJoinedMinecraftServerResponse codec expects
     * {"id","properties","profileActions"} — it does NOT have a "name" field.
     * Old Yggdrasil responses include "name" which may confuse strict codec parsing.
     * Strip "name" and inject empty "profileActions".
     */
    private static Result transformHasJoinedResponse(Result r) {
        String body = new String(r.body, StandardCharsets.UTF_8).trim();

        // Remove the "name":"..." field from old Yggdrasil responses
        // Pattern: {"id":"...","name":"username","properties":...}
        // Remove the ,"name":"username" part (includes preceding comma)
        body = body.replaceFirst(",\"name\":\"[^\"]*\"", "");

        if (!body.contains("\"profileActions\"")) {
            int close = body.lastIndexOf('}');
            if (close > 0) {
                body = body.substring(0, close) + ",\"profileActions\":[]}";
            }
        }
        return new Result(r.code, body.getBytes(StandardCharsets.UTF_8), r.headers);
    }

    /**
     * Name→UUID lookup: merges results across sources.
     * Tries each source with remaining unresolved names.
     */
    private Result lookupNames(String path, byte[] body) {
        if (body == null || body.length == 0) {
            return new Result(400, "[]".getBytes(StandardCharsets.UTF_8), Collections.emptyMap());
        }

        // Parse the request names
        Set<String> remaining = parseNameList(body);
        if (remaining.isEmpty()) {
            return new Result(200, "[]".getBytes(StandardCharsets.UTF_8), Collections.emptyMap());
        }

        List<Map<String, String>> allResults = new ArrayList<>();
        for (BaseYggdrasilSource source : sources) {
            if (remaining.isEmpty()) break;
            byte[] reqBody = buildNameListBody(remaining);
            Result r = doRequest(source.getProfilesRoot(), path, null, "POST", reqBody);
            if (r.isSuccess() && r.body != null) {
                List<Map<String, String>> batch = parseNameIdResponse(r.body);
                for (Map<String, String> e : batch) {
                    String name = e.get("name");
                    if (name != null) {
                        remaining.remove(name.toLowerCase(Locale.ROOT));
                    }
                    allResults.add(e);
                }
            }
        }
        byte[] merged = buildNameIdResponseBody(allResults);
        return new Result(200, merged, Collections.emptyMap());
    }

    // ---------- generic helpers ----------

    private Result firstValid(
        Function<BaseYggdrasilSource, String> rootFn,
        String path, String query, String method, byte[] body
    ) {
        for (BaseYggdrasilSource source : sources) {
            String root = rootFn.apply(source);
            Result r = doRequest(root, path, query, method, body);
            MultiYggdrasilInjector.log("INFO",
                "  -> " + source.getName() + " [" + root + path + "]: " +
                r.code + ", valid=" + r.isValid() + ", bodyLen=" +
                (r.body != null ? r.body.length : 0));
            if (r.isValid()) return r;
        }
        MultiYggdrasilInjector.log("INFO", "  -> all sources exhausted");
        return new Result(204, null, Collections.emptyMap());
    }

    // ---------- HTTP forwarding ----------

    private Result doRequest(String root, String path, String query,
                              String method, byte[] body) {
        try {
            String urlStr = root + path;
            if (query != null && !query.isEmpty()) {
                urlStr += "?" + query;
            }
            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setRequestMethod(method);
            conn.setDoInput(true);
            conn.setInstanceFollowRedirects(false);

            if (body != null && body.length > 0) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }
            }

            int code = conn.getResponseCode();
            Map<String, List<String>> headers = conn.getHeaderFields();

            byte[] respBody;
            try (InputStream is = (code >= 200 && code < 300)
                    ? conn.getInputStream()
                    : conn.getErrorStream()) {
                if (is != null) {
                    respBody = readAll(is);
                } else {
                    respBody = null;
                }
            }

            conn.disconnect();
            return new Result(code, respBody, headers);

        } catch (IOException e) {
            MultiYggdrasilInjector.log("INFO",
                "Source request failed (" + root + path + "): " + e.getMessage());
            return new Result(0, null, Collections.emptyMap());
        }
    }

    // ---------- I/O helpers ----------

    private static byte[] readBody(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            return readAll(is);
        }
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[4096];
        int n;
        while ((n = is.read(tmp)) != -1) {
            buf.write(tmp, 0, n);
        }
        return buf.size() > 0 ? buf.toByteArray() : null;
    }

    // ---------- JSON mini-helpers (no Gson dependency) ----------

    private static Set<String> parseNameList(byte[] body) {
        Set<String> names = new LinkedHashSet<>();
        String s = new String(body, StandardCharsets.UTF_8).trim();
        // simple JSON array parser: ["name1","name2",...]
        if (!s.startsWith("[")) return names;
        s = s.substring(1, s.lastIndexOf(']'));
        for (String part : s.split(",")) {
            String name = part.trim().replaceAll("^\"|\"$", "");
            if (!name.isEmpty()) names.add(name.toLowerCase(Locale.ROOT));
        }
        return names;
    }

    private static byte[] buildNameListBody(Set<String> names) {
        String json = names.stream()
            .map(n -> "\"" + n + "\"")
            .collect(Collectors.joining(",", "[", "]"));
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static List<Map<String, String>> parseNameIdResponse(byte[] body) {
        List<Map<String, String>> list = new ArrayList<>();
        String s = new String(body, StandardCharsets.UTF_8).trim();
        if (!s.startsWith("[")) return list;
        s = s.substring(1, s.lastIndexOf(']'));
        if (s.trim().isEmpty()) return list;
        // each entry: {"id":"...","name":"..."}
        for (String part : s.split("},\\{")) {
            part = part.replaceAll("[{}\"]", "");
            Map<String, String> map = new LinkedHashMap<>();
            for (String pair : part.split(",")) {
                String[] kv = pair.split(":", 2);
                if (kv.length == 2) map.put(kv[0].trim(), kv[1].trim());
            }
            if (!map.isEmpty()) list.add(map);
        }
        return list;
    }

    private static byte[] buildNameIdResponseBody(List<Map<String, String>> entries) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Map<String, String> e : entries) {
            if (first) first = false; else sb.append(",");
            sb.append("{\"id\":\"").append(e.getOrDefault("id", ""))
              .append("\",\"name\":\"").append(e.getOrDefault("name", ""))
              .append("\"}");
        }
        sb.append("]");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---------- result wrapper ----------

    private static class Result {
        final int code;
        final byte[] body;
        final Map<String, List<String>> headers;

        Result(int code, byte[] body, Map<String, List<String>> headers) {
            this.code = code;
            this.body = body;
            this.headers = headers;
        }

        boolean isSuccess() { return code >= 200 && code < 300; }

        /**
         * Distinguishes a valid profile response from an error/not-found.
         *
         * Yggdrasil/BlessingSkin valid profile: {"id":"...","name":"...","properties":[...]}
         * Error/not-found:                {"error":"...","errorMessage":"..."}
         *
         * Merely checking body length is insufficient: some servers return
         * HTTP 200 with an error JSON for unknown players.
         */
        boolean isValid() {
            if (!isSuccess() && code != 0) return false;
            if (code == 0) return false; // network error
            if (body == null || body.length <= 2) return false;

            String s = new String(body, StandardCharsets.UTF_8);
            // error responses from Yggdrasil / BlessingSkin always carry "error" key
            if (s.contains("\"error\":") || s.contains("\"error\" :")) {
                return false;
            }
            // valid profile / session response carries "id" and "name" keys
            return s.contains("\"id\":") && s.contains("\"name\":");
        }
    }
}
