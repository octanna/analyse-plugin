package net.analyse.core.ui;

import java.util.List;

/**
 * MiniMessage design system for in-game chat.
 * Minecraft's pixel font wraps at ~38 cols — keep each line short,
 * one accent (soft-sky #38BDF8) plus traffic-light semantics.
 * Helpers return MiniMessage strings; callers deserialize via
 * MiniMessage.miniMessage().deserialize(...).
 */
public final class Chat {
    private Chat() {}

    // MiniMessage palette
    public static final String BLUE = "<#38BDF8>";
    public static final String BLUE_LIGHT = "<#7DD3FC>";
    public static final String GREY = "<#94A3B8>";
    public static final String SLATE = "<#64748B>";
    public static final String WHITE = "<#FFFFFF>";
    public static final String GREEN = "<#34D399>";
    public static final String ORANGE = "<#FBBF24>";
    public static final String RED = "<#F87171>";

    public static final String DASH = "──────────────────────";
    public static final String THICK = SLATE + DASH;

    public static String header(String version) {
        return WHITE + "Analyse " + GREY + "v" + version + WHITE;
    }

    public static List<String> helpLines(String version) {
        // Simplest: one line per command, no header/footer, no dash/box
        return List.of(
            BLUE_LIGHT + "/analyse status" + WHITE + "  " + GREY + "queue version update",
            BLUE_LIGHT + "/analyse update" + WHITE + "  " + GREY + "check for new jar",
            BLUE_LIGHT + "/analyse link" + WHITE + "  " + GREY + "set API key",
            BLUE_LIGHT + "/analyse reload" + WHITE + "  " + GREY + "reload config",
            BLUE_LIGHT + "/analyse event" + WHITE + "  " + GREY + "send custom stat"
        );
    }

    public static String help(String pluginType) { return String.join("\n", helpLines("0.2.0")); }

    /** Escape MiniMessage tag-openers in externally-sourced values (config endpoint, GitHub release fields). */
    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("<", "\\<");
    }

    public static String statusLine(String serverId, boolean configured, String endpoint, int qsize, int qcap, long dropped) {
        // One line, no dots/separators, no bar, no dash – plugin feedback stays readable
        String state = configured ? GREEN + "online" : RED + "offline";
        return WHITE + esc(serverId.substring(0, Math.min(8, serverId.length()))) + GREY + " | " + state + GREY + " | " + WHITE + esc(endpoint.replace("https://", "")) + GREY + " | queue " + WHITE + qsize + "/" + qcap + GREY + " dropped " + dropped;
    }

    /** Shown by /analyse status when the server dropped custom events (Free plan). */
    public static String customEventsRequirePro(int dropped) {
        return ORANGE + "⚠ Custom events require Pro  " + GREY + dropped + " dropped — useanalyse.com/pricing";
    }

    public static String updateAvailable(String cur, String next, String url) {
        return GREEN + "✓ Update available  " + WHITE + esc(cur) + " → " + BLUE_LIGHT + esc(next) + GREY + "  " + BLUE + esc(url);
    }
    public static String upToDate(String cur) { return GREEN + "✓ Up to date  " + WHITE + cur; }
    public static String checking() { return BLUE + "Checking for updates"; }
    public static String linked() { return GREEN + "✓ Linked. Next batch in ~1s"; }
    public static String reloaded() { return GREEN + "✓ Config reloaded"; }
    public static String usage(String s) { return GREY + "Usage: " + WHITE + s; }
    public static String denied() { return RED + "✕ " + ORANGE + "You don't have permission (" + WHITE + "analyse.admin" + ORANGE + ")"; }
    public static String unknownSub(String hint) { return RED + "✕ Unknown subcommand. " + GREY + "Try " + BLUE_LIGHT + hint; }

    private static String bar(int pct, int len) {
        // Kept for internal detail but not surfaced in the simplified one-line view
        return "";
    }
}
