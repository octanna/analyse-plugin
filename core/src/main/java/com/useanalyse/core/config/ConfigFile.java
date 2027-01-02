package com.useanalyse.core.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Writes config.yml on the proxies, where the platform has no config API of
 * its own (Paper and Folia use Bukkit's). Every failure is thrown, so a
 * command never reports a value as saved when it was not.
 */
public final class ConfigFile {
    private ConfigFile() {}

    /** Copies the bundled default to {@code file} unless a file is already there. Closes {@code defaults}. */
    public static void writeDefault(Path file, InputStream defaults) throws IOException {
        try (InputStream in = defaults) {
            if (Files.exists(file)) return;
            if (in == null) throw new IOException("the default config.yml is missing from the jar");
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.copy(in, file);
        }
    }

    /**
     * Sets one top-level text value and leaves every other line, comments
     * included, as it was. Adds the key at the end when the file has none,
     * and creates the file when it does not exist.
     */
    public static synchronized void set(Path file, String key, String value) throws IOException {
        List<String> lines = Files.exists(file)
                ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8))
                : new ArrayList<>();
        if (!lines.isEmpty() && lines.get(0).startsWith("\uFEFF")) lines.set(0, lines.get(0).substring(1));
        Pattern keyLine = Pattern.compile("^([\"']?)" + Pattern.quote(key) + "\\1\\s*:(\\s.*)?$");
        String line = key + ": \"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        boolean found = false;
        for (int i = 0; i < lines.size(); i++) {
            // Every match, not just the first: the reader keeps the last one.
            if (keyLine.matcher(lines.get(i)).matches()) {
                lines.set(i, line);
                found = true;
            }
        }
        if (!found) lines.add(line);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.write(file, lines, StandardCharsets.UTF_8);
    }
}
