package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;
import static moe.yushi.authlibinjector.util.UUIDUtils.toUnsignedUUID;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
import moe.yushi.authlibinjector.internal.org.json.simple.parser.ParseException;
import moe.yushi.authlibinjector.yggdrasil.GameProfile;
import moe.yushi.authlibinjector.yggdrasil.GameProfile.PropertyValue;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilAPIProvider;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilClient;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilResponseBuilder;

/**
 * Multi-source profile query filter that queries ALL configured Yggdrasil sources
 * and merges the properties.
 * <p>
 * Handles both the legacy sessionserver.mojang.com path (Yggdrasil format response)
 * and the modern api.minecraftservices.com path (Mojang services format response).
 */
public class MultiSourceQueryProfileFilter implements URLFilter {

    private static final Pattern SESSION_PATH_REGEX =
        Pattern.compile("^/session/minecraft/profile/(?<uuid>[0-9a-f]{32})$");
    private static final Pattern SERVICES_PATH_REGEX =
        Pattern.compile("^/minecraft/profile/(?<uuid>[0-9a-f]{32})$");

    private final List<BaseYggdrasilSource> sources;

    public MultiSourceQueryProfileFilter(List<BaseYggdrasilSource> sources) {
        this.sources = sources;
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("sessionserver.mojang.com")
            || domain.equals("api.minecraftservices.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session) {
        boolean isServicesApi = domain.equals("api.minecraftservices.com");

        Matcher matcher;
        if (isServicesApi) {
            matcher = SERVICES_PATH_REGEX.matcher(path);
        } else {
            matcher = SESSION_PATH_REGEX.matcher(path);
        }
        if (!matcher.find()) {
            return Optional.empty();
        }

        UUID uuid;
        try {
            uuid = moe.yushi.authlibinjector.util.UUIDUtils.fromUnsignedUUID(matcher.group("uuid"));
        } catch (IllegalArgumentException e) {
            return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
        }

        boolean withSignature = false;
        List<String> unsignedValues = session.getParameters().get("unsigned");
        if (unsignedValues != null && unsignedValues.get(0).equals("false")) {
            withSignature = true;
        }

        MultiYggdrasilInjector.log("INFO",
            "Profile query: domain=" + domain + " uuid=" + uuid + " services=" + isServicesApi);

        if (isServicesApi) {
            return handleServicesApi(uuid);
        } else {
            return handleSessionApi(uuid, withSignature);
        }
    }

    // ── Legacy session API path: return Yggdrasil format ──

    private Optional<Response> handleSessionApi(UUID uuid, boolean withSignature) {
        GameProfile merged = null;
        for (BaseYggdrasilSource source : sources) {
            YggdrasilClient client = clientFor(source);
            try {
                Optional<GameProfile> result = client.queryProfile(uuid, withSignature);
                if (result.isPresent()) {
                    GameProfile profile = result.get();
                    MultiYggdrasilInjector.log("INFO",
                            "Profile session OK [" + source.getName() + "] uuid=" + uuid);
                    if (merged == null) {
                        merged = profile;
                    } else {
                        for (Map.Entry<String, PropertyValue> entry : profile.properties.entrySet()) {
                            if (!merged.properties.containsKey(entry.getKey())) {
                                merged.properties.put(entry.getKey(), entry.getValue());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                MultiYggdrasilInjector.log("WARNING",
                        "Profile query [" + uuid + "] error [" + source.getName() + "]: " + e.getMessage());
            }
        }

        if (merged != null) {
            boolean hasTex = merged.properties != null && merged.properties.containsKey("textures");
            MultiYggdrasilInjector.log("INFO",
                    "Profile session MERGED uuid=" + uuid
                    + " name=" + merged.name + " hasTextures=" + hasTex);
            return Optional.of(Response.newFixedLength(Status.OK, null,
                    YggdrasilResponseBuilder.queryProfile(merged, withSignature)));
        }
        return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
    }

    // ── Modern services API path: query Yggdrasil profile, convert to Mojang format ──

    private Optional<Response> handleServicesApi(UUID uuid) {
        String uuidStr = uuid.toString();
        String name = null;
        List<SkinEntry> skins = new ArrayList<>();
        List<CapeEntry> capes = new ArrayList<>();
        Set<String> seenSkinUrls = new LinkedHashSet<>();
        Set<String> seenCapeUrls = new LinkedHashSet<>();

        for (BaseYggdrasilSource source : sources) {
            String profileUrl = source.getSessionRoot() + "/session/minecraft/profile/" + toUnsignedUUID(uuid);
            try {
                JSONObject yggResponse = httpGetJson(profileUrl);
                if (yggResponse == null || !yggResponse.containsKey("id")) {
                    continue;
                }

                if (name == null) {
                    name = (String) yggResponse.get("name");
                }

                JSONArray properties = (JSONArray) yggResponse.get("properties");
                if (properties == null) continue;

                for (Object pObj : properties) {
                    JSONObject prop = (JSONObject) pObj;
                    if (!"textures".equals(prop.get("name"))) continue;
                    String value = (String) prop.get("value");
                    if (value == null) continue;

                    JSONObject textures = parseTexturesJson(value);
                    if (textures == null) continue;
                    JSONObject texturesObj = (JSONObject) textures.get("textures");
                    if (texturesObj == null) continue;

                    // SKIN
                    JSONObject skin = (JSONObject) texturesObj.get("SKIN");
                    if (skin != null) {
                        String skinUrl = (String) skin.get("url");
                        if (skinUrl != null && seenSkinUrls.add(skinUrl)) {
                            JSONObject meta = (JSONObject) skin.get("metadata");
                            String variant = (meta != null && "slim".equals(meta.get("model"))) ? "SLIM" : "CLASSIC";
                            skins.add(new SkinEntry(skinUrl, variant));
                        }
                    }

                    // CAPE
                    JSONObject cape = (JSONObject) texturesObj.get("CAPE");
                    if (cape != null) {
                        String capeUrl = (String) cape.get("url");
                        if (capeUrl != null && seenCapeUrls.add(capeUrl)) {
                            capes.add(new CapeEntry(capeUrl));
                        }
                    }
                }

                MultiYggdrasilInjector.log("INFO",
                        "Profile services OK [" + source.getName() + "] uuid=" + uuid
                            + " skins=" + skins.size() + " capes=" + capes.size());
            } catch (Exception e) {
                MultiYggdrasilInjector.log("WARNING",
                        "Profile services query [" + uuid + "] error [" + source.getName() + "]: " + e.getMessage());
            }
        }

        if (name == null) {
            return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
        }

        return Optional.of(Response.newFixedLength(Status.OK, null,
                buildServicesResponse(uuidStr, name, skins, capes)));
    }

    @SuppressWarnings("unchecked")
    private static String buildServicesResponse(String uuidStr, String name,
            List<SkinEntry> skins, List<CapeEntry> capes) {
        JSONObject response = new JSONObject();
        response.put("id", uuidStr);
        response.put("name", name);

        JSONArray skinArr = new JSONArray();
        for (SkinEntry s : skins) {
            JSONObject skinObj = new JSONObject();
            skinObj.put("id", uuidFromString(s.url));
            skinObj.put("state", "ACTIVE");
            skinObj.put("url", s.url);
            skinObj.put("variant", s.variant);
            skinObj.put("alias", "");
            skinArr.add(skinObj);
        }
        response.put("skins", skinArr);

        JSONArray capeArr = new JSONArray();
        for (CapeEntry c : capes) {
            JSONObject capeObj = new JSONObject();
            capeObj.put("id", uuidFromString(c.url));
            capeObj.put("state", "ACTIVE");
            capeObj.put("url", c.url);
            capeObj.put("alias", "cape");
            capeArr.add(capeObj);
        }
        response.put("capes", capeArr);

        return response.toJSONString();
    }

    private static String uuidFromString(String input) {
        long hash = input.hashCode();
        return String.format("%08x-%04x-%04x-%04x-%012x",
                hash & 0xFFFFFFFFL,
                (hash >>> 32) & 0xFFFF,
                (hash >>> 48) & 0xFFFF,
                (hash >>> 48) & 0xFFFF,
                hash);
    }

    // ── Yggdrasil client (for session path) ──

    private static YggdrasilClient clientFor(BaseYggdrasilSource source) {
        return new YggdrasilClient(new YggdrasilAPIProvider() {
            @Override
            public String queryUUIDsByNames() {
                return source.getProfilesRoot() + "/minecraft";
            }

            @Override
            public String queryProfile(UUID uuid) {
                return source.getSessionRoot() + "/session/minecraft/profile/" + toUnsignedUUID(uuid);
            }
        });
    }

    // ── HTTP helpers ──

    private static JSONObject httpGetJson(String urlStr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != 200) {
                conn.disconnect();
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                return (JSONObject) new JSONParser().parse(new String(readAllBytes(in), UTF_8));
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject parseTexturesJson(String base64Value) {
        try {
            String json = new String(Base64.getDecoder().decode(base64Value), UTF_8);
            return (JSONObject) new JSONParser().parse(json);
        } catch (Exception e) {
            return null;
        }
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

    // ── Data classes ──

    private static class SkinEntry {
        final String url;
        final String variant;
        SkinEntry(String url, String variant) { this.url = url; this.variant = variant; }
    }

    private static class CapeEntry {
        final String url;
        CapeEntry(String url) { this.url = url; }
    }
}
