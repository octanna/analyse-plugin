package com.useanalyse.core.util;

import java.net.InetSocketAddress;
import java.util.Locale;

/** Turns the address a player typed to join (the virtual host) into a referrer. */
public final class Referrers {
    private Referrers() {}

    /** The raw host string of a virtual host address, without resolving it. Null-safe. */
    public static String hostOf(InetSocketAddress virtualHost) {
        return virtualHost == null ? null : virtualHost.getHostString();
    }

    public static String reasonFor(String raw) {
        if (raw == null) return "missing";
        String h = raw;
        int nul = h.indexOf('\0');
        if (nul >= 0) h = h.substring(0, nul);
        h = h.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return "missing";
        if (h.equals("localhost")) return "localhost";
        if (h.indexOf(':') >= 0 || isDigitsAndDots(h, 0, h.length())) return "ip";
        return "missing";
    }

    public static String normalise(String raw) {
        if (raw == null) return null;
        String h = raw;
        int nul = h.indexOf('\0'); // FML markers / BungeeCord IP forwarding data
        if (nul >= 0) h = h.substring(0, nul);
        h = h.trim().toLowerCase(Locale.ROOT);
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(':') == colon) h = h.substring(0, colon);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty() || h.length() > 255) return null;
        // Bare IPs (v4 or v6) and localhost say nothing about where a player came from.
        if (h.indexOf(':') >= 0 || h.equals("localhost") || isDigitsAndDots(h, 0, h.length())) return null;
        return h;
    }

    private static boolean isDigitsAndDots(String s, int from, int to) {
        if (from >= to) return false;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) return false;
        }
        return true;
    }
}
