package com.useanalyse.core.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** The plugin's own server id (server-id.txt). Not trusted for attribution; the API key is. */
public final class ServerIds {
    private ServerIds() {}

    /** Reads {@code dataDir/server-id.txt}, creating it with a random UUID on first run. */
    public static String resolve(Path dataDir, String fallback) {
        Path f = dataDir.resolve("server-id.txt");
        try {
            if (Files.exists(f)) {
                String v = Files.readString(f, StandardCharsets.UTF_8).trim();
                if (!v.isBlank()) return v;
            }
            String id = UUID.randomUUID().toString();
            Files.createDirectories(dataDir);
            Files.writeString(f, id, StandardCharsets.UTF_8);
            return id;
        } catch (IOException e) {
            return fallback;
        }
    }
}
