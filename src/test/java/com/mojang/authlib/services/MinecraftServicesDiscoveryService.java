package com.mojang.authlib.services;

/**
 * Stand-in for authlib's class of the same name (authlib 10 and later), where the
 * texture-domain check is an instance method. Loaded in isolation by the transform tests.
 */
public class MinecraftServicesDiscoveryService {
    public boolean isAllowedTextureDomain(final String url) {
        return url.startsWith("https://textures.minecraft.net/texture/");
    }

    public static boolean allowed(String url) {
        return new MinecraftServicesDiscoveryService().isAllowedTextureDomain(url);
    }
}
