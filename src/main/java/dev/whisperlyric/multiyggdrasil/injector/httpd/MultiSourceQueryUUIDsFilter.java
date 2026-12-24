package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static java.nio.charset.StandardCharsets.UTF_8;
import static moe.yushi.authlibinjector.util.IOUtils.CONTENT_TYPE_JSON;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import moe.yushi.authlibinjector.yggdrasil.YggdrasilResponseBuilder;

/**
 * Multi-source name → UUID query filter, routed through {@link SourceRouter}.
 * <p>
 * Covers the name lookup endpoints authlib has used over time:
 * <ul>
 * <li>api.mojang.com: POST /profiles/minecraft and GET /users/profiles/minecraft/{name},
 * both answering with undashed UUIDs;</li>
 * <li>api.minecraftservices.com (authlib 5–12): POST /minecraft/profile/lookup/bulk/byname
 * and GET /minecraft/profile/lookup/name/{name}, both answering with dashed UUIDs.</li>
 * </ul>
 * Each source is asked through its own {@code /profiles/minecraft}, the endpoint every
 * Yggdrasil implementation provides.
 */
public class MultiSourceQueryUUIDsFilter implements URLFilter {

    /** Path of the name lookup on every Yggdrasil implementation; on api.mojang.com it is also the bulk endpoint. */
    private static final String PROFILE_LOOKUP_PATH = "/profiles/minecraft";
    private static final String SERVICES_BULK_PATH = "/minecraft/profile/lookup/bulk/byname";
    private static final Pattern LEGACY_SINGLE_PATH = Pattern.compile("^/users/profiles/minecraft/([^/]+)$");
    private static final Pattern SERVICES_SINGLE_PATH = Pattern.compile("^/minecraft/profile/lookup/name/([^/]+)$");

    private final SourceRouter router;
    private final UpstreamClient http;

    public MultiSourceQueryUUIDsFilter(SourceRouter router) {
        this.router = router;
        this.http = router.getHttp();
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("api.mojang.com") || domain.equals("api.minecraftservices.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session)
            throws IOException {
        String method = session.getMethod();
        boolean legacy = domain.equals("api.mojang.com");
        boolean services = domain.equals("api.minecraftservices.com");

        if (method.equals("POST")) {
            if ((legacy && path.equals(PROFILE_LOOKUP_PATH)) || (services && path.equals(SERVICES_BULK_PATH))) {
                return handleBulk(session, legacy);
            }
            return Optional.empty();
        }
        if (method.equals("GET")) {
            Pattern single = legacy ? LEGACY_SINGLE_PATH : services ? SERVICES_SINGLE_PATH : null;
            Matcher matcher = single == null ? null : single.matcher(path);
            if (matcher != null && matcher.find()) {
                return handleSingle(URLDecoder.decode(matcher.group(1), "UTF-8"), legacy);
            }
        }
        return Optional.empty();
    }

    private Optional<Response> handleBulk(IHTTPSession session, boolean legacy) throws IOException {
        Set<String> names = readNames(session.getInputStream());

        // keyed by the name as the source spells it, so the casing a real profile has is kept
        Map<String, UUID> found = new LinkedHashMap<>();
        boolean uncertain = false;
        for (String name : names) {
            LookedUp lookedUp = lookup(name);
            if (lookedUp.uuid != null) {
                found.put(lookedUp.name, lookedUp.uuid);
            } else {
                uncertain |= !lookedUp.complete;
            }
        }
        if (uncertain) {
            // A source could not be asked: report a failure rather than "unknown player",
            // authlib retries name lookups that fail
            return Optional.of(Response.newFixedLength(Status.SERVICE_UNAVAILABLE, null, null));
        }

        String response = legacy ? YggdrasilResponseBuilder.queryUUIDs(found) : servicesResponse(found);
        MultiYggdrasilInjector.log("DEBUG", "UUID query " + names + " -> " + found.keySet());
        return Optional.of(Response.newFixedLength(Status.OK, CONTENT_TYPE_JSON, response));
    }

    /** Same as {@link YggdrasilResponseBuilder#queryUUIDs(Map)}, but with dashed UUIDs. */
    private static String servicesResponse(Map<String, UUID> found) {
        JSONArray response = new JSONArray();
        found.forEach((name, uuid) -> {
            JSONObject entry = new JSONObject();
            entry.put("id", uuid.toString());
            entry.put("name", name);
            response.add(entry);
        });
        return response.toJSONString();
    }

    private Optional<Response> handleSingle(String name, boolean legacy) {
        LookedUp lookedUp = lookup(name);
        if (lookedUp.uuid == null) {
            return Optional.of(Response.newFixedLength(
                    lookedUp.complete ? Status.NO_CONTENT : Status.SERVICE_UNAVAILABLE, null, null));
        }
        JSONObject profile = new JSONObject();
        profile.put("id", legacy ? lookedUp.uuid.toString().replace("-", "") : lookedUp.uuid.toString());
        profile.put("name", lookedUp.name);
        return Optional.of(Response.newFixedLength(Status.OK, CONTENT_TYPE_JSON, profile.toJSONString()));
    }

    // ── Lookup ──

    private LookedUp lookup(String name) {
        SourceRouter.Result<NameAndId> result = router.lookupName(name, source -> queryUUID(source, name));
        LookedUp lookedUp = new LookedUp();
        lookedUp.complete = result.isComplete();
        Optional<NameAndId> match = result.value();
        if (match.isPresent()) {
            lookedUp.uuid = match.get().id;
            lookedUp.name = match.get().name;
            // also remember the player by UUID, so that a later profile query for them is a single request
            result.source().ifPresent(source -> router.remember(SourceRouter.uuidKey(match.get().id), source));
        }
        return lookedUp;
    }

    /**
     * Asks one source for a name. The player may be registered under the same name on several
     * sources, so the first source in priority order wins; and because a player can move from
     * one source to another, "not found" from the remembered source is never final.
     */
    private SourceRouter.Answer<NameAndId> queryUUID(BaseYggdrasilSource source, String name) throws IOException {
        String request = JSONArray.toJSONString(Collections.singletonList(name));
        UpstreamClient.Result response = http.post(
                source.getProfilesRoot() + PROFILE_LOOKUP_PATH, request.getBytes(UTF_8), CONTENT_TYPE_JSON);
        if (response.status == 204 || response.status == 400) {
            // 400: the name is not valid for this source at all, so it cannot be registered there
            return SourceRouter.Answer.notFound();
        }
        if (response.status != 200) {
            // not 404 as "unknown player": a lookup that gets a 404 is pointed at the wrong
            // endpoint, and "nobody has this player" would be cached by the game as a fact
            MultiYggdrasilInjector.log("WARNING", "UUID query [" + name + "] on [" + source.getName()
                    + "] at " + source.getProfilesRoot() + PROFILE_LOOKUP_PATH + " returned HTTP " + response.status);
            return SourceRouter.Answer.invalid();
        }
        try {
            Object parsed = new JSONParser().parse(response.body);
            if (parsed instanceof JSONArray) {
                for (Object obj : (JSONArray) parsed) {
                    JSONObject profile = (JSONObject) obj;
                    if (name.equalsIgnoreCase((String) profile.get("name"))) {
                        return SourceRouter.Answer.found(new NameAndId(
                                (String) profile.get("name"), parseUuid((String) profile.get("id"))));
                    }
                }
            }
            return SourceRouter.Answer.notFound();
        } catch (ParseException | RuntimeException e) {
            MultiYggdrasilInjector.log("WARNING", "UUID query [" + name + "] on [" + source.getName()
                    + "] returned malformed data: " + e.getMessage());
            return SourceRouter.Answer.invalid();
        }
    }

    private static Set<String> readNames(InputStream in) throws IOException {
        Set<String> names = new LinkedHashSet<>();
        if (in == null) {
            return names;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        try {
            Object parsed = new JSONParser().parse(new String(out.toByteArray(), UTF_8));
            if (parsed instanceof JSONArray) {
                for (Object element : (JSONArray) parsed) {
                    names.add(String.valueOf(element));
                }
            }
        } catch (ParseException e) {
            MultiYggdrasilInjector.log("WARNING", "Malformed name lookup request: " + e.getMessage());
        }
        return names;
    }

    private static UUID parseUuid(String id) {
        String raw = id.trim();
        return raw.length() == 36 ? UUID.fromString(raw) : moe.yushi.authlibinjector.util.UUIDUtils.fromUnsignedUUID(raw);
    }

    // ── Data classes ──

    private static final class LookedUp {
        UUID uuid;
        String name;
        boolean complete;
    }

    private static final class NameAndId {
        final String name;
        final UUID id;

        NameAndId(String name, UUID id) {
            this.name = name;
            this.id = id;
        }
    }
}
