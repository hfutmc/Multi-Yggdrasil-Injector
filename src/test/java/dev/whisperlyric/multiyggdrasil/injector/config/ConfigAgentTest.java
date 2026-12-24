package dev.whisperlyric.multiyggdrasil.injector.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigAgentTest {

    @TempDir
    Path dir;

    private Path write(String name, String content) throws IOException {
        Path file = dir.resolve(name);
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String names(List<BaseYggdrasilSource> sources) {
        StringBuilder names = new StringBuilder();
        for (BaseYggdrasilSource source : sources) {
            names.append(names.length() == 0 ? "" : ",").append(source.getName());
        }
        return names.toString();
    }

    @Test
    void sourcesAreOrderedByOrdinalAndTheSettingsSectionIsNotASource() throws IOException {
        Path file = write("a.ini", String.join("\n",
                "# comment",
                "[settings]",
                "gameTimeoutMs = 15000",
                "skinRestore = false",
                "",
                "[Mojang]",
                "type = OFFICIAL",
                "ordinal = 1",
                "",
                "[LittleSkin]",
                "type = BLESSING_SKIN",
                "apiRoot = https://littleskin.cn/api/yggdrasil/",
                "ordinal = 0"));

        YggdrasilConfig config = ConfigAgent.parse(file);

        assertEquals("LittleSkin,Mojang", names(config.getSources()));
        assertEquals("https://littleskin.cn/api/yggdrasil/sessionserver",
                config.getSources().get(0).getSessionRoot());
        assertEquals(15000, config.getSettings().getGameTimeoutMs());
        assertEquals(Settings.DEFAULT_CONNECT_TIMEOUT_MS, config.getSettings().getConnectTimeoutMs());
        assertFalse(config.getSettings().isSkinRestore());
    }

    @Test
    void sourcesWithTheSameOrdinalKeepTheirOrderInTheFile() throws IOException {
        // "Bravo" hashes before "Zulu": a map without an insertion order lists it first
        Path file = write("b.ini", String.join("\n",
                "[Zulu]",
                "type = OFFICIAL",
                "ordinal = 0",
                "[Bravo]",
                "type = OFFICIAL",
                "ordinal = 0"));

        assertEquals("Zulu,Bravo", names(ConfigAgent.parse(file).getSources()));
    }

    @Test
    void aConfigWithoutAUsableSourceIsAnError() throws IOException {
        Path empty = write("empty.ini", "# nothing here\n");
        Path onlyBad = write("bad.ini", String.join("\n",
                "[Broken]",
                "type = NO_SUCH_TYPE",
                "ordinal = 0"));

        assertThrows(IOException.class, () -> ConfigAgent.parse(empty));
        assertThrows(IOException.class, () -> ConfigAgent.parse(onlyBad));
    }

    @Test
    void aMalformedLineIsAnError() throws IOException {
        Path file = write("malformed.ini", "[Mojang]\ntype OFFICIAL\n");

        assertThrows(IllegalArgumentException.class, () -> ConfigAgent.parse(file));
    }

    @Test
    void aMissingConfigIsGeneratedFromTheDefaultOne() throws IOException {
        Path file = dir.resolve("config").resolve("multi-yggdrasil.ini");

        YggdrasilConfig config = ConfigAgent.parse(file);

        assertEquals("MojangOfficial,LittleSkin", names(config.getSources()));
        assertTrue(Files.exists(file), "the default config should have been written for the user to edit");
        assertEquals(Settings.getDefault().getGameTimeoutMs(), config.getSettings().getGameTimeoutMs());
    }
}
