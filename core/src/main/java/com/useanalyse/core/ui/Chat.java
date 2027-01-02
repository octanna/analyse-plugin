package com.useanalyse.core.ui;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Every message players and admins see in game, as MiniMessage strings.
 * One-line replies start with the "Analyse" prefix; the help and status
 * blocks start with a title. Stick to characters in Minecraft's own font:
 * ticks, crosses and arrows fall back to Unifont and look broken.
 */
public final class Chat {
    private Chat() {}

    private static final String BLUE = "<#38BDF8>";
    private static final String GREY = "<#94A3B8>";
    private static final String DARK = "<#64748B>";
    private static final String WHITE = "<#FFFFFF>";
    private static final String GREEN = "<#34D399>";
    private static final String YELLOW = "<#FBBF24>";
    private static final String RED = "<#F87171>";

    private static final String NAME = BLUE + "<bold>Analyse</bold>";
    private static final String PREFIX = NAME + DARK + " » ";

    private static String say(String colour, String text) { return PREFIX + colour + text; }

    /** Escape tags in values that come from commands, config or the network. */
    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("<", "\\<");
    }

    private static String title(String version) { return NAME + " " + DARK + esc(version); }

    private static String command(String name, String args, String what) {
        return BLUE + "/analyse " + name + (args.isEmpty() ? "" : " " + DARK + args) + " " + GREY + what;
    }

    private static String row(String label, String colour, String value) {
        return GREY + label + ": " + colour + value;
    }

    public static List<String> helpLines(String version) {
        return List.of(
            title(version),
            command("status", "", "Check your setup"),
            command("link", "<key>", "Add your API key"),
            command("event", "<name>", "Record an event"),
            command("referrer", "<code>", "Set a referrer"),
            command("reload", "", "Reload the config"),
            command("update", "", "Get the latest version")
        );
    }

    /**
     * The /analyse status block.
     *
     * @param update the version row's value from UpdateCommand.statusLine, or "" to leave it out
     */
    public static List<String> statusLines(String version, boolean hasKey, boolean configured, boolean keyRejected,
                                           long dropped, int customDropped, String update) {
        List<String> lines = new ArrayList<>();
        lines.add(title(version));
        if (!hasKey) {
            lines.add(row("API key", RED, "Missing"));
            lines.add(GREY + "Run " + BLUE + "/analyse link " + DARK + "<key>");
        } else if (keyRejected) {
            lines.add(row("API key", RED, "Rejected"));
            lines.add(GREY + "Get a new key in Settings, then run " + BLUE + "/analyse link " + DARK + "<key>");
        } else {
            lines.add(row("API key", GREEN, "Added"));
            if (!configured) lines.add(row("Endpoint", RED, "Must start with https://"));
        }
        if (!update.isEmpty()) lines.add(GREY + "Version: " + update);
        if (dropped > 0) lines.add(row("Events dropped", YELLOW, Long.toString(dropped)));
        if (customDropped > 0) lines.add(customEventsRequirePro(customDropped));
        return lines;
    }

    /** Shown by /analyse status when the server dropped custom events (Free plan). */
    public static String customEventsRequirePro(int dropped) {
        return YELLOW + "Custom events require Pro (" + dropped + " dropped)\n" + GREY + "useanalyse.com/pricing";
    }

    public static String versionCurrent() { return GREEN + "Up to date"; }
    public static String versionBehind(String next) { return YELLOW + esc(next) + " is out. Run " + BLUE + "/analyse update"; }
    public static String versionUnknown() { return YELLOW + "Couldn't check for updates"; }

    /** Sent to admins when they join. */
    public static String updateAvailable(String next) {
        return say(WHITE, "Version " + esc(next) + " is out. Run " + BLUE + "/analyse update");
    }
    public static String upToDate(String cur) { return say(GREEN, "You're on the latest version (" + esc(cur) + ")."); }
    public static String checkFailed() { return say(RED, "Couldn't check for updates. Try again soon."); }
    public static String checking() { return say(GREY, "Checking for updates..."); }
    public static String downloading(String next) { return say(GREY, "Downloading " + esc(next) + "..."); }
    public static String downloaded(String next) { return say(GREEN, esc(next) + " downloaded. Restart to finish."); }
    public static String updateFailed(String why) { return say(RED, esc(why)); }
    public static String updatesOff() { return say(RED, "Update checks are off in config.yml."); }

    public static String linked() { return say(GREEN, "API key saved. Connecting now."); }
    /** The value is in use, but config.yml could not be written. */
    public static String notSaved() { return say(YELLOW, "Couldn't save to config.yml, so this resets on restart. Check the console."); }
    public static String referrerSet(String code) { return say(GREEN, "Referrer set to " + WHITE + esc(code)); }
    public static String reloaded() { return say(GREEN, "Config reloaded."); }
    public static String reloadFailed() { return say(RED, "Couldn't reload. Check the console."); }

    public static String eventNotRecorded() { return say(RED, "Event not recorded. Check the console."); }

    public static String eventRecorded(String name, Double value, String player) {
        String amount = value == null || !Double.isFinite(value) ? ""
                : GREY + " (" + BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() + ")";
        return say(GREEN, "Recorded " + WHITE + esc(name) + amount + GREEN + " for " + WHITE + esc(player));
    }
    public static String playerNotFound(String player) { return say(RED, "No player online called " + WHITE + esc(player)); }

    public static String usage(String s) { return say(GREY, "Usage: " + WHITE + esc(s)); }
    public static String eventUsage() { return usage("/analyse event <name> [value] [player]"); }
    public static String consoleEventUsage() { return usage("/analyse event <name> [value] <player>"); }
    public static String denied() { return say(RED, "You need the analyse.admin permission."); }
    public static String unknownCommand() { return say(RED, "Unknown command. Type " + WHITE + "/analyse" + RED + " for help."); }
    public static String notStarted() { return say(RED, "Analyse didn't start. Check the console."); }
    public static String busy() { return say(RED, "Busy right now. Try again in a moment."); }
}
