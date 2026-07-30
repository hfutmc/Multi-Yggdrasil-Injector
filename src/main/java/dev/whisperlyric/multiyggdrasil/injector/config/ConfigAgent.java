package dev.whisperlyric.multiyggdrasil.injector.config;

import dev.whisperlyric.multiyggdrasil.injector.MultiYggdrasilInjector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 配置文件解析代理
 */
public class ConfigAgent {

    /**
     * 解析配置文件
     * @param configPath 配置文件路径
     * @return 配置对象
     */
    public static YggdrasilConfig parse(Path configPath) {
        Map<String, Map<String, String>> configRaw;

        // 尝试读取配置文件
        try {
            if (!Files.exists(configPath)) {
                configRaw = loadFromClasspath();
                createConfigFromClasspath(configPath);
            } else {
                configRaw = IniParser.parseRaw(configPath);
            }

            // 如果配置为空，使用默认配置
            if (configRaw.isEmpty()) {
                MultiYggdrasilInjector.log("WARNING", "Config file is empty, using default config");
                return new YggdrasilConfig(new ArrayList<>());
            }

        } catch (IOException | IllegalArgumentException e) {
            MultiYggdrasilInjector.log("WARNING", "Cannot load config: " + e.getMessage());
            return new YggdrasilConfig(new ArrayList<>());
        }

        // 解析配置
        List<BaseYggdrasilSource> sources = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> entry : configRaw.entrySet()) {
            String name = entry.getKey();
            Map<String, String> config = entry.getValue();

            try {
                BaseYggdrasilSource source = parseSource(name, config);
                if (source != null) {
                    sources.add(source);
                }
            } catch (Exception e) {
                MultiYggdrasilInjector.log("WARNING", "Failed to parse source '" + name + "': " + e.getMessage());
            }
        }

        // 如果没有解析到任何源，使用默认配置
        if (sources.isEmpty()) {
            MultiYggdrasilInjector.log("WARNING", "No valid sources found");
            return new YggdrasilConfig(new ArrayList<>());
        }

        MultiYggdrasilInjector.log("INFO", "Successfully loaded " + sources.size() + " sources from config");
        return new YggdrasilConfig(sources);
    }

    /**
     * 从 classpath 资源加载配置
     * @return 解析后的配置，如果无法加载则返回 null
     */
    private static Map<String, Map<String, String>> loadFromClasspath() {
        try (java.io.InputStream in = ConfigAgent.class.getResourceAsStream("/multi-yggdrasil.ini")) {
            if (in == null) {
                return null;
            }
            // Read into string and parse with IniParser
            byte[] bytes = readAllBytes(in);
            String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            return IniParser.parseRaw(content);
        } catch (IOException e) {
            MultiYggdrasilInjector.log("WARNING", "Failed to load config from classpath: " + e.getMessage());
            return null;
        }
    }

    /**
     * 从 classpath 资源复制配置文件到文件系统
     */
    private static void createConfigFromClasspath(Path configPath) {
        try (java.io.InputStream in = ConfigAgent.class.getResourceAsStream("/multi-yggdrasil.ini")) {
            if (in == null) {
                return;
            }
            Path parentDir = configPath.getParent();
            if (parentDir != null && !Files.exists(parentDir)) {
                Files.createDirectories(parentDir);
            }
            byte[] bytes = readAllBytes(in);
            Files.write(configPath, bytes);
            MultiYggdrasilInjector.log("INFO", "Copied config from classpath to: " + configPath);
        } catch (IOException e) {
            MultiYggdrasilInjector.log("WARNING", "Failed to copy config from classpath: " + e.getMessage());
        }
    }

    private static byte[] readAllBytes(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[4096];
        int n;
        while ((n = in.read(tmp)) > 0) {
            buf.write(tmp, 0, n);
        }
        return buf.toByteArray();
    }

    /**
     * 解析单个源配置
     * @param name 源名称
     * @param config 配置键值对
     * @return Yggdrasil 源对象，如果解析失败则返回 null
     */
    private static BaseYggdrasilSource parseSource(String name, Map<String, String> config) {
        // 检查名称有效性
        if (name.contains(".")) {
            MultiYggdrasilInjector.log("WARNING", "Source name should not contain '.': " + name);
        }

        // 解析类型
        String typeRaw = config.get("type");
        if (typeRaw == null) {
            MultiYggdrasilInjector.log("WARNING", "Source '" + name + "' missing 'type' field");
            return null;
        }

        YggdrasilSourceType type;
        try {
            type = YggdrasilSourceType.valueOf(typeRaw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            MultiYggdrasilInjector.log("WARNING", "Invalid type '" + typeRaw + "' for source '" + name + "'");
            return null;
        }

        // 解析优先级
        String ordinalRaw = config.get("ordinal");
        if (ordinalRaw == null) {
            MultiYggdrasilInjector.log("WARNING", "Source '" + name + "' missing 'ordinal' field");
            return null;
        }

        int ordinal;
        try {
            ordinal = Integer.parseInt(ordinalRaw);
            if (ordinal < 0) {
                MultiYggdrasilInjector.log("WARNING", "Ordinal must be >= 0 for source '" + name + "'");
                return null;
            }
        } catch (NumberFormatException e) {
            MultiYggdrasilInjector.log("WARNING", "Invalid ordinal '" + ordinalRaw + "' for source '" + name + "'");
            return null;
        }

        // 根据类型创建源对象
        switch (type) {
            case OFFICIAL:
                return parseOfficialSource(name, config, ordinal);
            case BLESSING_SKIN:
                return parseBlessingSkinSource(name, config, ordinal);
            default:
                MultiYggdrasilInjector.log("WARNING", "Unsupported type '" + type + "' for source '" + name + "'");
                return null;
        }
    }

    /**
     * 解析官方源配置
     */
    private static OfficialYggdrasilSource parseOfficialSource(String name, Map<String, String> config, int ordinal) {
        String sessionHost = config.get("sessionHost");
        if (sessionHost == null) {
            sessionHost = "https://sessionserver.mojang.com";
        } else {
            sessionHost = removeTrailingSlash(sessionHost);
        }

        String servicesHost = config.get("servicesHost");
        if (servicesHost == null) {
            servicesHost = "https://api.minecraftservices.com";
        } else {
            servicesHost = removeTrailingSlash(servicesHost);
        }

        String profilesHost = config.get("profilesHost");
        if (profilesHost == null) {
            profilesHost = "https://api.mojang.com";
        } else {
            profilesHost = removeTrailingSlash(profilesHost);
        }

        return new OfficialYggdrasilSource(name, sessionHost, servicesHost, profilesHost, ordinal);
    }

    /**
     * 解析 BlessingSkin 源配置
     */
    private static BlessingSkinYggdrasilSource parseBlessingSkinSource(String name, Map<String, String> config, int ordinal) {
        String apiRoot = config.get("apiRoot");
        if (apiRoot == null) {
            MultiYggdrasilInjector.log("WARNING", "Source '" + name + "' missing 'apiRoot' field");
            return null;
        }

        // 确保 apiRoot 以 / 结尾
        if (!apiRoot.endsWith("/")) {
            apiRoot = apiRoot + "/";
        }

        return new BlessingSkinYggdrasilSource(name, apiRoot, ordinal);
    }

    /**
     * 移除字符串末尾的斜杠
     */
    private static String removeTrailingSlash(String str) {
        if (str.endsWith("/")) {
            return str.substring(0, str.length() - 1);
        }
        return str;
    }
}