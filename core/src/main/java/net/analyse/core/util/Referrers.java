package net.analyse.core.util;

import java.net.InetSocketAddress;
import java.util.Locale;

/** Turns the address a player typed to join (the virtual host) into a referrer. */
public final class Referrers {
    private Referrers() {}

    /**
     * The join hostname, normalised (lowercase, no port, no trailing dot, no
     * Forge/legacy-forwarding suffix). Falls back to the configured default
     * referrer when the host is missing or a bare IP.
     */
    public static String pick(InetSocketAddress virtualHost, String defaultReferrer) {
        String host = normalise(virtualHost == null ? null : virtualHost.getHostString());
        if (host != null) return host;
        return defaultReferrer == null || defaultReferrer.isBlank() ? null : defaultReferrer.trim();
    }

    static String normalise(String raw) {
        if (raw == null) return null;
        String h = raw;
        int nul = h.indexOf('\0'); // FML markers / BungeeCord IP forwarding data
        if (nul >= 0) h = h.substring(0, nul);
        h = h.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(':') == colon) h = h.substring(0, colon);
        if (h.isEmpty() || h.length() > 255) return null;
        // Bare IPs (v4 or v6) and localhost say nothing about where a player came from.
        if (h.matches("[0-9.]+") || h.contains(":") || h.equals("localhost")) return null;
        return h;
    }
}
