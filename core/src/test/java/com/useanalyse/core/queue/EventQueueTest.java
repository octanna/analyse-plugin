package com.useanalyse.core.queue;

import com.useanalyse.core.model.CustomEvent;
import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.model.PlayerQuitEvent;
import com.useanalyse.core.model.StatEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class EventQueueTest {
    private static final IngestEvent.Player P = new IngestEvent.Player("u1", "Steve");

    private static StatEvent stat(int i) { return new StatEvent(P, "Gems", i); }
    private static CustomEvent custom() { return new CustomEvent(P, "buy", 1.0, null); }
    private static PlayerJoinEvent join() { return new PlayerJoinEvent(P, null, false); }
    private static PlayerQuitEvent quit() { return new PlayerQuitEvent(P, 1L, "quit"); }

    @Test
    void joinsAndQuitsComeOutFirstAndInOrder() {
        EventQueue q = new EventQueue(10, null);
        IngestEvent s = stat(1), c = custom(), join = join(), quit = quit(), rejoin = join();
        for (IngestEvent e : List.of(s, join, c, quit, rejoin)) q.offer(e);
        assertEquals(List.of(join, quit, rejoin, c, s), q.drain(100, 100));
        assertEquals(0, q.size());
    }

    @Test
    void aFullQueueGivesUpStatsThenCustomEventsForJoinsAndQuits() {
        EventQueue q = new EventQueue(4, null);
        IngestEvent c = custom(), old = stat(1), recent = stat(2), last = stat(3);
        for (IngestEvent e : List.of(c, old, recent, last)) assertTrue(q.offer(e));
        assertFalse(q.offer(stat(4)), "a stat never takes a place");
        assertFalse(q.offer(custom()), "nor does a custom event");
        IngestEvent first = join(), second = quit();
        assertTrue(q.offer(first));
        assertTrue(q.offer(second));
        assertEquals(4, q.size());
        assertEquals(4, q.droppedCount(), "a replaced event counts as dropped");
        assertEquals(List.of(first, second, c, last), q.drain(100, 100), "the oldest stats went");

        for (int i = 0; i < 4; i++) q.offer(i == 0 ? custom() : join());
        assertTrue(q.offer(quit()), "no stats left: the custom event goes");
        assertFalse(q.offer(quit()), "only joins and quits left: dropped as before");
        assertEquals(4, q.size());
        assertEquals(6, q.droppedCount());
    }

    @Test
    void onlyABatchOfNothingButStatsIsBigger() {
        EventQueue q = new EventQueue(1_000, null);
        for (int i = 0; i < 300; i++) q.offer(stat(i));
        q.offer(custom());
        q.offer(join());
        assertTrue(q.hasSessions());
        assertEquals(10, q.drain(10, 200).size());
        assertFalse(q.hasSessions());
        q.offer(custom());
        assertEquals(10, q.drain(10, 200).size());
        List<IngestEvent> stats = q.drain(10, 200);
        assertEquals(200, stats.size());
        assertEquals(17.0, ((StatEvent) stats.get(0)).value, "still in the order they were offered");
        assertEquals(83, q.size());
        assertEquals(83, q.clear());
        assertEquals(0, q.size());
    }

    /** Several region threads and the flush thread at once: nothing lost, counted twice or over the limit. */
    @Test
    void staysBoundedAndCountsEveryEventUnderLoad() throws Exception {
        int threads = 6, each = 30_000, capacity = 500;
        EventQueue q = new EventQueue(capacity, null);
        AtomicInteger refusedSessions = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean();
        List<IngestEvent> out = new ArrayList<>();
        Thread flusher = new Thread(() -> {
            while (!done.get()) {
                out.addAll(q.drain(7, 50));
                Thread.onSpinWait();
            }
        });
        flusher.start();
        List<Thread> producers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread producer = new Thread(() -> {
                for (int i = 0; i < each; i++) {
                    IngestEvent e = i % 10 == 0 ? join() : i % 10 == 1 ? custom() : stat(i);
                    if (!q.offer(e) && e instanceof PlayerJoinEvent) refusedSessions.incrementAndGet();
                }
            });
            producers.add(producer);
            producer.start();
        }
        for (Thread producer : producers) producer.join();
        done.set(true);
        flusher.join();
        assertTrue(q.size() <= capacity);
        int waiting = q.size();
        List<IngestEvent> rest = q.drain(capacity * 2, capacity * 2);
        assertEquals(waiting, rest.size(), "the size matches what is really queued");
        assertEquals(0, q.size());
        out.addAll(rest);
        assertEquals(threads * each, out.size() + q.droppedCount());
        long joins = out.stream().filter(e -> e instanceof PlayerJoinEvent).count();
        assertEquals(threads * each / 10, joins + refusedSessions.get(), "an accepted join is never dropped later");
    }
}
