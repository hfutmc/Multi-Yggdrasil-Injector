package dev.whisperlyric.multiyggdrasil.injector.config;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Yggdrasil 配置类
 */
public class YggdrasilConfig {
    private static final Path CONFIG_PATH = Paths.get("config", "multi-yggdrasil.ini");

    private final List<BaseYggdrasilSource> sources;
    private final Settings settings;

    public YggdrasilConfig(List<BaseYggdrasilSource> sources) {
        this(sources, Settings.getDefault());
    }

    public YggdrasilConfig(List<BaseYggdrasilSource> sources, Settings settings) {
        this.sources = new ArrayList<>(sources);
        // Stable sort: sources sharing an ordinal keep the order they have in the config file
        Collections.sort(this.sources);
        this.settings = settings;
    }

    public List<BaseYggdrasilSource> getSources() {
        return sources;
    }

    /**
     * Returns the global options.
     * @return the global options
     */
    public Settings getSettings() {
        return settings;
    }

    /**
     * Returns the path of the config file.
     * @return the config file's path
     */
    public static Path getConfigPath() {
        return CONFIG_PATH;
    }

    /**
     * Collect skin texture domains from all sources.
     */
    public java.util.Set<String> getAllSkinDomains() {
        java.util.Set<String> domains = new java.util.LinkedHashSet<>();
        domains.add("textures.minecraft.net");
        domains.add(".minecraft.net");
        for (BaseYggdrasilSource source : sources) {
            String apiRoot = source.getApiRoot();
            if (apiRoot == null || apiRoot.isEmpty()) continue;
            try {
                java.net.URL url = new java.net.URI(apiRoot).toURL();
                String host = url.getHost();
                // Add both the exact host AND a wildcard for subdomains
                domains.add(host);
                domains.add("." + host);
            } catch (Exception ignored) {
            }
        }
        return domains;
    }

    /**
     * Loads the config file. A missing file is first created from the bundled default.
     *
     * @return the config
     * @throws IOException if the file cannot be read, or names no usable source
     * @throws IllegalArgumentException if the file is malformed
     */
    public static YggdrasilConfig load() throws IOException {
        return ConfigAgent.parse(CONFIG_PATH);
    }

    public static YggdrasilConfig getDefault() {
        List<BaseYggdrasilSource> defaultSources = new ArrayList<>();
        defaultSources.add(new OfficialYggdrasilSource(
            "MojangOfficial",
            "https://sessionserver.mojang.com",
            "https://api.minecraftservices.com",
            "https://api.mojang.com",
            0
        ));
        defaultSources.add(new BlessingSkinYggdrasilSource("LittleSkin", "https://littleskin.cn/api/yggdrasil/", 1));
        defaultSources.add(new BlessingSkinYggdrasilSource("ElyBy", "https://account.ely.by/api/authlib-injector/", 2));
        return new YggdrasilConfig(defaultSources);
    }
}