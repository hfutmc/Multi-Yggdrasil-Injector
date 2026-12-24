package dev.whisperlyric.multiyggdrasil.injector.config;

import java.util.Collections;
import java.util.Map;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;

/**
 * The global options, i.e. the {@code [settings]} section of the config file.
 * Every key is optional; an omitted one takes its default.
 */
public class Settings {
    /**
     * The reserved section name. No source may be called like this.
     */
    public static final String SECTION = "settings";

    /**
     * How long authlib waits for the local proxy, in ms. authlib's own value is 5000.
     * 0 leaves authlib's value alone (nothing is patched).
     */
    public static final int DEFAULT_GAME_TIMEOUT_MS = 10_000;

    /**
     * Connect/read timeouts of this injector's requests to the Yggdrasil sources, in ms.
     */
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 3_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 5_000;

    /**
     * How long a login waits at most for the skin copy that MineSkin is generating, in ms.
     * 0 never waits: the player joins without the skin and gets it on a later login.
     */
    public static final int DEFAULT_SKIN_WAIT_MS = 5_000;

    private static final int MAX_TIMEOUT_MS = 600_000;

    private final int gameTimeoutMs;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final boolean skinRestore;
    private final int skinWaitMs;

    private Settings(int gameTimeoutMs, int connectTimeoutMs, int readTimeoutMs, boolean skinRestore,
            int skinWaitMs) {
        this.gameTimeoutMs = gameTimeoutMs;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.skinRestore = skinRestore;
        this.skinWaitMs = skinWaitMs;
    }

    /**
     * Returns the default options.
     * @return the default options
     */
    public static Settings getDefault() {
        return parse(null);
    }

    /**
     * Parses the {@code [settings]} section.
     * @param section its key/value pairs; null if the config file has no such section
     * @return the options
     */
    public static Settings parse(Map<String, String> section) {
        Map<String, String> options = section == null ? Collections.<String, String>emptyMap() : section;
        return new Settings(
                intOption(options, "gameTimeoutMs", DEFAULT_GAME_TIMEOUT_MS, 0),
                intOption(options, "connectTimeoutMs", DEFAULT_CONNECT_TIMEOUT_MS, 100),
                intOption(options, "readTimeoutMs", DEFAULT_READ_TIMEOUT_MS, 100),
                boolOption(options, "skinRestore", true),
                intOption(options, "skinWaitMs", DEFAULT_SKIN_WAIT_MS, 0));
    }

    private static int intOption(Map<String, String> options, String key, int defaultValue, int min) {
        String raw = options.get(key);
        if (raw == null) {
            return defaultValue;
        }
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            value = -1;
        }
        if (value < min || value > MAX_TIMEOUT_MS) {
            MultiYggdrasilInjector.log("WARNING",
                    "Invalid value for " + key + " in [" + SECTION + "]: '" + raw
                            + "' (expected " + min + ".." + MAX_TIMEOUT_MS + "), using " + defaultValue);
            return defaultValue;
        }
        return value;
    }

    private static boolean boolOption(Map<String, String> options, String key, boolean defaultValue) {
        String raw = options.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(raw.trim())) {
            return true;
        }
        if ("false".equalsIgnoreCase(raw.trim())) {
            return false;
        }
        MultiYggdrasilInjector.log("WARNING",
                "Invalid value for " + key + " in [" + SECTION + "]: '" + raw + "' (expected true/false), using " + defaultValue);
        return defaultValue;
    }

    /**
     * Returns how long authlib is made to wait for the local proxy.
     * @return the timeout in ms; 0 when authlib's own value is kept
     */
    public int getGameTimeoutMs() {
        return gameTimeoutMs;
    }

    /**
     * Returns the connect timeout towards the Yggdrasil sources.
     * @return the timeout in ms
     */
    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    /**
     * Returns the read timeout towards the Yggdrasil sources.
     * @return the timeout in ms
     */
    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    /**
     * Returns whether MineSkin is used to replace skins not hosted by Mojang with
     * copies that vanilla clients accept.
     * @return whether skin restoring is on
     */
    public boolean isSkinRestore() {
        return skinRestore;
    }

    /**
     * Returns how long a login waits at most for a skin copy that is being generated.
     * @return the wait in ms; 0 when a login never waits
     */
    public int getSkinWaitMs() {
        return skinWaitMs;
    }
}
