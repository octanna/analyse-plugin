package net.analyse.core.config;

import net.analyse.core.model.AnalyseConfig;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Minimal SnakeYAML loader so core doesn't depend on Bukkit/Velocity config APIs.
 * Each platform adapter delegates here with its own file path.
 */
public final class AnalyseConfigLoader {
    private AnalyseConfigLoader() {}

    @SuppressWarnings("unchecked")
    public static AnalyseConfig load(Path file, Logger log) throws IOException {
        AnalyseConfig cfg = new AnalyseConfig();
        if (!Files.exists(file)) return cfg;

        try (InputStream in = Files.newInputStream(file)) {
            Map<String, Object> map = new Yaml().load(in);
            if (map == null) return cfg;

            if (map.containsKey("api-key")) cfg.setApiKey(String.valueOf(map.get("api-key")));
            if (map.containsKey("endpoint")) cfg.setEndpoint(String.valueOf(map.get("endpoint")));
            if (map.containsKey("batch-interval-seconds")) cfg.setBatchIntervalSeconds(toInt(map.get("batch-interval-seconds"), 30));
            if (map.containsKey("max-batch-size")) cfg.setMaxBatchSize(toInt(map.get("max-batch-size"), 100));
            if (map.containsKey("log-level")) cfg.setLogLevel(String.valueOf(map.get("log-level")));
            if (map.containsKey("send-ip-for-country")) cfg.setSendIpForCountry(toBool(map.get("send-ip-for-country"), true));
            if (map.containsKey("send-hashed-ip")) cfg.setSendHashedIp(toBool(map.get("send-hashed-ip"), true));
            if (map.containsKey("default-referrer")) cfg.setDefaultReferrer(String.valueOf(map.get("default-referrer")));
            // update checker (GitHub Releases)
            Object uc = map.get("update-check");
            if (uc instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) uc;
                if (m.containsKey("enabled")) cfg.setUpdateCheckEnabled(toBool(m.get("enabled"), true));
                if (m.containsKey("period-hours")) cfg.setUpdateCheckPeriodHours(toInt(m.get("period-hours"), 24));
                if (m.containsKey("notify-on-join")) cfg.setNotifyOnJoin(toBool(m.get("notify-on-join"), true));
            } else {
                // flat keys fallback
                if (map.containsKey("update-check-enabled")) cfg.setUpdateCheckEnabled(toBool(map.get("update-check-enabled"), true));
                if (map.containsKey("update-check-period-hours")) cfg.setUpdateCheckPeriodHours(toInt(map.get("update-check-period-hours"), 24));
                if (map.containsKey("notify-on-join")) cfg.setNotifyOnJoin(toBool(map.get("notify-on-join"), true));
            }
        } catch (Exception e) {
            log.warning("Analyse config parse error in " + file + ": " + e.getMessage());
        }
        return cfg;
    }

    private static int toInt(Object o, int d) {
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return d; }
    }

    private static boolean toBool(Object o, boolean d) {
        try { return Boolean.parseBoolean(String.valueOf(o)); } catch (Exception e) { return d; }
    }
}
