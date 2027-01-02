package com.useanalyse.core;

import com.useanalyse.core.config.AnalyseConfigLoader;
import com.useanalyse.core.config.MiniYaml;
import com.useanalyse.core.http.Endpoints;
import com.useanalyse.core.model.AnalyseConfig;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ConfigTest {
    @Test
    void readsTheShippedConfigShape() throws Exception {
        String yaml = """
                # Analyse for Paper
                api-key: "anl_abc#123"   # trailing comment
                endpoint: 'https://useanalyse.com/api/v1/ingest'
                batch-interval-seconds: 15
                max-batch-size: 250
                send-ip-for-country: false
                default-referrer: ""
                update-check:
                  enabled: no
                  period-hours: 6
                  notify-on-join: true
                ignored-list:
                  - a
                  - b
                """;
        Path f = Files.createTempFile("analyse", ".yml");
        Files.writeString(f, yaml, StandardCharsets.UTF_8);
        AnalyseConfig cfg = AnalyseConfigLoader.load(f, java.util.logging.Logger.getAnonymousLogger());
        assertEquals("anl_abc#123", cfg.getApiKey());
        assertEquals("https://useanalyse.com/api/v1/ingest", cfg.getEndpoint());
        assertEquals(15, cfg.getBatchIntervalSeconds());
        assertEquals(250, cfg.getMaxBatchSize());
        assertFalse(cfg.isSendIpForCountry());
        assertEquals("", cfg.getDefaultReferrer());
        assertFalse(cfg.isUpdateCheckEnabled());
        assertEquals(6, cfg.getUpdateCheckPeriodHours());
        assertTrue(cfg.isNotifyOnJoin());
        assertTrue(cfg.isConfigured());
        Files.delete(f);
    }

    @Test
    void unquotedAndEmptyValues() {
        var map = MiniYaml.parse("api-key: anl_x\nendpoint:\nnested:\n  a: 1\nlast:");
        assertEquals("anl_x", map.get("api-key"));
        assertEquals("", map.get("endpoint"));
        assertEquals("1", ((java.util.Map<?, ?>) map.get("nested")).get("a"));
        assertEquals("", map.get("last"));
    }

    @Test
    void parsesEveryBundledConfig() throws Exception {
        for (String platform : new String[]{"paper", "folia", "velocity", "bungeecord"}) {
            Path p = Path.of("..", platform, "src", "main", "resources", "config.yml");
            var map = MiniYaml.parse(Files.readString(p));
            AnalyseConfig cfg = new AnalyseConfig();
            AnalyseConfigLoader.apply(cfg, map);
            assertEquals("https://useanalyse.com/api/v1/ingest", cfg.getEndpoint(), platform);
            assertEquals("", cfg.getApiKey(), platform);
        }
    }

    @Test
    void clampsIntervals() {
        AnalyseConfig cfg = new AnalyseConfig();
        cfg.setBatchIntervalSeconds(0);
        cfg.setMaxBatchSize(50_000);
        assertEquals(5, cfg.getBatchIntervalSeconds());
        assertEquals(1000, cfg.getMaxBatchSize());
    }

    @Test
    void keyOnlyGoesOverHttps() {
        assertTrue(Endpoints.isSecure("https://useanalyse.com/api/v1/ingest"));
        assertTrue(Endpoints.isSecure("HTTPS://useanalyse.com"));
        assertTrue(Endpoints.isSecure("http://localhost:3000/api/v1/ingest"));
        assertTrue(Endpoints.isSecure("http://127.0.0.1:8080/api/v1/ingest"));
        assertFalse(Endpoints.isSecure("http://useanalyse.com/api/v1/ingest"));
        assertFalse(Endpoints.isSecure("http://localhost.evil.com/api"));
        assertFalse(Endpoints.isSecure("ftp://useanalyse.com"));
        assertFalse(Endpoints.isSecure("https://user:pw@useanalyse.com"));
        assertFalse(Endpoints.isSecure("https:///nohost"));
        assertFalse(Endpoints.isSecure(""));
        assertFalse(Endpoints.isSecure(null));
        AnalyseConfig cfg = new AnalyseConfig();
        cfg.setApiKey("k");
        cfg.setEndpoint("http://useanalyse.com/api/v1/ingest");
        assertFalse(cfg.isConfigured());
    }

    @Test
    void readApiBaseFromEndpoint() {
        assertEquals("https://useanalyse.com", Endpoints.base("https://useanalyse.com/api/v1/ingest"));
        assertEquals("https://x.test", Endpoints.base("https://x.test//"));
    }
}
