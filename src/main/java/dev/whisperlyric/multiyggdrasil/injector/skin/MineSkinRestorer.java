package dev.whisperlyric.multiyggdrasil.injector.skin;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;

/**
 * Restores cross-source skins by uploading them to MineSkin.org and
 * getting back Mojang-signed texture data whose URL points to
 * {@code textures.minecraft.net}, which vanilla clients accept.
 * <p>
 * Generating a copy takes seconds, so it runs in the background: a cache miss
 * only schedules the work ({@link #restoreAsync}). A login may wait a bounded
 * time for work that is under way ({@link #await}), so that the skin is there
 * on the first login rather than on the next; {@link #peek} serves the copy
 * once it is done.
 * <p>
 * A failure only backs off the one skin it happened for. One player's skin that
 * MineSkin cannot handle must not cost everybody else theirs.
 */
public final class MineSkinRestorer {

    private static final String MINESKIN_API = "https://api.mineskin.org/generate/url";

    private static final int CONNECT_TIMEOUT_MS = 3000;
    // generation downloads the skin and uploads it through a Minecraft account: slow, but
    // it runs in the background
    private static final int READ_TIMEOUT_MS = 30000;

    private static final long FAIL_RETRY_MS = 10 * 60_000;
    private static final long BUSY_RETRY_MS = 30_000;
    private static final long RATE_LIMIT_DEFAULT_MS = 60_000;
    private static final long RATE_LIMIT_MAX_MS = 15 * 60_000;

    // Cache: skinImageUrl → Result
    private static final Map<String, Result> CACHE = new ConcurrentHashMap<>();
    // skins whose copy is being generated right now; the future completes with the copy,
    // or with null when the generation fails
    private static final Map<String, CompletableFuture<Result>> IN_FLIGHT = new ConcurrentHashMap<>();
    // skinImageUrl → earliest time a failed generation may be tried again
    private static final Map<String, Long> RETRY_AT = new ConcurrentHashMap<>();
    // set when MineSkin answers 429: that is about us, not about a particular skin
    private static volatile long rateLimitedUntil = 0;

    // Bounded on purpose: queueing is fine, piling up without limit is not
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "MineSkin-Restorer");
                thread.setDaemon(true);
                return thread;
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
     * Returns true if the given URL is hosted by Mojang and doesn't need restoration.
     */
    public static boolean isMojangDomain(String url) {
        if (url == null || url.isEmpty()) {
            return true;
        }
        String host;
        try {
            host = new URI(url).getHost();
        } catch (URISyntaxException e) {
            return false;
        }
        if (host == null) {
            return false;
        }
        String domain = host.toLowerCase(Locale.ROOT);
        return domain.equals("mojang.com") || domain.equals("minecraft.net")
                || domain.endsWith(".mojang.com") || domain.endsWith(".minecraft.net");
    }

    /**
     * Never blocks.
     *
     * @param skinImageUrl the direct URL to the skin PNG image
     * @return the Mojang-signed textures, if a copy has been generated for this skin already
     */
    public static Optional<Result> peek(String skinImageUrl) {
        return Optional.ofNullable(CACHE.get(skinImageUrl));
    }

    /**
     * Starts generating the Mojang-signed copy of a skin in the background and returns
     * immediately; the copy becomes visible to {@link #peek} once it is done.
     * Does nothing if the skin is already cached, recently failed, or MineSkin is
     * rate-limiting us.
     *
     * @param skinImageUrl the direct URL to the skin PNG image
     * @return whether a generation is under way for this skin, started now or earlier
     */
    public static boolean restoreAsync(String skinImageUrl) {
        if (skinImageUrl == null || skinImageUrl.isEmpty() || CACHE.containsKey(skinImageUrl)) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now < rateLimitedUntil) {
            return false;
        }
        Long retryAt = RETRY_AT.get(skinImageUrl);
        if (retryAt != null && now < retryAt) {
            return false;
        }
        CompletableFuture<Result> future = new CompletableFuture<>();
        if (IN_FLIGHT.putIfAbsent(skinImageUrl, future) != null) {
            return true;
        }
        if (CACHE.containsKey(skinImageUrl)) {
            // a generation that was under way at the first check has finished since
            IN_FLIGHT.remove(skinImageUrl);
            return false;
        }
        try {
            EXECUTOR.execute(() -> generate(skinImageUrl, future));
        } catch (RejectedExecutionException e) {
            // the queue is full: try again later rather than never
            IN_FLIGHT.remove(skinImageUrl);
            RETRY_AT.put(skinImageUrl, now + BUSY_RETRY_MS);
            return false;
        }
        return true;
    }

    /**
     * Waits for the copy of a skin that is being generated, for at most the given time.
     * Never waits when nothing is being generated for the skin.
     *
     * @param skinImageUrl the direct URL to the skin PNG image
     * @param timeoutMs how long to wait at most
     * @return the copy, if it was ready in time
     */
    public static Optional<Result> await(String skinImageUrl, long timeoutMs) {
        CompletableFuture<Result> future = IN_FLIGHT.get(skinImageUrl);
        if (future == null || timeoutMs <= 0) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(future.get(timeoutMs, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (TimeoutException | ExecutionException e) {
            return Optional.empty();
        }
    }

    private static void generate(String skinImageUrl, CompletableFuture<Result> future) {
        Result result = null;
        try {
            result = doRestore(skinImageUrl);
            if (result != null) {
                CACHE.put(skinImageUrl, result);
                RETRY_AT.remove(skinImageUrl);
                MultiYggdrasilInjector.log("INFO",
                        "MineSkin restored skin: " + skinImageUrl + " -> textures.minecraft.net");
            } else {
                RETRY_AT.put(skinImageUrl, System.currentTimeMillis() + FAIL_RETRY_MS);
            }
        } catch (Exception e) {
            RETRY_AT.put(skinImageUrl, System.currentTimeMillis() + FAIL_RETRY_MS);
            MultiYggdrasilInjector.log("WARNING",
                    "MineSkin restore failed for " + skinImageUrl + ": " + e.getMessage());
        } finally {
            // before the entry goes: whoever is waiting on the future gets the answer
            future.complete(result);
            IN_FLIGHT.remove(skinImageUrl);
        }
    }

    private static Result doRestore(String skinImageUrl) throws Exception {
        String requestBody = "{\"url\":\"" + escapeJson(skinImageUrl) + "\"}";
        byte[] reqBytes = requestBody.getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = (HttpURLConnection) new URI(MINESKIN_API).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", "MultiYggdrasilInjector/1.0");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        try {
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
                if (result == null) {
                    MultiYggdrasilInjector.log("WARNING", "MineSkin response did not contain signed textures for " + skinImageUrl);
                }
                return result;
            }

            String errBody = "";
            try (InputStream err = conn.getErrorStream()) {
                if (err != null) {
                    errBody = new String(readAllBytes(err), StandardCharsets.UTF_8);
                }
            } catch (Exception ignored) {}
            if (code == 429) {
                long wait = retryAfterMillis(conn.getHeaderField("Retry-After"));
                rateLimitedUntil = System.currentTimeMillis() + wait;
            }
            MultiYggdrasilInjector.log("WARNING",
                    "MineSkin API returned " + code + ": " + errBody);
            return null;
        } finally {
            conn.disconnect();
        }
    }

    private static long retryAfterMillis(String headerValue) {
        long seconds;
        try {
            seconds = Long.parseLong(headerValue.trim());
        } catch (NumberFormatException e) {
            return RATE_LIMIT_DEFAULT_MS;
        }
        return Math.max(5000, Math.min(seconds * 1000, RATE_LIMIT_MAX_MS));
    }

    private static Result parseResponse(String json) {
        try {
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
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) {
            buf.write(tmp, 0, n);
        }
        return buf.toByteArray();
    }
}
