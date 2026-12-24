package dev.whisperlyric.multiyggdrasil.injector.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

}
