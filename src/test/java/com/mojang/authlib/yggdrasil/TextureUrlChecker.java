package com.mojang.authlib.yggdrasil;

/**
 * Stand-in for authlib's class of the same name (before authlib 10), where the texture-domain
 * check is a static method. Loaded in isolation by the transform tests.
 */
public class TextureUrlChecker {
    public static boolean isAllowedTextureDomain(String url) {
        return url.startsWith("https://textures.minecraft.net/texture/");
    }
}
