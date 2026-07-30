package dev.whisperlyric.multiyggdrasil.injector.config;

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

    public YggdrasilConfig(List<BaseYggdrasilSource> sources) {
        this.sources = new ArrayList<>(sources);
        Collections.sort(this.sources);
    }

    public List<BaseYggdrasilSource> getSources() {
        return sources;
    }

    /**
     * Collect skin texture domains from all sources.
     */
    public java.util.Set<String> getAllSkinDomains() {
        java.util.Set<String> domains = new java.util.LinkedHashSet<>();
        domains.add("textures.minecraft.net");
        domains.add(".minecraft.net");
        for (BaseYggdrasilSource source : sources) {
            if (source instanceof BlessingSkinYggdrasilSource) {
                String apiRoot = ((BlessingSkinYggdrasilSource) source).getApiRoot();
                // Extract host from apiRoot for skin domain whitelist
                try {
                    java.net.URL url = new java.net.URL(apiRoot);
                    domains.add(url.getHost());
                } catch (Exception ignored) {
                }
            }
        }
        return domains;
    }

    public static YggdrasilConfig load() {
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