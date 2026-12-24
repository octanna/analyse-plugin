package net.analyse.core.config;

import net.analyse.core.model.AnalyseConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Reads config.yml with {@link MiniYaml} so core depends on no platform
 * config API and bundles no YAML library. Each platform adapter passes its
 * own file path.
 */
public final class AnalyseConfigLoader {
    private AnalyseConfigLoader() {}

    public static AnalyseConfig load(Path file, Logger log) throws IOException {
        AnalyseConfig cfg = new AnalyseConfig();
        if (!Files.exists(file)) return cfg;
        String text = Files.readString(file, StandardCharsets.UTF_8);
        try {
            apply(cfg, MiniYaml.parse(text));
        } catch (RuntimeException e) {
            log.warning("Analyse: couldn't read all of config.yml. Check the file for mistakes.");
        }
        return cfg;
    }

    /** Applies parsed keys over the defaults. */
    public static void apply(AnalyseConfig cfg, Map<String, Object> map) {
        if (map.containsKey("api-key")) cfg.setApiKey(text(map.get("api-key")).trim());
        if (map.containsKey("endpoint")) cfg.setEndpoint(text(map.get("endpoint")).trim());
        if (map.containsKey("batch-interval-seconds")) cfg.setBatchIntervalSeconds(toInt(map.get("batch-interval-seconds"), 10));
        if (map.containsKey("max-batch-size")) cfg.setMaxBatchSize(toInt(map.get("max-batch-size"), 100));
        if (map.containsKey("log-level")) cfg.setLogLevel(text(map.get("log-level")));
        if (map.containsKey("send-ip-for-country")) cfg.setSendIpForCountry(toBool(map.get("send-ip-for-country"), true));
        if (map.containsKey("send-hashed-ip")) cfg.setSendHashedIp(toBool(map.get("send-hashed-ip"), true));
        if (map.containsKey("default-referrer")) cfg.setDefaultReferrer(text(map.get("default-referrer")));
        // update checker (GitHub Releases)
        Object uc = map.get("update-check");
        if (uc instanceof Map<?, ?> m) {
            if (m.containsKey("enabled")) cfg.setUpdateCheckEnabled(toBool(m.get("enabled"), true));
            if (m.containsKey("period-hours")) cfg.setUpdateCheckPeriodHours(toInt(m.get("period-hours"), 24));
            if (m.containsKey("notify-on-join")) cfg.setNotifyOnJoin(toBool(m.get("notify-on-join"), true));
        } else {
            // flat keys fallback
            if (map.containsKey("update-check-enabled")) cfg.setUpdateCheckEnabled(toBool(map.get("update-check-enabled"), true));
            if (map.containsKey("update-check-period-hours")) cfg.setUpdateCheckPeriodHours(toInt(map.get("update-check-period-hours"), 24));
            if (map.containsKey("notify-on-join")) cfg.setNotifyOnJoin(toBool(map.get("notify-on-join"), true));
        }
    }

    private static String text(Object o) {
        return o instanceof String s ? s : "";
    }

    private static int toInt(Object o, int d) {
        try { return Integer.parseInt(text(o).trim()); } catch (NumberFormatException e) { return d; }
    }

    private static boolean toBool(Object o, boolean d) {
        return switch (text(o).trim().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "on" -> true;
            case "false", "no", "off" -> false;
            default -> d;
        };
    }
}
