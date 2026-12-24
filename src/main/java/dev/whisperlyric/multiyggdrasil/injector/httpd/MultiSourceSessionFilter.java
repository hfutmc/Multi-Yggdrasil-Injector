package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;
import static moe.yushi.authlibinjector.util.IOUtils.CONTENT_TYPE_JSON;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import dev.whisperlyric.multiyggdrasil.injector.config.Settings;
import dev.whisperlyric.multiyggdrasil.injector.skin.MineSkinRestorer;
import dev.whisperlyric.multiyggdrasil.injector.transform.AuthlibTimeoutTransformUnit;
import moe.yushi.authlibinjector.httpd.URLFilter;
import moe.yushi.authlibinjector.httpd.URLProcessor;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.IHTTPSession;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Response;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Status;
import moe.yushi.authlibinjector.internal.org.json.simple.JSONArray;
import moe.yushi.authlibinjector.internal.org.json.simple.JSONObject;
import moe.yushi.authlibinjector.internal.org.json.simple.parser.JSONParser;
import moe.yushi.authlibinjector.util.UUIDUtils;

/**
 * Multi-source session filter that intercepts hasJoined and join endpoints.
 * <p>
 * hasJoined is routed through {@link SourceRouter}: the player's source is remembered after
 * the first successful login, and otherwise every source is asked concurrently, so a slow or
 * dead source never delays players of the others. Join tries the sources in priority order,
 * because each attempt has a side effect upstream.
 */
public class MultiSourceSessionFilter implements URLFilter {

    private static final Pattern HASJOINED_PATH = Pattern.compile("^/session/minecraft/hasJoined$");
    private static final Pattern JOIN_PATH = Pattern.compile("^/session/minecraft/join$");
    // answering after the game side gave up on the request is the same as not answering at all
    private static final int SAFETY_MARGIN_MS = 1000;

    private final SourceRouter router;
    private final UpstreamClient http;
    private final boolean skinRestore;
    private final int skinWaitMs;
    private final int gameTimeoutMs;

    public MultiSourceSessionFilter(SourceRouter router, Settings settings) {
        this.router = router;
        this.http = router.getHttp();
        this.skinRestore = settings.isSkinRestore();
        this.skinWaitMs = settings.getSkinWaitMs();
        this.gameTimeoutMs = settings.getGameTimeoutMs() > 0
                ? settings.getGameTimeoutMs()
                : AuthlibTimeoutTransformUnit.AUTHLIB_TIMEOUT_MS;
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("sessionserver.mojang.com") || domain.equals("authserver.mojang.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session) {
        // The join request is posted to the session host, and has been since authlib 1.5.21
        // (MC 1.7.10). authserver.mojang.com is the host of the login API; its join path is
        // accepted too, should a fork post the join there.
        if (session.getMethod().equals("POST") && JOIN_PATH.matcher(path).find()
                && (domain.equals("sessionserver.mojang.com") || domain.equals("authserver.mojang.com"))) {
            return handleJoin(session);
        }
        if (domain.equals("sessionserver.mojang.com") && session.getMethod().equals("GET")
                && HASJOINED_PATH.matcher(path).find()) {
            return handleHasJoined(session);
        }
        return Optional.empty();
    }

    private Optional<Response> handleHasJoined(IHTTPSession session) {
        long requestStart = System.nanoTime();
        String queryString = session.getQueryParameterString();
        String username = firstParameter(session, "username");
        if (queryString == null || username == null || username.isEmpty()) {
            return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
        }

        SourceRouter.Result<String> joined = router.lookup(SourceRouter.nameKey(username), false,
                source -> hasJoined(source, queryString));

        if (!joined.value().isPresent()) {
            if (joined.isComplete()) {
                MultiYggdrasilInjector.log("INFO", "hasJoined: " + username + " has not joined on any source");
                return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
            }
            // At least one source could not be asked or did not answer:
            // report "unavailable" rather than "not joined"
            MultiYggdrasilInjector.log("WARNING", "hasJoined: " + username + " could not be verified, a source did not answer");
            return Optional.of(Response.newFixedLength(Status.SERVICE_UNAVAILABLE, null, null));
        }

        String json = joined.value().get();
        // also remember the player by UUID, so that a later profile query for them is a single request
        UUID profileId = profileId(json);
        if (profileId != null && joined.source().isPresent()) {
            router.remember(SourceRouter.uuidKey(profileId), joined.source().get());
        }

        json = restoreTextures(json,
                requestStart + TimeUnit.MILLISECONDS.toNanos(gameTimeoutMs - SAFETY_MARGIN_MS));
        MultiYggdrasilInjector.log("INFO", "hasJoined OK player=" + username
                + " hasTextures=" + json.contains("\"textures\""));
        return Optional.of(Response.newFixedLength(Status.OK, CONTENT_TYPE_JSON, injectProfileActions(json)));
    }

    private Optional<Response> handleJoin(IHTTPSession session) {
        // Read the join request body
        byte[] joinBody;
        try {
            InputStream in = session.getInputStream();
            if (in == null) {
                return Optional.of(Response.newFixedLength(Status.FORBIDDEN, null, null));
            }
            joinBody = readAll(in);
        } catch (IOException e) {
            return Optional.of(Response.newFixedLength(Status.FORBIDDEN, null, null));
        }

        SourceRouter.Result<Boolean> joined = router.firstMatch(source -> join(source, joinBody));
        if (joined.value().isPresent()) {
            return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
        }
        return Optional.of(Response.newFixedLength(
                joined.isComplete() ? Status.FORBIDDEN : Status.SERVICE_UNAVAILABLE, null, null));
    }

    /** Asks one source whether the player has joined; a match is the raw Yggdrasil response body. */
    private SourceRouter.Answer<String> hasJoined(BaseYggdrasilSource source, String queryString) throws IOException {
        UpstreamClient.Result response = http.get(source.getSessionRoot() + "/session/minecraft/hasJoined?" + queryString);
        if (response.status == 200 && !response.body.isEmpty()) {
            return SourceRouter.Answer.found(response.body);
        }
        if (response.status == 204 || response.status == 400 || response.status == 404) {
            // 400: the source rejects the request itself (e.g. a username it would never register),
            // so it cannot have a session for this player either
            return SourceRouter.Answer.notFound();
        }
        MultiYggdrasilInjector.log("WARNING", "hasJoined [" + source.getName() + "] returned HTTP " + response.status);
        return SourceRouter.Answer.invalid();
    }

    /** Forwards the join request to one source. */
    private SourceRouter.Answer<Boolean> join(BaseYggdrasilSource source, byte[] joinBody) throws IOException {
        UpstreamClient.Result response = http.post(source.getSessionRoot() + "/session/minecraft/join", joinBody, CONTENT_TYPE_JSON);
        if (response.status == 204) {
            MultiYggdrasilInjector.log("INFO", "join OK [" + source.getName() + "]");
            return SourceRouter.Answer.found(Boolean.TRUE);
        }
        if (response.status == 400 || response.status == 403) {
            // the player does not belong to this source; moving on to the next is the normal case
            return SourceRouter.Answer.notFound();
        }
        MultiYggdrasilInjector.log("WARNING", "join [" + source.getName() + "] returned HTTP " + response.status);
        return SourceRouter.Answer.invalid();
    }

    /**
     * Injects "profileActions":[] into the hasJoined response for MC 1.21+ compatibility.
     * MC 1.21's HasJoinedMinecraftServerResponse codec requires this field.
     *
     * In standalone mode, the top-level "name" field is stripped — MC 1.21+
     * clients don't expect it at the profile level. In Velocity mode, "name"
     * is preserved because Velocity needs it to map the GameProfile to the
     * player connection.
     */
    static String injectProfileActions(String json) {
        // In standalone (non-Velocity) mode, strip "name" for MC 1.21+ clients
        if (!MultiYggdrasilInjector.isVelocityMode()) {
            json = json.replaceFirst("(\"id\":\"[^\"]+\"),\"name\":\"[^\"]*\",", "$1,");
        }
        // Inject profileActions before the closing brace
        if (json.endsWith("}")) {
            json = json.substring(0, json.length() - 1) + ",\"profileActions\":[]}";
        }
        return json;
    }

    /**
     * Swaps a non-Mojang skin for the Mojang-signed copy that MineSkin generates for it.
     * A copy that exists is used right away. One that is being generated is waited for, so
     * that the skin is there on the first login: for at most {@code skinWaitMs}, and never
     * past {@code deadline}, where the game side gives up on the request. A player would
     * rather join without the skin than not join at all.
     */
    private String restoreTextures(String json, long deadline) {
        if (!skinRestore) {
            return json;
        }
        try {
            JSONObject root = (JSONObject) new JSONParser().parse(json);
            JSONArray properties = (JSONArray) root.get("properties");
            if (properties == null) {
                return json;
            }
            for (Object obj : properties) {
                JSONObject property = (JSONObject) obj;
                if (!"textures".equals(property.get("name"))) {
                    continue;
                }
                String skinUrl = extractSkinUrl((String) property.get("value"));
                if (skinUrl == null || MineSkinRestorer.isMojangDomain(skinUrl)) {
                    return json;
                }

                Optional<MineSkinRestorer.Result> restored = MineSkinRestorer.peek(skinUrl);
                String outcome = null;
                if (!restored.isPresent() && MineSkinRestorer.restoreAsync(skinUrl)) {
                    long waitMs = Math.min(skinWaitMs, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    long start = System.nanoTime();
                    restored = MineSkinRestorer.await(skinUrl, waitMs);
                    long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    outcome = restored.isPresent()
                            ? "Waited " + waitedMs + "ms for the MineSkin copy of " + skinUrl
                            : "No MineSkin copy of " + skinUrl + " after waiting " + waitedMs
                                    + "ms, joining without the skin";
                } else if (!restored.isPresent()) {
                    // nothing is being generated; the copy may have arrived since the first look
                    restored = MineSkinRestorer.peek(skinUrl);
                }
                MultiYggdrasilInjector.log("INFO", outcome != null ? outcome : restored.isPresent()
                        ? "Using the MineSkin copy of " + skinUrl
                        : "No MineSkin copy of " + skinUrl + " yet, joining without the skin");

                if (!restored.isPresent()) {
                    // Vanilla clients only load skins hosted by Mojang. Without a copy the player
                    // joins with the default skin, rather than with one every client rejects.
                    properties.remove(property);
                    return root.toJSONString();
                }
                property.put("value", restored.get().value);
                property.put("signature", restored.get().signature);
                return root.toJSONString();
            }
            return json;
        } catch (Exception e) {
            MultiYggdrasilInjector.log("WARNING", "Failed to process textures: " + e.getMessage());
            return json;
        }
    }

    /** The "id" of a hasJoined response, or null if it can't be read. */
    static UUID profileId(String json) {
        try {
            Object id = ((JSONObject) new JSONParser().parse(json)).get("id");
            if (id == null) {
                return null;
            }
            String raw = id.toString().trim();
            return raw.length() == 36 ? UUID.fromString(raw) : UUIDUtils.fromUnsignedUUID(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Extracts the SKIN URL from a Base64-encoded textures property value.
     * Returns null if there is no skin.
     */
    static String extractSkinUrl(String texturesValue) {
        try {
            String decoded = new String(Base64.getDecoder().decode(texturesValue), UTF_8);
            JSONObject payload = (JSONObject) new JSONParser().parse(decoded);
            JSONObject textures = (JSONObject) payload.get("textures");
            if (textures == null) {
                return null;
            }
            JSONObject skin = (JSONObject) textures.get("SKIN");
            return skin == null ? null : (String) skin.get("url");
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstParameter(IHTTPSession session, String name) {
        List<String> values = session.getParameters().get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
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
