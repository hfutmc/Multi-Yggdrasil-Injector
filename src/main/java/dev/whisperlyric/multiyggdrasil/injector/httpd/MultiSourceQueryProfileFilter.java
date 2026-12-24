package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;
import static moe.yushi.authlibinjector.util.UUIDUtils.toUnsignedUUID;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
import moe.yushi.authlibinjector.yggdrasil.YggdrasilResponseBuilder;

/**
 * Multi-source profile query filter, routed through {@link SourceRouter}.
 * <p>
 * Handles both the legacy sessionserver.mojang.com path (Yggdrasil format response)
 * and the modern api.minecraftservices.com path (Mojang services format response).
 */
public class MultiSourceQueryProfileFilter implements URLFilter {

    private static final Pattern SESSION_PATH_REGEX =
        Pattern.compile("^/session/minecraft/profile/(?<uuid>[0-9a-f]{32})$");
    private static final Pattern SERVICES_PATH_REGEX =
        Pattern.compile("^/minecraft/profile/(?<uuid>[0-9a-f]{32})$");

    private final SourceRouter router;
    private final UpstreamClient http;

    public MultiSourceQueryProfileFilter(SourceRouter router) {
        this.router = router;
        this.http = router.getHttp();
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("sessionserver.mojang.com")
            || domain.equals("api.minecraftservices.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session) {
        boolean isServicesApi = domain.equals("api.minecraftservices.com");

        Matcher matcher = (isServicesApi ? SERVICES_PATH_REGEX : SESSION_PATH_REGEX).matcher(path);
        if (!matcher.find() || !session.getMethod().equals("GET")) {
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

        MultiYggdrasilInjector.log("DEBUG",
            "Profile query: domain=" + domain + " uuid=" + uuid + " services=" + isServicesApi);

        if (isServicesApi) {
            return handleServicesApi(uuid);
        } else {
            return handleSessionApi(uuid, withSignature);
        }
    }

    // ── Legacy session API path: return Yggdrasil format ──

    private Optional<Response> handleSessionApi(UUID uuid, boolean withSignature) {
        SourceRouter.Result<JSONObject> result = router.lookup(SourceRouter.uuidKey(uuid), true,
                source -> queryProfile(source, uuid, withSignature));

        Optional<JSONObject> profile = result.value();
        if (!profile.isPresent()) {
            return Optional.of(Response.newFixedLength(
                    result.isComplete() ? Status.NO_CONTENT : Status.SERVICE_UNAVAILABLE, null, null));
        }

        MultiYggdrasilInjector.log("INFO",
                "Profile session OK uuid=" + uuid + " name=" + profile.get().get("name")
                + " hasTextures=" + hasTextures(profile.get()));
        return Optional.of(Response.newFixedLength(Status.OK, null,
                YggdrasilResponseBuilder.queryProfile(toGameProfile(profile.get()), withSignature)));
    }

    // ── Modern services API path: query Yggdrasil profile, convert to Mojang format ──

    private Optional<Response> handleServicesApi(UUID uuid) {
        SourceRouter.Result<JSONObject> result = router.lookup(SourceRouter.uuidKey(uuid), true,
                source -> queryProfile(source, uuid, true));

        Optional<JSONObject> profile = result.value();
        if (!profile.isPresent()) {
            return Optional.of(Response.newFixedLength(
                    result.isComplete() ? Status.NO_CONTENT : Status.SERVICE_UNAVAILABLE, null, null));
        }

        List<SkinEntry> skins = new ArrayList<>();
        List<CapeEntry> capes = new ArrayList<>();
        collectTextures(profile.get(), skins, capes);

        MultiYggdrasilInjector.log("INFO",
                "Profile services OK uuid=" + uuid + " name=" + profile.get().get("name")
                + " skins=" + skins.size() + " capes=" + capes.size());
        return Optional.of(Response.newFixedLength(Status.OK, null,
                buildServicesResponse(uuid.toString(), (String) profile.get().get("name"), skins, capes)));
    }

    /**
     * Queries one source's session API for the profile.
     * A match is the parsed Yggdrasil JSON; the player is known by UUID, so only one source
     * can answer for it and "not found" from the remembered source is final.
     */
    private SourceRouter.Answer<JSONObject> queryProfile(BaseYggdrasilSource source, UUID uuid, boolean withSignature)
            throws IOException {
        String url = source.getSessionRoot() + "/session/minecraft/profile/" + toUnsignedUUID(uuid);
        if (withSignature) {
            url += "?unsigned=false";
        }
        UpstreamClient.Result response = http.get(url);
        if (response.status == 204 || response.status == 404) {
            return SourceRouter.Answer.notFound();
        }
        if (response.status != 200) {
            MultiYggdrasilInjector.log("WARNING", "Profile query [" + uuid + "] on [" + source.getName()
                    + "] returned HTTP " + response.status);
            return SourceRouter.Answer.invalid();
        }
        try {
            JSONObject json = (JSONObject) new JSONParser().parse(response.body);
            if (json.get("id") == null) {
                return SourceRouter.Answer.notFound();
            }
            return SourceRouter.Answer.found(json);
        } catch (ParseException | RuntimeException e) {
            MultiYggdrasilInjector.log("WARNING", "Profile query [" + uuid + "] on [" + source.getName()
                    + "] returned malformed data: " + e.getMessage());
            return SourceRouter.Answer.invalid();
        }
    }

    private static GameProfile toGameProfile(JSONObject json) {
        GameProfile profile = new GameProfile();
        profile.id = parseUuid((String) json.get("id"));
        profile.name = (String) json.get("name");
        profile.properties = new LinkedHashMap<>();
        JSONArray properties = (JSONArray) json.get("properties");
        if (properties != null) {
            for (Object obj : properties) {
                JSONObject property = (JSONObject) obj;
                PropertyValue value = new PropertyValue();
                value.value = (String) property.get("value");
                value.signature = (String) property.get("signature");
                profile.properties.put((String) property.get("name"), value);
            }
        }
        return profile;
    }

    private static UUID parseUuid(String id) {
        String raw = id.trim();
        return raw.length() == 36 ? UUID.fromString(raw) : moe.yushi.authlibinjector.util.UUIDUtils.fromUnsignedUUID(raw);
    }

    private static boolean hasTextures(JSONObject profile) {
        JSONArray properties = (JSONArray) profile.get("properties");
        if (properties == null) {
            return false;
        }
        for (Object obj : properties) {
            if ("textures".equals(((JSONObject) obj).get("name"))) {
                return true;
            }
        }
        return false;
    }

    /** Reads the skins and capes out of a Yggdrasil profile's textures properties. */
    private static void collectTextures(JSONObject profile, List<SkinEntry> skins, List<CapeEntry> capes) {
        Set<String> seenSkinUrls = new LinkedHashSet<>();
        Set<String> seenCapeUrls = new LinkedHashSet<>();
        JSONArray properties = (JSONArray) profile.get("properties");
        if (properties == null) {
            return;
        }
        for (Object obj : properties) {
            JSONObject property = (JSONObject) obj;
            if (!"textures".equals(property.get("name"))) {
                continue;
            }
            String value = (String) property.get("value");
            if (value == null) {
                continue;
            }

            JSONObject textures = parseTexturesJson(value);
            if (textures == null) {
                continue;
            }
            JSONObject texturesObj = (JSONObject) textures.get("textures");
            if (texturesObj == null) {
                continue;
            }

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
    }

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

    private static JSONObject parseTexturesJson(String base64Value) {
        try {
            String json = new String(Base64.getDecoder().decode(base64Value), UTF_8);
            return (JSONObject) new JSONParser().parse(json);
        } catch (Exception e) {
            return null;
        }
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
