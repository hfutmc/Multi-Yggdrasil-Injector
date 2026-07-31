package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;
import static moe.yushi.authlibinjector.util.IOUtils.CONTENT_TYPE_JSON;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import moe.yushi.authlibinjector.httpd.URLFilter;
import moe.yushi.authlibinjector.httpd.URLProcessor;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.IHTTPSession;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Response;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Status;
import moe.yushi.authlibinjector.internal.org.json.simple.JSONArray;
import moe.yushi.authlibinjector.internal.org.json.simple.JSONObject;
import moe.yushi.authlibinjector.internal.org.json.simple.parser.JSONParser;

/**
 * Multi-source session filter that intercepts hasJoined and join endpoints,
 * trying each configured Yggdrasil source in ordinal order.
 */
public class MultiSourceSessionFilter implements URLFilter {

    private static final Pattern HASJOINED_PATH = Pattern.compile("^/session/minecraft/hasJoined$");
    private static final Pattern JOIN_PATH = Pattern.compile("^/session/minecraft/join$");

    private final List<BaseYggdrasilSource> sources;

    public MultiSourceSessionFilter(List<BaseYggdrasilSource> sources) {
        this.sources = sources;
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("sessionserver.mojang.com") || domain.equals("authserver.mojang.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session)
            throws IOException {
        if (domain.equals("sessionserver.mojang.com")) {
            Matcher m = HASJOINED_PATH.matcher(path);
            if (m.find() && session.getMethod().equals("GET")) {
                return handleHasJoined(session);
            }
        } else if (domain.equals("authserver.mojang.com")) {
            Matcher m = JOIN_PATH.matcher(path);
            if (m.find() && session.getMethod().equals("POST")) {
                return handleJoin(session);
            }
        }
        return Optional.empty();
    }

    private Optional<Response> handleHasJoined(IHTTPSession session) throws IOException {
        String queryString = session.getQueryParameterString();
        if (queryString == null) {
            return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
        }

        for (BaseYggdrasilSource source : sources) {
            String sessionRoot = source.getSessionRoot();
            String urlStr = sessionRoot + "/session/minecraft/hasJoined?" + queryString;

            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);

                int code = conn.getResponseCode();
                if (code == 200) {
                    try (InputStream in = conn.getInputStream()) {
                        byte[] body = readAllBytes(in);
                        String respBody = new String(body, UTF_8);
                        String playerId = extractJsonString(respBody, "id");
                        String playerName = extractJsonString(respBody, "name");
                        boolean hasTextures = respBody.contains("\"textures\"");
                        MultiYggdrasilInjector.log("INFO",
                                "hasJoined OK [" + source.getName() + "] player=" + playerName
                                + " uuid=" + playerId + " hasTextures=" + hasTextures);
                        if (hasTextures) {
                            // Decode the textures Base64 payload to extract skin/cape URLs
                            decodeAndLogTextures(respBody, source.getName(), playerName);
                        }

                        // Rewrite texture URLs to pass client's isAllowedTextureDomain check
                        String stripped = stripTextureSignatures(respBody);
                        boolean sigStripped = !stripped.equals(respBody);
                        respBody = stripped;

                        // Inject profileActions for MC 1.21+ compatibility
                        String modified = injectProfileActions(respBody);
                        if (hasTextures) {
                            MultiYggdrasilInjector.log("DEBUG",
                                    "hasJoined final response [" + source.getName()
                                    + "] urlRewritten=" + sigStripped
                                    + " hasTexturesInProps=" + modified.contains("\"textures\"")
                                    + " bodyLen=" + modified.length());
                        }
                        return Optional.of(
                                Response.newFixedLength(Status.OK, CONTENT_TYPE_JSON, modified));
                    }
                } else if (code != 204) {
                    MultiYggdrasilInjector.log("WARNING",
                            "hasJoined [" + source.getName() + "] code=" + code);
                }
                conn.disconnect();
            } catch (Exception e) {
                MultiYggdrasilInjector.log("WARNING",
                        "hasJoined error [" + source.getName() + "]: " + e.getMessage());
            }
        }

        return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
    }

    private Optional<Response> handleJoin(IHTTPSession session) {
        // Read the join request body
        byte[] joinBody;
        try {
            joinBody = readAllBytes(session.getInputStream());
        } catch (IOException e) {
            return Optional.of(Response.newFixedLength(Status.FORBIDDEN, null, null));
        }

        String joinBodyStr = new String(joinBody, UTF_8);

        for (BaseYggdrasilSource source : sources) {
            String sessionRoot = source.getSessionRoot();
            String urlStr = sessionRoot + "/session/minecraft/join";

            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.getOutputStream().write(joinBody);
                conn.getOutputStream().flush();

                int code = conn.getResponseCode();
                conn.disconnect();
                if (code == 204) {
                    MultiYggdrasilInjector.log("INFO", "join OK [" + source.getName() + "]");
                    return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
                } else if (code != 400 && code != 403) {
                    MultiYggdrasilInjector.log("WARNING",
                            "join [" + source.getName() + "] code=" + code);
                }
            } catch (Exception e) {
                MultiYggdrasilInjector.log("WARNING",
                        "join error [" + source.getName() + "]: " + e.getMessage());
            }
        }

        return Optional.of(Response.newFixedLength(Status.FORBIDDEN, null, null));
    }

    /**
     * Injects "profileActions":[] into the hasJoined response for MC 1.21+ compatibility.
     * MC 1.21's HasJoinedMinecraftServerResponse codec requires this field.
     * Also strips the top-level "name" field (player username) which MC 1.21 doesn't expect,
     * but preserves "name" fields inside property objects (e.g. "name":"textures").
     */
    static String injectProfileActions(String json) {
        // Remove only the top-level "name":"xxx", between "id":"..." and "properties":
        // {"id":"uuid","name":"username","properties":[...]}  →  {"id":"uuid","properties":[...]}
        json = json.replaceFirst("(\"id\":\"[^\"]+\"),\"name\":\"[^\"]*\",", "$1,");

        // Inject profileActions before the closing brace
        if (json.endsWith("}")) {
            json = json.substring(0, json.length() - 1) + ",\"profileActions\":[]}";
        }
        return json;
    }

    /**
     * Extract a JSON string value by key. Returns null if key not found.
     */
    private static String extractJsonString(String json, String key) {
        String pattern = "\"" + key + "\"";
        int keyIdx = json.indexOf(pattern);
        if (keyIdx < 0) return null;
        int colon = json.indexOf(':', keyIdx + pattern.length());
        if (colon < 0) return null;
        int valStart = json.indexOf('"', colon + 1);
        if (valStart < 0) return null;
        StringBuilder val = new StringBuilder();
        for (int i = valStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                val.append(json.charAt(i + 1));
                i++;
            } else if (c == '"') {
                break;
            } else {
                val.append(c);
            }
        }
        return val.toString();
    }

    /**
     * Decode the Base64-encoded textures payload from a hasJoined JSON response
     * and log the actual skin/cape texture URLs.
     */
    private static void decodeAndLogTextures(String json, String sourceName, String playerName) {
        try {
            // Find the "textures" property value
            int texturesIdx = json.indexOf("\"textures\"");
            if (texturesIdx < 0) return;
            int valIdx = json.indexOf("\"value\"", texturesIdx);
            if (valIdx < 0) return;
            int colon = json.indexOf(':', valIdx);
            if (colon < 0) return;
            int quoteStart = json.indexOf('"', colon + 1);
            if (quoteStart < 0) return;
            int quoteEnd = json.indexOf('"', quoteStart + 1);
            if (quoteEnd < 0) return;
            String base64Value = json.substring(quoteStart + 1, quoteEnd);

            String decoded = new String(Base64.getDecoder().decode(base64Value), UTF_8);
            JSONObject payload = (JSONObject) new JSONParser().parse(decoded);
            JSONObject textures = (JSONObject) payload.get("textures");
            if (textures == null) {
                MultiYggdrasilInjector.log("WARNING",
                        "hasJoined [" + sourceName + "] player=" + playerName
                        + " has 'textures' JSON key but no inner textures map");
                return;
            }

            StringBuilder sb = new StringBuilder();
            sb.append("hasJoined TEXTURES [" + sourceName + "] player=" + playerName + " | ");
            JSONObject skin = (JSONObject) textures.get("SKIN");
            if (skin != null) {
                String url = (String) skin.get("url");
                sb.append("SKIN=").append(url != null ? url : "null");
            }
            JSONObject cape = (JSONObject) textures.get("CAPE");
            if (cape != null) {
                String url = (String) cape.get("url");
                if (sb.charAt(sb.length() - 1) != '|') sb.append(", ");
                sb.append("CAPE=").append(url != null ? url : "null");
            }
            MultiYggdrasilInjector.log("INFO", sb.toString());
        } catch (Exception e) {
            MultiYggdrasilInjector.log("WARNING",
                    "Failed to decode textures for [" + sourceName + "]: " + e.getMessage());
        }
    }

    /**
     * Rewrites skin/cape URLs in the textures property to end with
     * {@code .mojang.com} so they pass the client's
     * {@code isAllowedTextureDomain} check (which uses {@code endsWith}).
     * <p>
     * Appending a query parameter trick: the client checks the raw URL
     * string against a domain whitelist using {@code String.endsWith()},
     * so {@code https://littleskin.cn/textures/xxx?a=.mojang.com} will
     * pass the check. The query parameter is ignored by the skin CDN.
     */
    static String stripTextureSignatures(String json) {
        try {
            JSONObject root = (JSONObject) new JSONParser().parse(json);
            Object propsObj = root.get("properties");
            if (!(propsObj instanceof JSONArray)) return json;
            JSONArray properties = (JSONArray) propsObj;
            boolean modified = false;
            for (Object obj : properties) {
                JSONObject prop = (JSONObject) obj;
                if ("textures".equals(prop.get("name"))) {
                    String value = (String) prop.get("value");
                    if (value == null) continue;
                    // Decode the Base64 textures payload
                    String decoded = new String(Base64.getDecoder().decode(value), UTF_8);
                    JSONObject payload = (JSONObject) new JSONParser().parse(decoded);
                    JSONObject textures = (JSONObject) payload.get("textures");
                    if (textures == null) continue;

                    // Append .mojang.com suffix to every texture URL
                    boolean urlChanged = false;
                    for (Object key : textures.keySet()) {
                        JSONObject tex = (JSONObject) textures.get(key);
                        String url = (String) tex.get("url");
                        if (url != null && !url.contains(".mojang.com")) {
                            tex.put("url", url + "?a=.mojang.com");
                            urlChanged = true;
                        }
                    }

                    if (urlChanged) {
                        String reencoded = payload.toJSONString();
                        String newValue = Base64.getEncoder()
                                .encodeToString(reencoded.getBytes(UTF_8));
                        prop.put("value", newValue);
                        modified = true;
                        MultiYggdrasilInjector.log("DEBUG",
                                "Texture URLs rewritten: " + textures);
                    }
                    break;
                }
            }
            if (modified) {
                return root.toJSONString();
            }
        } catch (Exception e) {
            MultiYggdrasilInjector.log("WARNING",
                    "Failed to rewrite texture URLs: " + e.getMessage());
        }
        return json;
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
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
