package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static moe.yushi.authlibinjector.util.UUIDUtils.toUnsignedUUID;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import moe.yushi.authlibinjector.yggdrasil.GameProfile;
import moe.yushi.authlibinjector.yggdrasil.GameProfile.PropertyValue;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilAPIProvider;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilClient;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilResponseBuilder;

/**
 * Multi-source profile query filter that queries ALL configured Yggdrasil sources
 * and merges the properties, fixing the skin visibility bug.
 */
public class MultiSourceQueryProfileFilter implements URLFilter {

    private static final Pattern PATH_REGEX = Pattern.compile("^/session/minecraft/profile/(?<uuid>[0-9a-f]{32})$");

    private final List<BaseYggdrasilSource> sources;

    public MultiSourceQueryProfileFilter(List<BaseYggdrasilSource> sources) {
        this.sources = sources;
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("sessionserver.mojang.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session)
            throws IOException {
        Matcher matcher = PATH_REGEX.matcher(path);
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

        // Query ALL sources and merge properties
        GameProfile merged = null;
        for (BaseYggdrasilSource source : sources) {
            YggdrasilClient client = clientFor(source);
            try {
                Optional<GameProfile> result = client.queryProfile(uuid, withSignature);
                if (result.isPresent()) {
                    GameProfile profile = result.get();
                    MultiYggdrasilInjector.log("DEBUG",
                            "Profile query [" + uuid + "] found in [" + source.getName() + "]");
                    if (merged == null) {
                        merged = profile;
                    } else {
                        // Merge properties from this source into the merged profile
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
            return Optional.of(Response.newFixedLength(Status.OK, null,
                    YggdrasilResponseBuilder.queryProfile(merged, withSignature)));
        } else {
            return Optional.of(Response.newFixedLength(Status.NO_CONTENT, null, null));
        }
    }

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
}
