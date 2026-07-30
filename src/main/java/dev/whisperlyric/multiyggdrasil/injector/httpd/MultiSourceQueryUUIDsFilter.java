package dev.whisperlyric.multiyggdrasil.injector.httpd;

import static moe.yushi.authlibinjector.util.IOUtils.asBytes;
import static moe.yushi.authlibinjector.util.IOUtils.asString;
import static moe.yushi.authlibinjector.util.IOUtils.CONTENT_TYPE_JSON;
import static moe.yushi.authlibinjector.util.JsonUtils.asJsonArray;
import static moe.yushi.authlibinjector.util.JsonUtils.asJsonString;
import static moe.yushi.authlibinjector.util.JsonUtils.parseJson;
import static moe.yushi.authlibinjector.util.UUIDUtils.toUnsignedUUID;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;
import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import moe.yushi.authlibinjector.httpd.URLFilter;
import moe.yushi.authlibinjector.httpd.URLProcessor;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.IHTTPSession;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Response;
import moe.yushi.authlibinjector.internal.fi.iki.elonen.Status;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilAPIProvider;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilClient;
import moe.yushi.authlibinjector.yggdrasil.YggdrasilResponseBuilder;

/**
 * Multi-source UUID query filter that queries ALL configured Yggdrasil sources
 * and merges the results.
 */
public class MultiSourceQueryUUIDsFilter implements URLFilter {

    private final List<BaseYggdrasilSource> sources;

    public MultiSourceQueryUUIDsFilter(List<BaseYggdrasilSource> sources) {
        this.sources = sources;
    }

    @Override
    public boolean canHandle(String domain) {
        return domain.equals("api.mojang.com") || domain.equals("api.minecraftservices.com");
    }

    @Override
    public Optional<Response> handle(URLProcessor urlProcessor, String domain, String path, IHTTPSession session)
            throws IOException {
        if (path.equals("/profiles/minecraft") && session.getMethod().equals("POST") && domain.equals("api.mojang.com")) {
            Set<String> names = new LinkedHashSet<>();
            asJsonArray(parseJson(asString(asBytes(session.getInputStream()))))
                    .forEach(element -> names.add(asJsonString(element)));

            Map<String, UUID> merged = new LinkedHashMap<>();
            for (BaseYggdrasilSource source : sources) {
                try {
                    Map<String, UUID> result = clientFor(source).queryUUIDs(names);
                    result.forEach((name, uuid) -> {
                        if (!merged.containsKey(name)) {
                            merged.put(name, uuid);
                        }
                    });
                    MultiYggdrasilInjector.log("DEBUG",
                            "UUID query found " + result.size() + " names in [" + source.getName() + "]");
                } catch (Exception e) {
                    MultiYggdrasilInjector.log("WARNING",
                            "UUID query error [" + source.getName() + "]: " + e.getMessage());
                }
            }

            return Optional.of(Response.newFixedLength(Status.OK, CONTENT_TYPE_JSON,
                    YggdrasilResponseBuilder.queryUUIDs(merged)));
        }
        return Optional.empty();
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
