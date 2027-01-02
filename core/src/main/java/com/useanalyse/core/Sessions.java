package com.useanalyse.core;

import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.model.PlayerQuitEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Who is online, keyed by UUID string, and the rule that every session is
 * sent closed exactly once.
 *
 * <p>Lock-free, so join/quit handlers on the main thread or any Folia
 * region thread never wait on the flush thread:</p>
 * <ul>
 *   <li>{@link #close} flips the session's {@code closed} flag with a
 *   compare-and-set. Only the caller that wins gets a quit event; every
 *   other call (a second quit, the shutdown sweep racing a quit) gets
 *   null.</li>
 *   <li>The closed session stays in the map until the flush thread drains
 *   its quit into a batch ({@link #retire}). The online snapshot is taken
 *   after that, so a player is missing from {@code online[]} only once
 *   their quit is in this batch or an earlier one. The server therefore
 *   never closes a session by reconciliation and then again from a late
 *   quit.</li>
 * </ul>
 */
public final class Sessions {
    /** One stint online. Identity matters: retire removes only this exact session. */
    static final class Session {
        final long joinedAtMs;
        final IngestEvent.Player player;
        final AtomicBoolean closed;

        Session(long joinedAtMs, IngestEvent.Player player, boolean closed) {
            this.joinedAtMs = joinedAtMs;
            this.player = player;
            this.closed = new AtomicBoolean(closed);
        }
    }

    private final ConcurrentHashMap<String, Session> online = new ConcurrentHashMap<>();

    /**
     * Players whose closed session was just retired, with the time it was.
     * A second quit for the same session that arrives after the flush thread
     * retired it (quit event racing the shutdown sweep) must not look like a
     * player who joined before the plugin loaded, or the server gets two quits.
     */
    private final ConcurrentHashMap<String, Long> recentlyClosed = new ConcurrentHashMap<>();
    private static final long RECENT_CLOSE_MS = 30_000;
    private static final int RECENT_CLOSE_MAX = 4096;

    /** Starts a session. A session still in the map (missed quit) is replaced; the server closes it on this join. */
    public void joined(IngestEvent.Player player, long atMs) {
        recentlyClosed.remove(player.uuid);
        online.put(player.uuid, new Session(atMs, player, false));
    }

    /**
     * A join for everyone still online, dated when their session began, so
     * the server takes one it already has as a repeat. Sessions that began
     * after {@code beforeMs} are left out: their own join may not be queued
     * yet, and ours could land behind their quit.
     */
    List<PlayerJoinEvent> openJoins(long beforeMs) {
        List<PlayerJoinEvent> joins = new ArrayList<>();
        for (Session s : online.values()) {
            if (s.closed.get() || s.joinedAtMs > beforeMs) continue;
            PlayerJoinEvent ev = new PlayerJoinEvent(s.player, null, null);
            ev.occurredAtMs = s.joinedAtMs;
            joins.add(ev);
        }
        return joins;
    }

    /**
     * Closes the player's session and returns its quit event, or null when
     * it was already closed by another call. {@code fallback} builds the
     * player block when no join was seen (the plugin was enabled after the
     * player joined); that close is recorded too, so it is also sent once.
     */
    public PlayerQuitEvent close(String uuid, Supplier<IngestEvent.Player> fallback, String reason, long atMs) {
        while (true) {
            Session s = online.get(uuid);
            if (s == null) {
                Long closedAt = recentlyClosed.get(uuid);
                if (closedAt != null && atMs - closedAt < RECENT_CLOSE_MS) return null; // already closed and sent
                Session untracked = new Session(atMs, fallback.get(), true);
                if (online.putIfAbsent(uuid, untracked) != null) continue; // a join or close raced us: re-read
                return quitFor(untracked, 0, reason, atMs);
            }
            if (!s.closed.compareAndSet(false, true)) return null;
            return quitFor(s, Math.max(0, (atMs - s.joinedAtMs) / 1000), reason, atMs);
        }
    }

    private static PlayerQuitEvent quitFor(Session s, long secs, String reason, long atMs) {
        PlayerQuitEvent ev = new PlayerQuitEvent(s.player, secs, reason);
        ev.occurredAtMs = atMs;
        ev.session = s;
        return ev;
    }

    /**
     * Flush thread: the quits in {@code drained} are now in a batch, so
     * their sessions leave the online set. Removes only the exact session a
     * quit belongs to, so a player who already rejoined stays online.
     */
    void retire(List<IngestEvent> drained) {
        for (IngestEvent e : drained) {
            if (e instanceof PlayerQuitEvent q) retire(q);
        }
    }

    /** One quit that will never be sent (queue full): drop its session so it can't linger online. */
    void retire(PlayerQuitEvent q) {
        if (q.session instanceof Session s && q.player != null && online.remove(q.player.uuid, s)) {
            long now = System.currentTimeMillis();
            recentlyClosed.put(q.player.uuid, now);
            if (recentlyClosed.size() > RECENT_CLOSE_MAX) recentlyClosed.values().removeIf(t -> now - t >= RECENT_CLOSE_MS);
        }
    }

    /** Drops every closed session (their quits were discarded with the queue). */
    void retireClosed() {
        online.values().removeIf(s -> s.closed.get());
    }

    public boolean isOnline(String uuid) {
        Session s = online.get(uuid);
        return s != null && !s.closed.get();
    }

    /**
     * Flush thread: UUIDs for {@code online[]}. Includes sessions closed on
     * the game thread whose quit is not in a batch yet (as far as the server
     * can know, they are still online).
     */
    List<String> snapshot() {
        return new ArrayList<>(online.keySet());
    }

    public int size() {
        return online.size();
    }
}
