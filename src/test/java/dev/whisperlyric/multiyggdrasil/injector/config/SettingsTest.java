package dev.whisperlyric.multiyggdrasil.injector.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

class SettingsTest {

    @Test
    void withoutASettingsSectionEverythingIsDefault() {
        Settings settings = Settings.parse(null);

        assertEquals(Settings.DEFAULT_GAME_TIMEOUT_MS, settings.getGameTimeoutMs());
        assertEquals(Settings.DEFAULT_CONNECT_TIMEOUT_MS, settings.getConnectTimeoutMs());
        assertEquals(Settings.DEFAULT_READ_TIMEOUT_MS, settings.getReadTimeoutMs());
        assertTrue(settings.isSkinRestore());
        assertEquals(Settings.DEFAULT_SKIN_WAIT_MS, settings.getSkinWaitMs());
    }

    @Test
    void valuesComeFromTheSettingsSection() {
        Settings settings = Settings.parse(Map.of(
                "gameTimeoutMs", "0",
                "connectTimeoutMs", "1500",
                "readTimeoutMs", "2500",
                "skinRestore", "false",
                "skinWaitMs", "0"));

        assertEquals(0, settings.getGameTimeoutMs());
        assertEquals(1500, settings.getConnectTimeoutMs());
        assertEquals(2500, settings.getReadTimeoutMs());
        assertFalse(settings.isSkinRestore());
        assertEquals(0, settings.getSkinWaitMs());
    }

    @Test
    void invalidValuesFallBackToTheirDefault() {
        Settings settings = Settings.parse(Map.of(
                "gameTimeoutMs", "soon",
                "readTimeoutMs", "-5",
                "skinRestore", "maybe",
                "skinWaitMs", "-1"));

        assertEquals(Settings.DEFAULT_GAME_TIMEOUT_MS, settings.getGameTimeoutMs());
        assertEquals(Settings.DEFAULT_CONNECT_TIMEOUT_MS, settings.getConnectTimeoutMs());
        assertEquals(Settings.DEFAULT_READ_TIMEOUT_MS, settings.getReadTimeoutMs());
        assertTrue(settings.isSkinRestore());
        assertEquals(Settings.DEFAULT_SKIN_WAIT_MS, settings.getSkinWaitMs());
    }
}
