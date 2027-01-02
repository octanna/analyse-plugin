package com.useanalyse.core.model;

import java.util.ArrayList;
import java.util.List;

/** One player as returned by the Server Read API (GET /api/v1/server/player/<name>, or several from /player?name=). */
public class ReadPlayer {
    public String name;
    public String uuid;
    public String country;
    public String referrer;
    public long sessions;
    public long playSeconds;
    public List<Statistic> statistics = new ArrayList<>();

    public static class Statistic {
        public String name;
        public double value;
        /** Rank (1-based) among players' latest values for this stat; 0 when unranked. */
        public int rank;
        /** False when the lookup didn't ask for this stat's rank, so {@link #rank} says nothing. */
        public boolean rankKnown;
    }

    /** Latest entry for a stat name (case-insensitive), or null when the player has none. */
    public Statistic stat(String statName) {
        if (statName == null) return null;
        for (Statistic s : statistics) {
            if (statName.equalsIgnoreCase(s.name)) return s;
        }
        return null;
    }
}
