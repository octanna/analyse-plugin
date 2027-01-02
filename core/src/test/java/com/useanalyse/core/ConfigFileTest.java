package com.useanalyse.core;

import com.useanalyse.core.config.AnalyseConfigLoader;
import com.useanalyse.core.config.ConfigFile;
import com.useanalyse.core.model.AnalyseConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConfigFileTest {
    @TempDir
    Path dir;

    private static InputStream text(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private static AnalyseConfig load(Path f) throws IOException {
        return AnalyseConfigLoader.load(f, Logger.getAnonymousLogger());
    }

    /** First start, /analyse link, restart: the key is still there and nothing else moved. */
    @Test
    void linkedKeySurvivesARestartOnBothProxies() throws Exception {
        for (String platform : new String[]{"velocity", "bungeecord"}) {
            Path bundled = Path.of("..", platform, "src", "main", "resources", "config.yml");
            Path f = dir.resolve(platform).resolve("config.yml");
            ConfigFile.writeDefault(f, Files.newInputStream(bundled));
            assertFalse(load(f).isConfigured(), platform);

            ConfigFile.set(f, "api-key", "av_live_abc");
            ConfigFile.writeDefault(f, Files.newInputStream(bundled)); // next start
            AnalyseConfig cfg = load(f);
            assertEquals("av_live_abc", cfg.getApiKey(), platform);
            assertTrue(cfg.isConfigured(), platform);

            List<String> before = Files.readAllLines(bundled);
            List<String> after = Files.readAllLines(f);
            assertEquals(before.size(), after.size(), platform);
            for (int i = 0; i < before.size(); i++) {
                if (!before.get(i).startsWith("api-key:")) assertEquals(before.get(i), after.get(i), platform);
            }
        }
    }

    @Test
    void defaultNeverOverwritesAnExistingFile() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, "api-key: \"mine\"\n");
        ConfigFile.writeDefault(f, text("api-key: \"\"\n"));
        assertEquals("mine", load(f).getApiKey());
    }

    @Test
    void addsAMissingKeyAndCreatesAMissingFile() throws Exception {
        Path f = dir.resolve("new").resolve("config.yml");
        ConfigFile.set(f, "api-key", "k1");
        assertEquals("k1", load(f).getApiKey());

        Files.writeString(f, "# api-key: \"old\"\nupdate-check:\n  enabled: false"); // no newline at the end
        ConfigFile.set(f, "api-key", "k2");
        AnalyseConfig cfg = load(f);
        assertEquals("k2", cfg.getApiKey());
        assertFalse(cfg.isUpdateCheckEnabled());
        assertTrue(Files.readString(f).startsWith("# api-key: \"old\""));
    }

    @Test
    void handlesHandWrittenKeysAndLeavesNestedOnesAlone() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, "api-key : a\n\"api-key\": b\nother:\n  api-key: nested\napi-key-note: keep\n");
        ConfigFile.set(f, "api-key", "new");
        assertEquals("new", load(f).getApiKey());
        assertTrue(Files.readString(f).contains("  api-key: nested\napi-key-note: keep"));
    }

    @Test
    void valuesRoundTripWhateverTheyContain() throws Exception {
        Path f = dir.resolve("config.yml");
        for (String v : new String[]{"a\"b", "a\\b", "a#b", "a: b", "$1\\1", ""}) {
            ConfigFile.set(f, "default-referrer", v);
            assertEquals(v, load(f).getDefaultReferrer());
        }
    }

    @Test
    void aByteOrderMarkDoesNotHideTheFirstSetting() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, "\uFEFFapi-key: k1\nendpoint: https://x.test\n");
        assertEquals("k1", load(f).getApiKey());

        ConfigFile.set(f, "api-key", "k2");
        assertEquals("api-key: \"k2\"\nendpoint: https://x.test\n", Files.readString(f).replace("\r\n", "\n"));
    }

    /** A failed save has to reach the command, or it would claim the key was saved. */
    @Test
    void failuresAreThrown() throws Exception {
        Path f = Files.createDirectory(dir.resolve("config.yml")); // a folder in the way
        assertThrows(IOException.class, () -> ConfigFile.set(f, "api-key", "k"));
        assertThrows(IOException.class, () -> ConfigFile.writeDefault(dir.resolve("x.yml"), null));
    }
}
