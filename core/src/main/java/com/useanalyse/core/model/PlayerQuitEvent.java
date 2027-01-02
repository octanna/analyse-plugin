package com.useanalyse.core.model;

import com.useanalyse.core.json.Json;

public class PlayerQuitEvent extends IngestEvent {
    public Long sessionSeconds;

    public String reason;

    /**
     * The plugin-side session this quit closes (never serialised). The flush
     * thread uses it to take exactly that session out of the online set once
     * the quit is in a batch.
     */
    public transient Object session;

    public PlayerQuitEvent() {}

    public PlayerQuitEvent(Player player, Long sessionSeconds, String reason) {
        this.player = player;
        this.sessionSeconds = sessionSeconds;
        this.reason = reason;
    }

    @Override
    protected String type() {
        return "player_quit";
    }

    @Override
    protected void writeFields(Json.Obj o) {
        o.num("session_seconds", sessionSeconds);
        o.str("reason", reason);
    }
}
