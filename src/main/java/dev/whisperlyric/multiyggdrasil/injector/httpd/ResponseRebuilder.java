package dev.whisperlyric.multiyggdrasil.injector.httpd;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Rebuilds Yggdrasil API responses from structured data,
 * matching authlib-injector's YggdrasilResponseBuilder approach.
 *
 * Instead of forwarding raw JSON and string-patching it
 * (which breaks across MC versions due to field differences),
 * we:
 *   1. Parse the upstream JSON into typed data
 *   2. Rebuild the response with only the fields expected by
 *      the current MC version's codec
 *
 * This eliminates version-specific string hacks like
 * removing "name" from hasJoined or injecting "profileActions".
 */
public final class ResponseRebuilder {

    private ResponseRebuilder() {}

    // ---- structured data model ----

    /** A single Yggdrasil property (e.g. textures). */
    public static class PropertyData {
        public final String name;
        public final String value;
        public final String signature; // null if absent

        public PropertyData(String name, String value, String signature) {
            this.name = name;
            this.value = value;
            this.signature = signature;
        }
    }

    /** Parsed profile from a Yggdrasil API response. */
    public static class ProfileData {
        public final String id;
        public final String name;
        public final List<PropertyData> properties;

        public ProfileData(String id, String name, List<PropertyData> properties) {
            this.id = id;
            this.name = name;
            this.properties = properties;
        }

        public boolean isValid() {
            return id != null && !id.isEmpty();
        }
    }

    // ---- parsing ----

    /**
     * Parse a Yggdrasil profile/session response JSON into ProfileData.
     * Handles both:
     *   {"id":"...","name":"...","properties":[...]}   (profile/hasJoined)
     * and error responses gracefully.
     */
    public static ProfileData parseProfile(byte[] bodyBytes) {
        if (bodyBytes == null || bodyBytes.length <= 2) return null;
        String json = new String(bodyBytes, StandardCharsets.UTF_8).trim();

        // reject error responses
        if (json.contains("\"error\":") || json.contains("\"error\" :")) return null;

        // extract fields using simple JSON extraction
        String id = extractJsonString(json, "id");
        String name = extractJsonString(json, "name");
        List<PropertyData> properties = extractProperties(json);

        if (id == null || id.isEmpty()) return null;
        return new ProfileData(id, name, properties);
    }

    // ---- rebuilding ----

    /**
     * Build the hasJoined response expected by MC 1.21+:
     *   {"id":"...","properties":[...],"profileActions":[]}
     * No "name" field (HasJoinedMinecraftServerResponse codec doesn't have it).
     */
    public static byte[] buildHasJoinedResponse(ProfileData profile) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"id\":\"").append(escapeJson(profile.id)).append('"');
        appendProperties(sb, profile.properties);
        sb.append(",\"profileActions\":[]");
        sb.append('}');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Build the profile response expected by MC's fetchProfile:
     *   {"id":"...","name":"...","properties":[...]}
     */
    public static byte[] buildProfileResponse(ProfileData profile) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"id\":\"").append(escapeJson(profile.id)).append('"');
        sb.append(",\"name\":\"").append(escapeJson(profile.name)).append('"');
        appendProperties(sb, profile.properties);
        sb.append('}');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---- internal helpers ----

    private static void appendProperties(StringBuilder sb, List<PropertyData> properties) {
        sb.append(",\"properties\":[");
        boolean first = true;
        for (PropertyData p : properties) {
            if (first) first = false; else sb.append(',');
            sb.append("{\"name\":\"").append(escapeJson(p.name)).append('"');
            sb.append(",\"value\":\"").append(escapeJson(p.value)).append('"');
            if (p.signature != null && !p.signature.isEmpty()) {
                sb.append(",\"signature\":\"").append(escapeJson(p.signature)).append('"');
            }
            sb.append('}');
        }
        sb.append(']');
    }

    /**
     * Extract properties array from a Yggdrasil response JSON.
     * Parses [{"name":"x","value":"y","signature":"z"},...]
     */
    private static List<PropertyData> extractProperties(String json) {
        List<PropertyData> list = new ArrayList<>();
        int propStart = json.indexOf("\"properties\"");
        if (propStart < 0) return list;

        int arrStart = json.indexOf('[', propStart);
        if (arrStart < 0) return list;

        int depth = 0;
        int blockStart = -1;
        for (int i = arrStart; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') {
                depth++;
                if (depth == 1) blockStart = i;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && blockStart >= 0) {
                    String block = json.substring(blockStart, i + 1);
                    String name = extractJsonString(block, "name");
                    String value = extractJsonString(block, "value");
                    String sig = extractJsonString(block, "signature");
                    if (name != null && value != null) {
                        list.add(new PropertyData(name, value, sig));
                    }
                    blockStart = -1;
                }
            } else if (c == ']' && depth == 0) {
                break;
            }
        }
        return list;
    }

    /**
     * Extract the value of a JSON string field.
     * Handles "key":"value" and "key" : "value" formats.
     * Returns null if field not found.
     */
    private static String extractJsonString(String json, String key) {
        // find "key":
        String pattern = "\"" + key + "\"";
        int keyIdx = json.indexOf(pattern);
        if (keyIdx < 0) return null;

        // skip optional whitespace + colon + whitespace
        int colon = json.indexOf(':', keyIdx + pattern.length());
        if (colon < 0) return null;

        // find opening quote of value
        int valStart = json.indexOf('"', colon + 1);
        if (valStart < 0) return null;

        // find closing quote (handling escaped quotes)
        StringBuilder val = new StringBuilder();
        for (int i = valStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                val.append(json.charAt(i + 1));
                i++;
            } else if (c == '"') {
                break;
            } else {
                val.append(c);
            }
        }
        return val.toString();
    }

    /**
     * Escape special JSON characters in a string value.
     */
    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u").append(String.format("%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
