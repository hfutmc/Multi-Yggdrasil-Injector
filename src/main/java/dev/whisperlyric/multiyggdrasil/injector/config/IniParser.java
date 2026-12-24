package dev.whisperlyric.multiyggdrasil.injector.config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * INI 格式配置文件解析器
 */
public class IniParser {

    public static Map<String, Map<String, String>> parseRaw(Path path) throws IOException, IllegalArgumentException {
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return parseReader(reader);
        }
    }

    public static Map<String, Map<String, String>> parseRaw(String content) throws IOException, IllegalArgumentException {
        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            return parseReader(reader);
        }
    }

    private static Map<String, Map<String, String>> parseReader(BufferedReader reader) throws IOException {
        // Insertion order, so sections keep the order they appear in the file
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        String currentSection = null;
        String line;
        int lineNumber = 0;

        while ((line = reader.readLine()) != null) {
            lineNumber++;
            line = line.trim();

            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                continue;
            }

            if (line.startsWith("[") && line.contains("]")) {
                currentSection = line.substring(line.indexOf('[') + 1, line.lastIndexOf(']')).trim();
                if (currentSection.isEmpty()) {
                    throw new IllegalArgumentException("Empty section name at line " + lineNumber);
                }
                result.putIfAbsent(currentSection, new HashMap<>());
                continue;
            }

            if (currentSection == null) {
                throw new IllegalArgumentException("Content before first section at line " + lineNumber);
            }

            int equalIndex = line.indexOf('=');
            if (equalIndex <= 0) {
                throw new IllegalArgumentException("Invalid format at line " + lineNumber + ": " + line);
            }

            String key = line.substring(0, equalIndex).trim();
            String value = line.substring(equalIndex + 1).trim();

            // strip inline comments (un-escaped # or ;)
            int commentIdx = findCommentIndex(value);
            if (commentIdx >= 0) {
                value = value.substring(0, commentIdx).trim();
            }

            if (key.isEmpty()) {
                throw new IllegalArgumentException("Empty key at line " + lineNumber);
            }

            result.get(currentSection).put(key, value);
        }

        return result;
    }

    private static int findCommentIndex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c == '#' || c == ';') && (i == 0 || s.charAt(i - 1) != '\\')) {
                return i;
            }
        }
        return -1;
    }
}
