package net.analyse.core.queue;

import net.analyse.core.model.IngestEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Bounded in-memory queue with batch draining.
 * Never blocks the main thread — producers offer, consumer polls.
 */
public class EventQueue {
    private final BlockingQueue<IngestEvent> queue;
    private final int maxBatchSize;
    private final AtomicLong dropped = new AtomicLong(0);
    private final Logger log;

    public EventQueue(int capacity, int maxBatchSize, Logger log) {
        this.queue = new LinkedBlockingQueue<>(capacity);
        this.maxBatchSize = maxBatchSize;
        this.log = log;
    }

    public void offer(IngestEvent e) {
        if (!queue.offer(e)) {
            dropped.incrementAndGet();
            if (dropped.get() % 100 == 0 && log != null) {
                log.warning("Analyse queue full — dropped " + dropped.get() + " events (capacity " + queue.remainingCapacity() + ")");
            }
        }
    }

    public List<IngestEvent> drain(long timeoutMs) {
        List<IngestEvent> out = new ArrayList<>(maxBatchSize);
        try {
            IngestEvent first = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (first == null) return out;
            out.add(first);
            while (out.size() < maxBatchSize) {
                IngestEvent nxt = queue.poll();
                if (nxt == null) break;
                out.add(nxt);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    public int size() { return queue.size(); }
    public long droppedCount() { return dropped.get(); }
    public int capacity() { return queue.remainingCapacity() + queue.size(); }
}
