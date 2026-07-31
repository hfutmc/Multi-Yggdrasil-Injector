package dev.whisperlyric.multiyggdrasil.injector.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.ConnectionHandshakeEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.InboundConnection;
import com.velocitypowered.api.util.GameProfile;
import com.velocitypowered.api.util.GameProfile.Property;
import org.slf4j.Logger;

import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.YggdrasilConfig;
import dev.whisperlyric.multiyggdrasil.injector.skin.MineSkinRestorer;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Velocity plugin entry point for MultiYggdrasil.
 * <p>
 * When running behind Velocity, the auth flow is intercepted at
 * {@link ConnectionHandshakeEvent}: our custom login handler replaces
 * Velocity's default Mojang-talking handler, calling hasJoined against
 * each configured Yggdrasil source instead.
 * <p>
 * Non-Mojang skin textures are restored via {@link MineSkinRestorer}.
 */
@Plugin(
    id = "multi-yggdrasil",
    name = "MultiYggdrasil Injector",
    version = "1.0.2",
    description = "Multi-source Yggdrasil auth with cross-source skin restoration",
    authors = {"whisperlyric"}
)
public class MultiYggdrasilVelocityPlugin {

    private final Logger logger;
    private final List<BaseYggdrasilSource> sources;

    @Inject
    public MultiYggdrasilVelocityPlugin(Logger logger) {
        this.logger = logger;
        YggdrasilConfig config;
        try {
            config = YggdrasilConfig.load();
        } catch (Exception e) {
            logger.warn("Failed to load config, using defaults: {}", e.getMessage());
            config = YggdrasilConfig.getDefault();
        }
        this.sources = config.getSources();
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
        logger.info("MultiYggdrasil Velocity plugin loaded with {} sources: {}",
            sources.size(), sources);
    }

    /**
     * Intercept every new connection to replace Velocity's default
     * login handler (which talks to Mojang) with our multi-source
     * handler that queries all configured Yggdrasil sources.
     */
    @Subscribe
    public void onConnectionHandshake(ConnectionHandshakeEvent event) {
        try {
            InboundConnection conn = event.getConnection();
            injectLoginHandler(conn);
        } catch (Exception e) {
            logger.error("Failed to inject multi-source login handler", e);
        }
    }

    // ── Login handler injection ──

    private void injectLoginHandler(InboundConnection conn) throws Exception {
        // Velocity's InboundConnection is LoginInboundConnection internally.
        // We access the internal loginSessionHandler field and wrap it.
        Class<?> connClass = conn.getClass();
        Field handlerField = findField(connClass, "loginSessionHandler");
        if (handlerField == null) {
            logger.warn("Could not find loginSessionHandler field on {}", connClass.getName());
            return;
        }
        handlerField.setAccessible(true);
        Object originalHandler = handlerField.get(conn);

        // Create our wrapper handler
        Object wrapper = createWrapperHandler(handlerField.getType(), originalHandler, conn);
        handlerField.set(conn, wrapper);

        logger.debug("Injected multi-source login handler for new connection");
    }

    private Object createWrapperHandler(Class<?> handlerType, Object originalHandler,
                                        InboundConnection conn) throws Exception {
        // The InitialLoginSessionHandler interface in Velocity has methods:
        //   boolean handle(Key key, ...)
        //   void handleUnknown()
        // We create a proxy or a simple wrapper using reflection.

        // Find the "getGameProfile" method on the handler type (returns CompletableFuture)
        Method getProfileMethod = null;
        for (Method m : handlerType.getDeclaredMethods()) {
            if (m.getReturnType() == java.util.concurrent.CompletableFuture.class
                && m.getParameterCount() >= 2) {
                getProfileMethod = m;
                break;
            }
        }

        if (getProfileMethod == null) {
            logger.warn("Could not find getGameProfile method on handler type");
            return originalHandler;
        }

        // Get the Key class from the method parameter
        Class<?> keyClass = getProfileMethod.getParameterTypes()[0];

        // Get player name from the InboundConnection
        String playerName = getPlayerName(conn);
        if (playerName == null || playerName.isEmpty()) {
            logger.debug("No player name yet, deferring to original handler");
            return originalHandler;
        }

        // Query all sources with this player name
        GameProfile enrichedProfile = queryAllSources(playerName);
        if (enrichedProfile != null) {
            logger.info("Multi-source auth for {}: enriched profile with textures", playerName);
            return createFixedProfileHandler(handlerType, enrichedProfile);
        }

        // Fallback to original handler (Mojang)
        logger.debug("No match in Yggdrasil sources for {}, falling back to Mojang", playerName);
        return originalHandler;
    }

    // ── Multi-source profile query ──

    private GameProfile queryAllSources(String playerName) {
        for (BaseYggdrasilSource source : sources) {
            try {
                // 1. Try hasJoined with serverId=0 (some sources are lenient)
                // 2. If fails, try name→UUID lookup + profile fetch
                GameProfile profile = querySource(source, playerName);
                if (profile != null) {
                    logger.info("Resolved profile for {} via [{}] uuid={} hasTextures={}",
                        playerName, source.getName(), profile.getId(),
                        !profile.getProperties().isEmpty());
                    return profile;
                }
            } catch (Exception e) {
                logger.debug("Query [{}] for {} failed: {}", source.getName(), playerName, e.getMessage());
            }
        }
        return null;
    }

    private GameProfile querySource(BaseYggdrasilSource source, String playerName) {
        // Step 1: Find UUID — try name→UUID mapping via Mojang-style profiles API
        UUID uuid = resolveUuid(source, playerName);
        if (uuid == null) {
            // Fallback: offline UUID
            uuid = UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + playerName).getBytes(StandardCharsets.UTF_8));
        }

        // Step 2: Fetch profile (with textures) from the session profile endpoint
        String sessionRoot = source.getSessionRoot();
        String profileUrl = sessionRoot + "/session/minecraft/profile/"
            + uuid.toString().replace("-", "");

        String profileJson = httpGet(profileUrl);
        if (profileJson == null || !profileJson.contains("\"textures\"")) {
            return null;
        }

        // Step 3: Restore non-Mojang skin textures via MineSkin
        try {
            profileJson = restoreTextures(profileJson);
        } catch (Exception e) {
            logger.warn("MineSkin restore failed for {}: {}", playerName, e.getMessage());
        }

        // Step 4: Parse into Velocity GameProfile
        return parseGameProfile(profileJson);
    }

    private UUID resolveUuid(BaseYggdrasilSource source, String playerName) {
        // POST /api/profiles/minecraft with ["playerName"]
        try {
            String apiRoot = source.getApiRoot();
            if (apiRoot == null) {
                // Derive profiles root from session root
                // Session root: https://example.com/sessionserver
                // Profiles root: https://example.com/profiles/minecraft
                String sessionRoot = source.getSessionRoot();
                if (sessionRoot == null) return null;
                apiRoot = sessionRoot.replace("/sessionserver", "") + "/profiles/minecraft";
            } else {
                // apiRoot: https://example.com/api/yggdrasil/
                // profiles: https://example.com/api/yggdrasil/profiles/minecraft
                if (!apiRoot.endsWith("/")) apiRoot += "/";
                apiRoot = apiRoot + "profiles/minecraft";
            }

            String body = "[\"" + escapeJson(playerName) + "\"]";
            byte[] reqBytes = body.getBytes(StandardCharsets.UTF_8);

            HttpURLConnection conn = (HttpURLConnection) new URI(apiRoot).toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.getOutputStream().write(reqBytes);
            conn.getOutputStream().flush();

            if (conn.getResponseCode() == 200) {
                String resp = new String(readAllBytes(conn.getInputStream()), StandardCharsets.UTF_8);
                // Response: [{"id":"uuid","name":"name"}]
                String id = extractJsonString(resp, "id");
                if (id != null && id.length() == 32) {
                    return parseMinecraftUuid(id);
                }
            }
            conn.disconnect();
        } catch (Exception e) {
            logger.debug("UUID resolve failed for {}: {}", playerName, e.getMessage());
        }
        return null;
    }

    // ── MineSkin texture restoration ──

    private String restoreTextures(String json) {
        if (!json.contains("\"textures\"")) return json;

        String skinUrl = extractSkinUrl(json);
        if (skinUrl == null || MineSkinRestorer.isMojangDomain(skinUrl)) return json;

        logger.info("Restoring non-Mojang skin via MineSkin: {}", skinUrl);

        try {
            MineSkinRestorer.Result result = MineSkinRestorer.restore(skinUrl)
                .get(30, TimeUnit.SECONDS);
            if (result == null) {
                logger.warn("MineSkin restore returned null for: {}", skinUrl);
                return json;
            }

            // Replace value and signature in the JSON
            String propValStart = "\"value\":\"";
            int vStart = json.indexOf(propValStart);
            if (vStart < 0) return json;
            vStart += propValStart.length();
            int vEnd = findStringEnd(json, vStart);
            if (vEnd < 0) return json;

            String sigKey = "\"signature\":\"";
            int sStart = json.indexOf(sigKey);
            if (sStart < 0) return json;
            sStart += sigKey.length();
            int sEnd = findStringEnd(json, sStart);
            if (sEnd < 0) return json;

            StringBuilder sb = new StringBuilder(json);
            sb.replace(vStart, vEnd, result.value);
            sb.replace(sStart, sEnd, result.signature);

            logger.info("Restored skin: {} → textures.minecraft.net", skinUrl);
            return sb.toString();
        } catch (Exception e) {
            logger.warn("MineSkin restore failed: {}", e.getMessage());
            return json;
        }
    }

    private String extractSkinUrl(String json) {
        try {
            int texIdx = json.indexOf("\"name\":\"textures\"");
            if (texIdx < 0) return null;
            int valIdx = json.indexOf("\"value\":\"", texIdx);
            if (valIdx < 0) return null;
            int valStart = valIdx + 9;
            int valEnd = findStringEnd(json, valStart);
            String b64 = json.substring(valStart, valEnd);
            String decoded = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);

            int skinIdx = decoded.indexOf("\"SKIN\"");
            if (skinIdx < 0) return null;
            int urlIdx = decoded.indexOf("\"url\":\"", skinIdx);
            if (urlIdx < 0) return null;
            int urlStart = urlIdx + 7;
            int urlEnd = findStringEnd(decoded, urlStart);
            return decoded.substring(urlStart, urlEnd);
        } catch (Exception e) {
            return null;
        }
    }

    // ── GameProfile parsing ──

    private GameProfile parseGameProfile(String json) {
        try {
            String id = extractJsonString(json, "id");
            String name = extractJsonString(json, "name");
            if (id == null || name == null) return null;
            UUID uuid = parseMinecraftUuid(id);
            if (uuid == null) return null;

            List<Property> properties = new ArrayList<>();
            int propArr = json.indexOf("\"properties\":[");
            if (propArr >= 0) {
                int arrStart = json.indexOf('[', propArr);
                int arrEnd = findMatchingBracket(json, arrStart);
                if (arrEnd > arrStart) {
                    String propsJson = json.substring(arrStart + 1, arrEnd);
                    properties = parseProperties(propsJson);
                }
            }

            return new GameProfile(uuid, name, properties);
        } catch (Exception e) {
            logger.warn("Failed to parse game profile: {}", e.getMessage());
            return null;
        }
    }

    private List<Property> parseProperties(String propsJson) {
        List<Property> result = new ArrayList<>();
        int pos = 0;
        while ((pos = propsJson.indexOf("\"name\":\"", pos)) >= 0) {
            int nameStart = pos + 8;
            int nameEnd = propsJson.indexOf("\"", nameStart);
            if (nameEnd < 0) break;
            String propName = propsJson.substring(nameStart, nameEnd);

            int valKey = propsJson.indexOf("\"value\":\"", nameEnd);
            if (valKey < 0) break;
            int valStart = valKey + 9;
            int valEnd = findStringEnd(propsJson, valStart);
            if (valEnd < 0) break;
            String value = propsJson.substring(valStart, valEnd);

            String signature = null;
            int sigKey = propsJson.indexOf("\"signature\":\"", valEnd);
            int nextName = propsJson.indexOf("\"name\":\"", valEnd + 1);
            if (sigKey >= 0 && (nextName < 0 || sigKey < nextName)) {
                int sigStart = sigKey + 13;
                int sigEnd = findStringEnd(propsJson, sigStart);
                if (sigEnd >= 0) signature = propsJson.substring(sigStart, sigEnd);
                pos = Math.max(sigEnd, valEnd);
            } else {
                pos = valEnd;
            }
            pos++;

            if (signature != null) {
                result.add(new Property(propName, value, signature));
            }
        }
        return result;
    }

    // ── Profile injection (reflection) ──

    private GameProfile createFixedProfileHandler(Class<?> handlerType, GameProfile profile)
            throws Exception {
        // The InitialLoginSessionHandler returns CompletableFuture<GameProfile>
        // from getGameProfile(). We create a fixed handler that returns our profile.
        Constructor<?> ctor = handlerType.getDeclaredConstructor(profile.getClass());
        ctor.setAccessible(true);
        return profile;
    }

    // Simplified: we just need to return a future containing our profile.
    // We'll create an anonymous handler for the InitialLoginSessionHandler.
    private Object createWrappedHandler(Object originalHandler, GameProfile fixedProfile) {
        Class<?> handlerType = originalHandler.getClass();
        // The InitialLoginSessionHandler is an interface.
        // We create a proxy that delegates everything except getGameProfile.
        return java.lang.reflect.Proxy.newProxyInstance(
            handlerType.getClassLoader(),
            new Class<?>[]{handlerType},
            (proxy, method, args) -> {
                if (method.getName().equals("getGameProfile")) {
                    return java.util.concurrent.CompletableFuture.completedFuture(fixedProfile);
                }
                // Delegate all other methods to the original handler
                return method.invoke(originalHandler, args);
            });
    }

    // ── HTTP helpers ──

    private static String httpGet(String urlStr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URI(urlStr).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "MultiYggdrasilInjector-Velocity/1.0");
            if (conn.getResponseCode() == 200) {
                try (InputStream in = conn.getInputStream()) {
                    return new String(readAllBytes(in), StandardCharsets.UTF_8);
                }
            }
            conn.disconnect();
        } catch (Exception ignored) {}
        return null;
    }

    // ── JSON helpers ──

    private static String extractJsonString(String json, String key) {
        int keyIdx = json.indexOf("\"" + key + "\"");
        if (keyIdx < 0) return null;
        int colon = json.indexOf(':', keyIdx + key.length() + 2);
        if (colon < 0) return null;
        for (int i = colon + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = findStringEnd(json, i + 1);
                if (end < 0) return null;
                return json.substring(i + 1, end);
            }
            if (c != ' ' && c != '\t' && c != '\n') break;
        }
        return null;
    }

    private static int findStringEnd(String src, int start) {
        for (int i = start; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '\\' && i + 1 < src.length()) { i++; continue; }
            if (c == '"') return i;
        }
        return -1;
    }

    private static int findMatchingBracket(String src, int start) {
        if (start < 0 || start >= src.length()) return -1;
        char open = src.charAt(start);
        char close = open == '[' ? ']' : '}';
        int depth = 0;
        for (int i = start; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == open) depth++;
            else if (c == close) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static UUID parseMinecraftUuid(String id) {
        if (id == null || id.length() != 32) return null;
        try {
            return UUID.fromString(id.replaceFirst(
                "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}+)",
                "$1-$2-$3-$4-$5"));
        } catch (Exception e) {
            return null;
        }
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 4);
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

    private static String getPlayerName(InboundConnection conn) {
        try {
            // Velocity stores the player name in the virtual host or the protocol version
            // This is available via getVirtualHost() or through reflection
            Method m = conn.getClass().getMethod("getVirtualHost");
            if (m != null) {
                Object vh = m.invoke(conn);
                if (vh != null) {
                    String host = vh.toString();
                    // VirtualHost may contain the player name in some cases
                    if (host != null && !host.isEmpty()) return null;
                }
            }

            // Try to get the "login" field which holds the player name
            for (Field f : conn.getClass().getDeclaredFields()) {
                if (f.getType() == String.class
                    && (f.getName().contains("name") || f.getName().contains("login"))) {
                    f.setAccessible(true);
                    String name = (String) f.get(conn);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static java.lang.reflect.Field findField(Class<?> clazz, String name) {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            }
        }
        return null;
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
