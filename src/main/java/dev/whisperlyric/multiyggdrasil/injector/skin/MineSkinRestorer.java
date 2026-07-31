package dev.whisperlyric.multiyggdrasil.injector.skin;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;

/**
 * Restores cross-source skins by uploading them to MineSkin.org and
 * getting back Mojang-signed texture data that passes the client's
 * {@code isAllowedTextureDomain} check.
 *
 * <p>Results are cached in memory by input URL to avoid repeated API calls.
 */
public final class MineSkinRestorer {

    private static final String MINESKIN_API = "https://api.mineskin.org/generate/url";
    private static final String[] MOJANG_DOMAINS = {
            ".minecraft.net", ".mojang.com", "textures.minecraft.net"
    };

    // Cache: skinImageUrl → Result
    private static final Map<String, Result> CACHE = new ConcurrentHashMap<>();

    // Fail-fast: if MineSkin API is unreachable, skip all subsequent requests
    private static volatile boolean apiUnreachable = false;
    private static volatile long lastUnreachableTime = 0;
    private static final long UNREACHABLE_COOLDOWN = 300_000; // 5 minutes

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2,
            r -> {
                Thread t = new Thread(r, "MineSkin-Restorer");
                t.setDaemon(true);
                return t;
            });

    private MineSkinRestorer() {}

    public static final class Result {
        public final String value;
        public final String signature;
        Result(String value, String signature) {
            this.value = value;
            this.signature = signature;
        }
    }

    /**
     * Returns true if the given URL is from a Mojang-managed texture domain
     * and doesn't need restoration.
     */
    public static boolean isMojangDomain(String url) {
        if (url == null || url.isEmpty()) return true;
        String lower = url.toLowerCase();
        for (String domain : MOJANG_DOMAINS) {
            if (lower.contains(domain)) return true;
        }
        return false;
    }

    /**
     * Restores a skin by uploading it to MineSkin and returning
     * Mojang-signed textures. The result may come from cache.
     *
     * @param skinImageUrl the direct URL to the skin PNG image
     * @return a future containing the Mojang-signed textures, or null on failure
     */
    public static CompletableFuture<Result> restore(String skinImageUrl) {
        if (skinImageUrl == null || skinImageUrl.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // Check cache
        Result cached = CACHE.get(skinImageUrl);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }

        // Fail-fast: skip if API was recently unreachable
        if (apiUnreachable) {
            if (System.currentTimeMillis() - lastUnreachableTime < UNREACHABLE_COOLDOWN) {
                return CompletableFuture.completedFuture(null);
            }
            // Cooldown expired, allow retry
            apiUnreachable = false;
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                return doRestore(skinImageUrl);
            } catch (Exception e) {
                apiUnreachable = true;
                lastUnreachableTime = System.currentTimeMillis();
                MultiYggdrasilInjector.log("WARNING",
                        "MineSkin restore failed for " + skinImageUrl + ": " + e.getMessage());
                return null;
            }
        }, EXECUTOR);
    }

    private static Result doRestore(String skinImageUrl) throws Exception {
        String requestBody = "{\"url\":\"" + escapeJson(skinImageUrl) + "\"}";
        byte[] reqBytes = requestBody.getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = (HttpURLConnection) new URI(MINESKIN_API).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", "MultiYggdrasilInjector/1.0");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(8000);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(reqBytes);
            os.flush();
        }

        int code = conn.getResponseCode();
        if (code == 200) {
            String respBody;
            try (InputStream in = conn.getInputStream()) {
                respBody = new String(readAllBytes(in), StandardCharsets.UTF_8);
            }
            Result result = parseResponse(respBody);
            if (result != null) {
                CACHE.put(skinImageUrl, result);
                MultiYggdrasilInjector.log("INFO",
                        "MineSkin restored skin: " + skinImageUrl + " -> textures.minecraft.net");
            }
            return result;
        } else {
            String errBody = "";
            try (InputStream err = conn.getErrorStream()) {
                if (err != null) errBody = new String(readAllBytes(err), StandardCharsets.UTF_8);
            } catch (Exception ignored) {}
            MultiYggdrasilInjector.log("WARNING",
                    "MineSkin API returned " + code + ": " + errBody);
            return null;
        }
    }

    private static Result parseResponse(String json) {
        try {
            // Minimal JSON parsing without relying on authlib-injector's JSONObject
            // Extract data.texture.value and data.texture.signature
            String dataTexture = extractJsonObject(json, "\"texture\"");
            if (dataTexture == null) return null;

            String value = extractJsonString(dataTexture, "value");
            String signature = extractJsonString(dataTexture, "signature");
            if (value == null || signature == null) return null;

            return new Result(value, signature);
        } catch (Exception e) {
            MultiYggdrasilInjector.log("WARNING",
                    "Failed to parse MineSkin response: " + e.getMessage());
            return null;
        }
    }

    private static String extractJsonObject(String json, String key) {
        int keyIdx = json.indexOf(key);
        if (keyIdx < 0) return null;
        int colon = json.indexOf(':', keyIdx + key.length());
        if (colon < 0) return null;
        int brace = json.indexOf('{', colon + 1);
        if (brace < 0) return null;
        int depth = 0;
        for (int i = brace; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return json.substring(brace, i + 1);
            }
        }
        return null;
    }

    private static String extractJsonString(String json, String key) {
        int keyIdx = json.indexOf("\"" + key + "\"");
        if (keyIdx < 0) return null;
        int colon = json.indexOf(':', keyIdx + key.length() + 2);
        if (colon < 0) return null;
        int valStart = json.indexOf('"', colon + 1);
        if (valStart < 0) return null;

        // Skip whitespace before value
        for (int i = colon + 1; i < valStart; i++) {
            if (json.charAt(i) != ' ' && json.charAt(i) != '\t' && json.charAt(i) != '\n') {
                valStart = -1;
                break;
            }
        }
        if (valStart < 0) return null;

        StringBuilder sb = new StringBuilder();
        for (int i = valStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                switch (next) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    default: sb.append(c).append(next); break;
                }
                i++;
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    private static byte[] readAllBytes(InputStream in) throws java.io.IOException {
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf, total, buf.length - total)) > 0) {
            total += n;
            if (total == buf.length) {
                byte[] newBuf = new byte[buf.length * 2];
                System.arraycopy(buf, 0, newBuf, 0, total);
                buf = newBuf;
            }
        }
        byte[] result = new byte[total];
        System.arraycopy(buf, 0, result, 0, total);
        return result;
    }
}
