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
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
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

    // Mojang public key (DER, Base64) — required by MC 1.21+ YggdrasilServicesKeyInfo
    private static final String MOJANG_PUBLIC_KEY_B64 =
        "MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEA"
        + "ylB4B6m5lz7jwrcFz6Fd/fnfUhcvlxsTSn5kIK/2aGG1"
        + "C3kMy4VjhwlxF6BFUSnfxhNswPjh3ZitkBxEAFY25uzk"
        + "JFRwHwVA9mdwjashXILtR6OqdLXXFVyUPIURLOSWqGNB"
        + "tb08EN5fMnG8iFLgEJIBMxs9BvF3s3/FhuHyPKiVTZmX"
        + "Y0WY4ZyYqvoKR+XjaTRPPvBsDa4WI2u1zxXMeHlodT3l"
        + "nCzVvyOYBLXL6CJgByuOxccJ8hnXfF9yY4F0aeL080Jz"
        + "/3+EBNG8RO4ByhtBf4Ny8NQ6stWsjfeUIvH7bU/4zCYc"
        + "YOq4WrInXHqS8qruDmIl7P5XXGcabuzQstPf/h2CRAUp"
        + "P/PlHXcMlvewjmGU6MfDK+lifScNYwjPxRo4nKTGFZf/"
        + "0aqHCh/EAsQyLKrOIYRE0lDG3bzBh8ogIMLAugsAfBb6"
        + "M3mqCqKaTMAf/VAjh5FFJnjS+7bE+bZEV0qwax1CEoPP"
        + "JL1fIQjOS8zj086gjpGRCtSy9+bTPTfTR/SJ+VUB5G2I"
        + "eCItkNHpJX2ygojFZ9n5Fnj7R9ZnOM+L8nyIjPu3aePv"
        + "tcrXlyLhH/hvOfIOjPxOlqW+O5QwSFP4OEcyLAUgDdUg"
        + "yW36Z5mB285uKW/ighzZsOTevVUG2QwDItObIV6i8RCx"
        + "FbN2oDHyPaO5j1tTaBNyVt8CAwEAAQ==";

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
                // MC 1.21+ key fetching — return Mojang public key (matching authlib-injector)
                // Key must be non-empty; empty arrays can break YggdrasilServicesKeyInfo init.
                code = 200;
                respBody = ("{\"profilePropertyKeys\":[{\"publicKey\":\"" + MOJANG_PUBLIC_KEY_B64
                    + "\"}],\"playerCertificateKeys\":[{\"publicKey\":\"" + MOJANG_PUBLIC_KEY_B64 + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
                respHeaders = Collections.emptyMap();
            } else if (path.startsWith("/session/minecraft/profile/")) {
                // fetchProfile: first valid wins, rebuild to normalize response
                Result r = fetchProfile(path, query);
                if (r.body != null && r.isSuccess()) {
                    ResponseRebuilder.ProfileData profile =
                        ResponseRebuilder.parseProfile(r.body);
                    if (profile != null && profile.isValid()) {
                        byte[] rebuilt = ResponseRebuilder.buildProfileResponse(profile);
                        MultiYggdrasilInjector.log("INFO",
                            "  fetchProfile rebuilt (" + r.body.length + " -> " + rebuilt.length + " bytes)");
                        r = new Result(r.code, rebuilt, r.headers);
                    }
                }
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
                // Upstream returns {"id","name","properties"} but MC 1.21+
                // HasJoinedMinecraftServerResponse codec is "id;properties;profileActions".
                // DFU strict parsing: unknown fields (name) → error, missing fields → error.
                // Fix: strip "name" field + inject "profileActions":[] — both required.
                if (r.body != null && r.isSuccess()) {
                    String rawBody = new String(r.body, StandardCharsets.UTF_8);
                    MultiYggdrasilInjector.log("INFO",
                        "  hasJoined raw (" + r.body.length + " bytes): " +
                        (rawBody.length() > 800 ? rawBody.substring(0, 800) + "..." : rawBody));
                    // Remove the "name":"..." field (incl. comma before or after)
                    // Pattern: either "name":"...", or ,"name":"..."
                    String stripped = rawBody.replaceFirst(
                        "(,\\s*)?\"name\"\\s*:\\s*\"[^\"]*\"\\s*,?\\s*", "");
                    // Insert profileActions before the closing }
                    int lastBrace = stripped.lastIndexOf('}');
                    if (lastBrace > 0) {
                        String modified = stripped.substring(0, lastBrace)
                            + ",\"profileActions\":[]}";
                        byte[] modifiedBytes = modified.getBytes(StandardCharsets.UTF_8);
                        String mStr = new String(modifiedBytes, StandardCharsets.UTF_8);
                        MultiYggdrasilInjector.log("INFO",
                            "  hasJoined modified (" + modifiedBytes.length + " bytes): " +
                            (mStr.length() > 800 ? mStr.substring(0, 800) + "..." : mStr));
                        r = new Result(r.code, modifiedBytes, r.headers);
                    }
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
            } else if (path.equals("/player/certificates") && method.equals("POST")) {
                // MC 1.19+ chat signing — return dummy key pair
                code = 200;
                respBody = makeCertificatesResponse().getBytes(StandardCharsets.UTF_8);
                respHeaders = Collections.emptyMap();
            } else if (path.equals("/privileges") && method.equals("GET")) {
                code = 200;
                respBody = RESP_PRIVILEGES;
                respHeaders = Collections.emptyMap();
            } else if (path.equals("/player/attributes") && method.equals("GET")) {
                code = 200;
                respBody = RESP_PLAYER_ATTRIBUTES;
                respHeaders = Collections.emptyMap();
            } else if (path.equals("/privacy/blocklist") && method.equals("GET")) {
                code = 200;
                respBody = RESP_PRIVACY_BLOCKLIST;
                respHeaders = Collections.emptyMap();
            } else if (path.equals("/blockedservers") && method.equals("GET")) {
                code = 404;
                respBody = null;
                respHeaders = Collections.emptyMap();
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

    // ---------- static canned responses (anti-features) ----------

    private static final byte[] RESP_PRIVILEGES =
        ("{\"privileges\":{\"onlineChat\":{\"enabled\":true},\"multiplayerServer\":{\"enabled\":true},"
        + "\"multiplayerRealms\":{\"enabled\":true},\"telemetry\":{\"enabled\":false}}}")
        .getBytes(StandardCharsets.UTF_8);

    private static final byte[] RESP_PLAYER_ATTRIBUTES =
        ("{\"privileges\":{\"multiplayerRealms\":{\"enabled\":true},\"multiplayerServer\":{\"enabled\":true},"
        + "\"onlineChat\":{\"enabled\":true},\"telemetry\":{\"enabled\":false}},"
        + "\"profanityFilterPreferences\":{\"profanityFilterOn\":false}}")
        .getBytes(StandardCharsets.UTF_8);

    private static final byte[] RESP_PRIVACY_BLOCKLIST =
        "{\"blockedProfiles\":[]}".getBytes(StandardCharsets.UTF_8);

    /**
     * Generates a dummy RSA key-pair response for /player/certificates,
     * disabling MC 1.19+ player chat signing. Implementation mirrors
     * authlib-injector's ProfileKeyFilter.
     */
    private static String makeCertificatesResponse() {
        KeyPairGenerator generator;
        try {
            generator = KeyPairGenerator.getInstance("RSA");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        java.util.Base64.Encoder base64 = java.util.Base64.getMimeEncoder(76, "\n".getBytes(StandardCharsets.UTF_8));
        String publicKeyPEM = "-----BEGIN RSA PUBLIC KEY-----\n"
            + base64.encodeToString(keyPair.getPublic().getEncoded())
            + "\n-----END RSA PUBLIC KEY-----\n";
        String privateKeyPEM = "-----BEGIN RSA PRIVATE KEY-----\n"
            + base64.encodeToString(keyPair.getPrivate().getEncoded())
            + "\n-----END RSA PRIVATE KEY-----\n";

        Instant now = Instant.now();
        Instant expiresAt = now.plus(48, ChronoUnit.HOURS);
        Instant refreshedAfter = now.plus(36, ChronoUnit.HOURS);

        return "{\"keyPair\":{\"privateKey\":\"" + escapeJson(privateKeyPEM)
            + "\",\"publicKey\":\"" + escapeJson(publicKeyPEM)
            + "\"},\"publicKeySignature\":\"AA==\",\"publicKeySignatureV2\":\"AA==\","
            + "\"expiresAt\":\"" + DateTimeFormatter.ISO_INSTANT.format(expiresAt)
            + "\",\"refreshedAfter\":\"" + DateTimeFormatter.ISO_INSTANT.format(refreshedAfter)
            + "\"}";
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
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
