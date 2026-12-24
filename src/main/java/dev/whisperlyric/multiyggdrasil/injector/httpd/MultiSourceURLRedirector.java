package dev.whisperlyric.multiyggdrasil.injector.httpd;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import dev.whisperlyric.multiyggdrasil.injector.config.BaseYggdrasilSource;
import moe.yushi.authlibinjector.httpd.URLRedirector;

/**
 * Multi-source URL redirector that maps Mojang domains to configured Yggdrasil endpoints.
 * Used as fallback when no URLFilter handles the request.
 */
public class MultiSourceURLRedirector implements URLRedirector {

    private final Map<String, String> domainMapping;

    public MultiSourceURLRedirector(BaseYggdrasilSource firstSource) {
        domainMapping = new HashMap<>();
        domainMapping.put("api.mojang.com", firstSource.getProfilesRoot());
        domainMapping.put("authserver.mojang.com", firstSource.getSessionRoot());
        domainMapping.put("sessionserver.mojang.com", firstSource.getSessionRoot());
        domainMapping.put("skins.minecraft.net", "skins");
        domainMapping.put("api.minecraftservices.com", firstSource.getServicesRoot());
    }

    /**
     * Whether requests to the domain would be redirected to the first source.
     */
    public boolean maps(String domain) {
        return redirect(domain, "/").isPresent();
    }

    @Override
    public Optional<String> redirect(String domain, String path) {
        String baseUrl = domainMapping.get(domain);
        if (baseUrl == null) {
            return Optional.empty();
        }

        if (domain.equals("skins.minecraft.net")) {
            // Skin URLs don't map to an Yggdrasil endpoint, keep original structure
            return Optional.empty();
        }

        return Optional.of(baseUrl + path);
    }
}
