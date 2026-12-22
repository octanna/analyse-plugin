package net.analyse.core.queue;

import net.analyse.core.model.IngestEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Bounded in-memory queue with batch draining.
 * Never blocks the game thread: producers offer (dropping on overflow), the
 * single flush thread drains.
 */
public class EventQueue {
    private final BlockingQueue<IngestEvent> queue;
    private final AtomicLong dropped = new AtomicLong(0);
    private final Logger log;

    public EventQueue(int capacity, Logger log) {
        this.queue = new LinkedBlockingQueue<>(capacity);
        this.log = log;
    }

    /** Queues an event; false (and counted as dropped) when the queue is full. */
    public boolean offer(IngestEvent e) {
        if (e == null) return false;
        if (queue.offer(e)) return true;
        long n = dropped.incrementAndGet();
        if (n % 100 == 1 && log != null) {
            log.warning("Analyse: too many events waiting to send. " + n + " events dropped.");
        }
        return false;
    }

    /** Takes up to {@code max} queued events without waiting. */
    public List<IngestEvent> drain(int max) {
        List<IngestEvent> out = new ArrayList<>(Math.min(max, Math.max(1, queue.size())));
        queue.drainTo(out, max);
        return out;
    }

    /** Drops everything queued (no API key: nothing can be sent). */
    public int clear() {
        int n = queue.size();
        queue.clear();
        return n;
    }

    public int size() { return queue.size(); }
    public long droppedCount() { return dropped.get(); }
    public int capacity() { return queue.remainingCapacity() + queue.size(); }
}
