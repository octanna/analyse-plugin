package com.useanalyse.core;

import com.useanalyse.core.http.Endpoints;
import com.useanalyse.core.http.IngestHttpClient;
import com.useanalyse.core.http.IngestHttpClient.Outcome;
import com.useanalyse.core.http.Transport;
import com.useanalyse.core.model.AnalyseConfig;
import com.useanalyse.core.model.BatchEnvelope;
import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.model.PlayerQuitEvent;
import com.useanalyse.core.queue.EventQueue;
import com.useanalyse.core.util.BedrockDetector;
import com.useanalyse.core.util.DebugLog;
import com.useanalyse.core.util.Referrers;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Owns everything between "an event happened" and "the API has it", the
 * same on every platform.
 *
 * <ul>
 *   <li><b>One thread, one request in flight.</b> All sending happens on a
 *   single {@code Analyse-Flush} thread with fixed-delay scheduling, so a
 *   slow or dead API can never stack up flushes or grow the thread count.</li>
 *   <li><b>Bounded backoff, no sleeping.</b> A failed batch is kept as-is
 *   (same batch id, so a request that landed but lost its response is
 *   deduplicated server-side) and retried on a later tick after 2 s, 4 s,
 *   ... up to 60 s. New events wait in the bounded queue (10,000; overflow
 *   is dropped and counted, stats and custom events before joins and
 *   quits).</li>
 *   <li><b>Joins and quits first.</b> They leave the queue before anything
 *   else, so a backlog of stats never holds them up, least of all at
 *   shutdown.</li>
 *   <li><b>Small requests.</b> Bodies over 256 bytes are gzipped. Idle
 *   servers check in every 25 s instead of every batch interval, which
 *   also keeps the connection warm (the JDK drops idle ones after 30 s, and
 *   a new TLS handshake costs more than the request). The full online list
 *   goes out on the first batch, every 5 minutes, and after anything was
 *   lost; joins and quits in between already carry every change.</li>
 *   <li><b>Cheap for game threads.</b> {@link #offer} and {@link #flushSoon}
 *   are a queue insert and a compare-and-set. Serialising, compressing and
 *   formatting all happen on the flush thread.</li>
 * </ul>
 */
public final class Dispatcher {
    public static final int QUEUE_CAPACITY = 10_000;
    /** With no events to send, check in at most this often (the dashboard's timeout is 3 minutes). */
    static final long IDLE_HEARTBEAT_MS = 25_000;
    /** How often the full online list rides along for session reconciliation. */
    static final long ONLINE_EVERY_MS = 300_000;
    /** Joins and quits are coalesced for this long, then sent. */
    static final long SOON_DELAY_MS = 1_000;
    static final long MIN_BACKOFF_MS = 2_000;
    static final long MAX_BACKOFF_MS = 60_000;
    /** After a 4xx (bad key, invalid batch) wait this long before sending again. */
    static final long REJECTED_PAUSE_MS = 60_000;
    /** A backlog drains at most this many full batches per tick. */
    static final int MAX_BATCHES_PER_TICK = 10;
    /** Most events in a batch that holds only stats. Any other batch keeps to max-batch-size. */
    static final int MAX_STAT_BATCH = 1_000;
    /** The default max-batch-size. */
    private static final int DEFAULT_BATCH = 100;
    static final int GZIP_MIN_BYTES = 256;

    private final DebugLog log;
    private final String pluginType;
    private final String pluginVersion;
    private final String serverId;
    private final Sessions sessions;
    private final EventQueue queue;
    private final EventCheck check;
    private final Transport transport;
    private final ScheduledExecutorService exec;
    private final AtomicBoolean soonPending = new AtomicBoolean();
    private final Clock clock;

    private volatile AnalyseConfig config;
    /** Built on first use, off the game thread; null after a config change until then. */
    private volatile IngestHttpClient http;
    /** The client before the last config change, for its dropped-events notice. */
    private IngestHttpClient previousHttp;
    private volatile boolean stopped;
    private ScheduledFuture<?> periodic;
    private int periodicSeconds;
    private boolean heartbeatStarted;
    private IntConsumer updateCheck;
    private ScheduledFuture<?> updateChecks;
    /** Period of the scheduled update checks, 0 while there are none. */
    private int updateCheckHours;
    /** Wait before the first update check; shortened in tests. */
    long updateCheckDelayMs = 5_000;

    // ── Flush-thread state (only touched on exec) ──
    private Pending pending;
    private long nextAttemptAtMs = Long.MIN_VALUE;
    private int failures;
    private long lastSentAtMs;
    private boolean everSent;
    private long lastOnlineSentAtMs;
    /** The key that has been sent everyone who was online when it was first used. */
    private String reportedKey;
    /** The server may have missed a join or quit: send the online list with the next batch. */
    private boolean onlineStale = true;
    private long droppedAtLastOnline;
    private boolean gzipEnabled = true;
    private boolean outageLogged;
    private final StringBuilder json = new StringBuilder(2048);
    private Deflater deflater;
    private final CRC32 crc = new CRC32();
    private byte[] deflateBuf = new byte[4096];

    /** A serialised batch waiting to be (re)sent. Its bytes never change between attempts. */
    record Pending(String batchId, byte[] json, int events, boolean carriesOnline) {}

    /** Monotonic milliseconds; swappable in tests. */
    public interface Clock {
        long millis();
    }

    /**
     * @param sessions the platform's online set; joins and quits go through
     *                 it so each session is sent closed exactly once
     */
    public Dispatcher(String pluginType, String pluginVersion, String serverId,
                      Sessions sessions, Logger log) {
        this(pluginType, pluginVersion, serverId, sessions, log,
                new Transport("Analyse/" + pluginVersion + " (" + pluginType + ")"),
                () -> System.nanoTime() / 1_000_000L);
    }

    Dispatcher(String pluginType, String pluginVersion, String serverId,
               Sessions sessions, Logger log, Transport transport, Clock clock) {
        this.pluginType = pluginType;
        this.pluginVersion = pluginVersion;
        this.serverId = serverId;
        this.sessions = sessions;
        this.log = new DebugLog(log);
        this.transport = transport;
        this.clock = clock;
        this.queue = new EventQueue(QUEUE_CAPACITY, this.log);
        this.check = new EventCheck(this.log);
        this.exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Analyse-Flush");
            t.setDaemon(true);
            return t;
        });
    }

    // ── Configuration and lifecycle ─────────────────────────────────────

    /**
     * Applies a (re)loaded config: new key or endpoint take effect on the next
     * send, queued events are kept, and a pending backoff is cleared so a
     * freshly linked key is tried right away.
     */
    public synchronized void configure(AnalyseConfig cfg) {
        boolean reload = config != null;
        log.configure(cfg);
        if (cfg.hasApiKey() && !Endpoints.isSecure(cfg.getEndpoint())) {
            log.warning("The endpoint in config.yml must start with https://, so nothing is sent.");
        }
        if (http != null) previousHttp = http;
        this.config = cfg;
        this.http = null;
        if (periodic != null && periodicSeconds != cfg.getBatchIntervalSeconds()) {
            periodic.cancel(false);
            periodic = null;
            start();
        }
        applyUpdateChecks();
        if (reload) {
            runOnFlushThread(() -> {
                failures = 0;
                nextAttemptAtMs = Long.MIN_VALUE;
                onlineStale = true; // the new key may belong to another server
            });
        }
    }

    /** Starts the periodic flush. Call after {@link #configure}. */
    public synchronized void start() {
        if (periodic != null || stopped || config == null) return;
        periodicSeconds = config.getBatchIntervalSeconds();
        periodic = exec.scheduleWithFixedDelay(this::tick, periodicSeconds, periodicSeconds, TimeUnit.SECONDS);
        if (!heartbeatStarted) {
            heartbeatStarted = true;
            exec.schedule(this::heartbeat, IDLE_HEARTBEAT_MS, TimeUnit.MILLISECONDS);
            exec.schedule(Dispatcher::warmUp, 2, TimeUnit.SECONDS);
        }
    }

    /**
     * Flush thread: checks in exactly when a check-in is due. On the batch
     * interval alone it would slip to 30 s or more, just after the idle
     * connection was dropped.
     */
    private void heartbeat() {
        tick();
        long wait = IDLE_HEARTBEAT_MS - (clock.millis() - lastSentAtMs);
        // Failing, paused or no key: the periodic tick handles those, look again later.
        if (!everSent || wait <= 0) wait = IDLE_HEARTBEAT_MS;
        try {
            exec.schedule(this::heartbeat, wait, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    /**
     * Loads the classes the first join and quit need. Paper rewrites every
     * plugin class as it loads, so without this the first join would pay for
     * it inside a tick.
     */
    private static void warmUp() {
        new PlayerJoinEvent();
        new PlayerQuitEvent();
        Referrers.normalise("warm.up");
        BedrockDetector.clientType(new UUID(1, 1), "warmup", null, null);
    }

    /**
     * Stops sending: one last attempt for whatever is pending and queued
     * (ignoring backoff), waiting at most {@code maxWaitMs} so a slow
     * endpoint cannot stall shutdown, then stops every thread.
     */
    public void shutdown(long maxWaitMs) {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            if (periodic != null) periodic.cancel(false);
        }
        boolean finished = false;
        try {
            Future<?> last = exec.submit(this::finalFlush);
            last.get(maxWaitMs, TimeUnit.MILLISECONDS);
            finished = true;
        } catch (TimeoutException e) {
            log.warning("Final send timed out. " + (queue.size() + (pending == null ? 0 : pending.events())) + " events not sent.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.log(Level.FINE, "The last send before shutdown failed.", e);
        }
        exec.shutdownNow();
        transport.close();
        if (finished && deflater != null) deflater.end();
    }

    /** The platform's logger with {@code log-level} applied and the API key removed. */
    public Logger log() {
        return log;
    }

    // ── Producers (any thread) ──────────────────────────────────────────

    /**
     * Queues an event. Never blocks; drops (and counts) on overflow. Stats and
     * custom events the server would refuse are fixed or skipped here, so one
     * bad value can't get a whole batch rejected.
     */
    public boolean offer(IngestEvent event) {
        return check.accept(event) && queue.offer(event);
    }

    /**
     * Records a quit: closes the player's session (only the first call per
     * session gets through) and queues its quit. Lock-free, safe on any game
     * or region thread. Returns false when the session was already closed.
     */
    public boolean quit(String uuid, Supplier<IngestEvent.Player> fallback, String reason) {
        PlayerQuitEvent ev = sessions.close(uuid, fallback, reason, System.currentTimeMillis());
        if (ev == null) return false;
        // A quit that can't be queued will never be sent: let the server's
        // reconciliation close the session instead (still exactly one close).
        if (!queue.offer(ev)) sessions.retire(ev);
        flushSoon();
        return true;
    }

    /**
     * {@link #quit} for proxies: a disconnect of someone with no open session
     * (refused or unfinished login) is not a visit.
     */
    public boolean quitIfOnline(String uuid, Supplier<IngestEvent.Player> fallback, String reason) {
        return sessions.isOnline(uuid) && quit(uuid, fallback, reason);
    }

    public Sessions sessions() { return sessions; }

    /**
     * Sends soon (about a second from now), coalescing every call in that
     * second into one request. Used for joins and quits so players show up
     * on the dashboard right away.
     */
    public void flushSoon() {
        if (stopped || !soonPending.compareAndSet(false, true)) return;
        try {
            exec.schedule(() -> {
                soonPending.set(false);
                tick();
            }, SOON_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            soonPending.set(false);
        }
    }

    /** Runs blocking background work (read API, update checks) on the bounded worker pool. */
    public Executor worker() {
        return transport.worker();
    }

    /**
     * Runs {@code check} on the worker pool while update checks are on, giving
     * it the period in hours. {@link #configure} starts, stops and re-times it.
     */
    public synchronized void scheduleUpdateChecks(IntConsumer check) {
        this.updateCheck = check;
        applyUpdateChecks();
    }

    private synchronized void applyUpdateChecks() {
        if (updateCheck == null || stopped) return;
        int hours = config.isUpdateCheckEnabled() ? config.getUpdateCheckPeriodHours() : 0;
        if (hours == updateCheckHours) return;
        if (updateChecks != null) updateChecks.cancel(false);
        updateChecks = null;
        updateCheckHours = hours;
        if (hours == 0) return;
        IntConsumer check = updateCheck;
        updateChecks = exec.scheduleWithFixedDelay(() -> {
            try {
                transport.worker().execute(() -> check.accept(hours));
            } catch (RejectedExecutionException ignored) {
                // worker busy or shutting down: the next period retries
            }
        }, updateCheckDelayMs, TimeUnit.HOURS.toMillis(hours), TimeUnit.MILLISECONDS);
    }

    public Transport transport() { return transport; }
    public EventQueue queue() { return queue; }

    /** The API client for the current config, built on first use. Null before {@link #configure}. */
    public IngestHttpClient http() {
        IngestHttpClient c = http;
        if (c != null) return c;
        synchronized (this) {
            if (http == null && config != null) {
                c = new IngestHttpClient(transport, config.getEndpoint(), config.getApiKey(), log);
                c.copyDroppedFrom(previousHttp);
                previousHttp = null;
                http = c;
            }
            return http;
        }
    }

    public AnalyseConfig config() { return config; }
    /** True while the last send failed and a retry is scheduled. */
    public boolean isRetrying() { return failures > 0; }

    /** Tests: one tick on the real flush thread. */
    Future<?> submitTick() {
        return exec.submit(this::tick);
    }

    private void runOnFlushThread(Runnable r) {
        try {
            exec.execute(r);
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    // ── Flush thread ────────────────────────────────────────────────────

    /** One scheduling round. Never throws (an exception would cancel the periodic task). */
    void tick() {
        try {
            flushRound(false);
        } catch (Throwable t) {
            log.warning("Something went wrong while sending data. Will try again.");
            log.log(Level.FINE, "Sending failed.", t);
        }
    }

    private void finalFlush() {
        flushRound(true);
    }

    private void flushRound(boolean isFinal) {
        AnalyseConfig cfg = config;
        if (cfg == null) return;
        if (!cfg.isConfigured()) {
            // No key (or an insecure endpoint): nothing can be sent, so don't hold memory.
            queue.clear();
            sessions.retireClosed();
            pending = null;
            return;
        }
        IngestHttpClient client = http();
        // A newly linked key has never heard of the players already on: joins
        // are dropped while there is no key, and none is raised at startup.
        if (!isFinal && !cfg.getApiKey().equals(reportedKey)) {
            reportedKey = cfg.getApiKey();
            sessions.openJoins(System.currentTimeMillis() - 1_000).forEach(queue::offer);
        }
        // Only what was queued when this round began. Events that arrive while
        // a request is in flight wait for their own send instead of each going
        // out as a tiny extra request.
        int backlog = queue.size();
        boolean finalOnlineSent = false;
        int sent = 0;
        while (sent < MAX_BATCHES_PER_TICK) {
            // Shutting down: leave the time that is left to the final flush, which sends quits first.
            if (!isFinal && stopped) return;
            long now = clock.millis();
            if (!isFinal && now < nextAttemptAtMs) return;
            if (pending == null) {
                boolean onlineDue = onlineStale || now - lastOnlineSentAtMs >= ONLINE_EVERY_MS
                        || queue.droppedCount() != droppedAtLastOnline;
                boolean heartbeatDue = !everSent || now - lastSentAtMs >= IDLE_HEARTBEAT_MS;
                if (queue.size() == 0 && !heartbeatDue && !isFinal) return;
                if (queue.size() == 0 && isFinal && sent > 0) return;
                long dropped = queue.droppedCount();
                List<IngestEvent> events = queue.drain(cfg.getMaxBatchSize(), statBatchSize(cfg));
                // At shutdown the list is only right once the last quit is in. Once is enough.
                if (isFinal) {
                    onlineDue = !finalOnlineSent && !queue.hasSessions();
                    finalOnlineSent |= onlineDue;
                }
                pending = build(events, onlineDue);
                backlog -= pending.events();
                if (onlineDue) droppedAtLastOnline = dropped;
            }
            Outcome outcome = attempt(client, pending);
            if (outcome == Outcome.NO_GZIP) {
                gzipEnabled = false;
                log.info("The API does not accept compressed data, sending uncompressed.");
                outcome = attempt(client, pending);
            }
            switch (outcome) {
                case OK -> {
                    lastSentAtMs = now;
                    everSent = true;
                    if (pending.carriesOnline()) {
                        lastOnlineSentAtMs = now;
                        onlineStale = false;
                    }
                    pending = null;
                    failures = 0;
                    nextAttemptAtMs = Long.MIN_VALUE;
                    if (outageLogged) {
                        outageLogged = false;
                        log.info("Connection restored.");
                    }
                    if (queue.size() == 0 || (!isFinal && backlog <= 0)) return;
                    // At shutdown only the time limit stops joins and quits.
                    if (!isFinal || !queue.hasSessions()) sent++;
                }
                case RETRY -> {
                    failures++;
                    onlineStale = !pending.carriesOnline();
                    nextAttemptAtMs = now + backoff(failures);
                    if (!outageLogged) {
                        outageLogged = true;
                        log.warning("Couldn't reach " + host(client.endpoint()) + ". Will keep trying.");
                    }
                    return;
                }
                case REJECTED, NO_GZIP -> {
                    pending = null;
                    onlineStale = true;
                    failures = 0;
                    nextAttemptAtMs = now + REJECTED_PAUSE_MS;
                    return;
                }
            }
        }
    }

    /**
     * A stats backlog goes out in bigger batches, or a busy server queues stats
     * faster than it can send them. An owner who lowered max-batch-size below
     * the default keeps that limit for stats too.
     */
    private static int statBatchSize(AnalyseConfig cfg) {
        int max = cfg.getMaxBatchSize();
        return max < DEFAULT_BATCH ? max : MAX_STAT_BATCH;
    }

    /** 2 s, 4 s, 8 s ... capped at 60 s, with up to 20% jitter so a fleet doesn't retry in lockstep. */
    static long backoff(int failures) {
        long base = Math.min(MAX_BACKOFF_MS, MIN_BACKOFF_MS << Math.min(10, Math.max(0, failures - 1)));
        return base + ThreadLocalRandom.current().nextLong(base / 5 + 1);
    }

    private Pending build(List<IngestEvent> events, boolean withOnline) {
        BatchEnvelope env = new BatchEnvelope(UUID.randomUUID().toString(), serverId, events, pluginVersion, pluginType);
        // Order matters: the drained quits leave the online set first, then
        // the snapshot is taken. A player missing from online[] therefore
        // always has their quit in this batch or an earlier one, so the
        // server can't close a session by reconciliation and again by quit.
        sessions.retire(events);
        if (withOnline) env.online = sessions.snapshot();
        json.setLength(0);
        env.writeJson(json);
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        if (json.capacity() > 64 * 1024) json.trimToSize(); // don't keep a one-off spike's buffer
        return new Pending(env.batchId, bytes, events.size(), withOnline);
    }

    private Outcome attempt(IngestHttpClient client, Pending p) {
        if (gzipEnabled && p.json().length >= GZIP_MIN_BYTES) {
            byte[] gz = gzip(p.json());
            return client.sendBatch(gz, gz.length, true, p.batchId(), p.events());
        }
        return client.sendBatch(p.json(), p.json().length, false, p.batchId(), p.events());
    }

    /** RFC 1952 gzip with a reused Deflater (a new GZIPOutputStream per batch allocates a native zlib stream each time). */
    byte[] gzip(byte[] input) {
        if (deflater == null) deflater = new Deflater(6, true);
        deflater.reset();
        deflater.setInput(input);
        deflater.finish();
        crc.reset();
        crc.update(input, 0, input.length);
        int bound = input.length + input.length / 1000 + 64;
        if (deflateBuf.length < bound) deflateBuf = new byte[bound];
        int n = 0;
        while (!deflater.finished()) {
            if (n == deflateBuf.length) deflateBuf = Arrays.copyOf(deflateBuf, deflateBuf.length * 2);
            n += deflater.deflate(deflateBuf, n, deflateBuf.length - n);
        }
        byte[] out = new byte[10 + n + 8];
        out[0] = 0x1f;
        out[1] = (byte) 0x8b;
        out[2] = 8; // deflate
        out[9] = (byte) 0xff; // unknown OS
        System.arraycopy(deflateBuf, 0, out, 10, n);
        int crcValue = (int) crc.getValue();
        int t = 10 + n;
        out[t] = (byte) crcValue;
        out[t + 1] = (byte) (crcValue >>> 8);
        out[t + 2] = (byte) (crcValue >>> 16);
        out[t + 3] = (byte) (crcValue >>> 24);
        out[t + 4] = (byte) input.length;
        out[t + 5] = (byte) (input.length >>> 8);
        out[t + 6] = (byte) (input.length >>> 16);
        out[t + 7] = (byte) (input.length >>> 24);
        if (deflateBuf.length > 64 * 1024) deflateBuf = new byte[4096];
        return out;
    }

    private static String host(String endpoint) {
        try {
            String h = java.net.URI.create(endpoint).getHost();
            return h == null ? "the Analyse API" : h;
        } catch (RuntimeException e) {
            return "the Analyse API";
        }
    }
}
