package com.useanalyse.paper.placeholder;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import com.useanalyse.core.model.ReadLeaderboard;
import com.useanalyse.core.read.ReadCache;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/**
 * PlaceholderAPI expansion backed by the Server Read API cache.
 * Available placeholders (all reads are cached, never block the main thread;
 * unknown players/stats read as 0, the first call after a join may lag one
 * refresh behind):
 *
 *   %analyse_playtime%                      total playtime, e.g. "12h 34m"
 *   %analyse_playtime_seconds%              total playtime in seconds
 *   %analyse_sessions%                      session count
 *   %analyse_stat_<stat>%                   latest value of a custom stat
 *   %analyse_stat_<stat>_rank%              rank (1-based) in that stat
 *   %analyse_leaderboard_name_<stat>_<n>%   player name at rank n (1-based)
 *   %analyse_leaderboard_value_<stat>_<n>%  their value
 *
 * Stat names match case-insensitively and may contain underscores. The read
 * API needs a Pro/Network plan; on Free every value reads as 0.
 */
public final class AnalyseExpansion extends PlaceholderExpansion {
    private final ReadCache cache;
    private final String version;

    public AnalyseExpansion(ReadCache cache, String version) {
        this.cache = cache;
        this.version = version;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "analyse";
    }

    @Override
    public @NotNull String getAuthor() {
        return "Analyse";
    }

    @Override
    public @NotNull String getVersion() {
        return version;
    }

    /** Registered by the plugin itself, so it must survive {@code /papi reload}. */
    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onPlaceholderRequest(Player player, String params) {
        if (player == null || params == null) return null;
        return resolve(player.getName(), params);
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (player == null || params == null || player.getName() == null) return null;
        return resolve(player.getName(), params);
    }

    private String resolve(String playerName, String params) {
        if (cache == null) return null;
        String lower = params.toLowerCase();
        if (lower.equals("playtime")) return ReadCache.formatPlaytime(cache.playSeconds(playerName));
        if (lower.equals("playtime_seconds")) return Long.toString(cache.playSeconds(playerName));
        if (lower.equals("sessions")) return Long.toString(cache.sessions(playerName));

        if (lower.startsWith("stat_")) {
            String rest = params.substring("stat_".length());
            if (rest.toLowerCase().endsWith("_rank") && rest.length() > "_rank".length()) {
                String stat = rest.substring(0, rest.length() - "_rank".length());
                return Integer.toString(cache.statRank(playerName, stat));
            }
            return ReadCache.formatValue(cache.statValue(playerName, rest));
        }

        if (lower.startsWith("leaderboard_name_") || lower.startsWith("leaderboard_value_")) {
            boolean names = lower.startsWith("leaderboard_name_");
            String rest = params.substring(names ? "leaderboard_name_".length() : "leaderboard_value_".length());
            int split = rest.lastIndexOf('_');
            if (split <= 0) return null;
            int position;
            try {
                position = Integer.parseInt(rest.substring(split + 1));
            } catch (NumberFormatException e) {
                return null;
            }
            if (position < 1) return null;
            String stat = rest.substring(0, split);
            ReadLeaderboard.Entry entry = cache.leaderboardEntry(stat, position);
            if (entry == null) return names ? "" : "0";
            return names ? (entry.name == null ? "" : entry.name) : ReadCache.formatValue(entry.value);
        }

        return null;
    }
}
