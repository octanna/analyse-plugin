package com.useanalyse.core.model;

import com.useanalyse.core.json.Json;
import com.useanalyse.core.util.Referrers;

public class PlayerJoinEvent extends IngestEvent {
    public String referrer;

    /** Why referrer is null: "ip", "localhost" or "missing". Omitted when a referrer is set. */
    public String referrerReason;

    public Boolean isNew;

    /**
     * The address the player typed, unparsed. When set, {@link #referrer}
     * and {@link #referrerReason} are worked out from it on the flush
     * thread instead of in the join handler.
     */
    public String virtualHost;
    public String defaultReferrer;
    private boolean hostResolved;

    public PlayerJoinEvent() {}

    public PlayerJoinEvent(Player player, String referrer, Boolean isNew) {
        this.player = player;
        this.referrer = referrer;
        this.isNew = isNew;
    }

    /** Join whose referrer is derived later from the raw virtual host (and the configured default). */
    public static PlayerJoinEvent fromHost(Player player, String virtualHost, String defaultReferrer, Boolean isNew) {
        PlayerJoinEvent ev = new PlayerJoinEvent(player, null, isNew);
        ev.virtualHost = virtualHost;
        ev.defaultReferrer = defaultReferrer;
        return ev;
    }

    /** Fills referrer/referrerReason from the raw host once. Idempotent. */
    public void resolveReferrer() {
        if (hostResolved || referrer != null || referrerReason != null) return;
        hostResolved = true;
        String host = Referrers.normalise(virtualHost);
        if (host != null) {
            referrer = host;
        } else if (defaultReferrer != null && !defaultReferrer.isBlank()) {
            referrer = defaultReferrer.trim();
        } else {
            referrerReason = Referrers.reasonFor(virtualHost);
        }
    }

    @Override
    protected String type() {
        return "player_join";
    }

    @Override
    protected void writeFields(Json.Obj o) {
        resolveReferrer();
        o.str("referrer", referrer);
        if (referrer == null) o.str("referrer_reason", referrerReason);
        o.bool("is_new", isNew);
    }
}
