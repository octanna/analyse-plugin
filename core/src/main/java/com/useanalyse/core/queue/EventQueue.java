package com.useanalyse.core.queue;

import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.model.PlayerQuitEvent;
import com.useanalyse.core.model.StatEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Bounded in-memory queue with batch draining.
 * Never blocks the game thread: producers offer (dropping on overflow), the
 * single flush thread drains.
 *
 * <p>Joins and quits go first, then custom events, then stats, each in the
 * order they were offered. All three share one capacity. When it is used up, a
 * join or quit takes the place of the oldest stat, or of the oldest custom
 * event when no stats are waiting.</p>
 */
public class EventQueue {
    /** Joins and quits share one lane, so a join always leaves before its own quit. */
    private final Queue<IngestEvent> sessions = new ConcurrentLinkedQueue<>();
    private final Queue<IngestEvent> custom = new ConcurrentLinkedQueue<>();
    private final Queue<IngestEvent> stats = new ConcurrentLinkedQueue<>();
    private final int capacity;
    /** Places taken. Claimed before an event is added, so the lanes never hold more than the capacity. */
    private final AtomicInteger size = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong(0);
    private final Logger log;

    public EventQueue(int capacity, Logger log) {
        this.capacity = capacity;
        this.log = log;
    }

    /**
     * Queues an event; false when the queue is full and the event was dropped.
     * A join or quit is only dropped when the queue holds nothing but joins and
     * quits. Every dropped event is counted, whichever it was.
     */
    public boolean offer(IngestEvent e) {
        if (e == null) return false;
        boolean session = e instanceof PlayerJoinEvent || e instanceof PlayerQuitEvent;
        if (size.incrementAndGet() > capacity) {
            size.decrementAndGet();
            boolean replaced = session && (stats.poll() != null || custom.poll() != null);
            countDropped();
            if (!replaced) return false;
            // The new event takes over the place of the one just removed.
        }
        (session ? sessions : e instanceof StatEvent ? stats : custom).add(e);
        return true;
    }

    private void countDropped() {
        long n = dropped.incrementAndGet();
        if (n % 100 == 1 && log != null) {
            log.warning("Too many events waiting to send. " + n + " events dropped.");
        }
    }

    /**
     * Takes up to {@code max} queued events without waiting, or up to
     * {@code maxStats} when only stats are waiting.
     */
    public List<IngestEvent> drain(int max, int maxStats) {
        int limit = sessions.isEmpty() && custom.isEmpty() ? maxStats : max;
        List<IngestEvent> out = new ArrayList<>(Math.min(limit, Math.max(1, size())));
        take(sessions, max, out);
        take(custom, max, out);
        // Something else slipped in since the check above: back to the normal size.
        if (!out.isEmpty()) limit = max;
        take(stats, limit, out);
        size.addAndGet(-out.size());
        return out;
    }

    private static void take(Queue<IngestEvent> lane, int limit, List<IngestEvent> out) {
        IngestEvent e;
        while (out.size() < limit && (e = lane.poll()) != null) out.add(e);
    }

    /** Drops everything queued (no API key: nothing can be sent). */
    public int clear() {
        int n = 0;
        for (Queue<IngestEvent> lane : List.of(sessions, custom, stats)) {
            while (lane.poll() != null) n++;
        }
        size.addAndGet(-n);
        return n;
    }

    /** True while a join or quit is waiting. */
    public boolean hasSessions() { return !sessions.isEmpty(); }
    public int size() { return Math.min(capacity, size.get()); }
    public long droppedCount() { return dropped.get(); }
    public int capacity() { return capacity; }
}
