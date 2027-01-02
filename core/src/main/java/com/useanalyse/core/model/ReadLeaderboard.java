package com.useanalyse.core.model;

import java.util.ArrayList;
import java.util.List;

/** One stat leaderboard as returned by GET /api/v1/server/leaderboard/<stat> (latest value per player, best first). */
public class ReadLeaderboard {
    public String stat;
    public int players;
    public List<Entry> leaderboard = new ArrayList<>();

    public static class Entry {
        public int rank;
        public String name;
        public String uuid;
        public double value;
    }

    /** Entry at a 1-based position, or null when the board is shorter than that. */
    public Entry at(int position) {
        for (Entry e : leaderboard) {
            if (e.rank == position) return e;
        }
        return null;
    }
}
