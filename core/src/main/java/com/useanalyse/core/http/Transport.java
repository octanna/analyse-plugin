package com.useanalyse.core.http;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The plugin's one HTTP stack: the JDK's {@link HttpClient} (no OkHttp, no
 * Kotlin runtime) plus a small, bounded worker pool for blocking reads.
 *
 * <p>Nothing is built at plugin enable. The client (and with it the TLS
 * context) is created on first use from the flush thread, so enable stays
 * cheap and a server without an API key never loads the HTTP stack.</p>
 *
 * <p>Thread budget, fixed: the HTTP client's selector plus one
 * {@code Analyse-HTTP} thread for its callbacks, and at most two
 * {@code Analyse-Worker} threads for read-API refreshes and update checks.
 * Idle pool threads exit after 30 s.</p>
 */
public final class Transport implements AutoCloseable {
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private final String userAgent;
    private final ThreadPoolExecutor httpExecutor;
    private final ThreadPoolExecutor worker;
    private volatile HttpClient client;
    private volatile boolean closed;

    public Transport(String userAgent) {
        this.userAgent = userAgent;
        this.httpExecutor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), daemon("Analyse-HTTP"));
        this.httpExecutor.allowCoreThreadTimeOut(true);
        this.worker = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256), daemon("Analyse-Worker"), new ThreadPoolExecutor.AbortPolicy());
        this.worker.allowCoreThreadTimeOut(true);
    }

    public String userAgent() {
        return userAgent;
    }

    /** The shared client, built on first call. */
    public HttpClient client() {
        HttpClient c = client;
        if (c == null) {
            synchronized (this) {
                c = client;
                if (c == null) {
                    if (closed) throw new IllegalStateException("transport closed");
                    c = HttpClient.newBuilder()
                            .connectTimeout(CONNECT_TIMEOUT)
                            .followRedirects(HttpClient.Redirect.NEVER) // never replay the key to another host
                            .executor(httpExecutor)
                            .build();
                    client = c;
                }
            }
        }
        return c;
    }

    /**
     * Bounded pool for blocking background work (read API, update checks).
     * Rejects with {@link java.util.concurrent.RejectedExecutionException}
     * when 256 tasks are already waiting, so callers can back off instead of
     * piling up threads.
     */
    public Executor worker() {
        return worker;
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
        HttpClient c;
        synchronized (this) {
            c = client;
            client = null;
        }
        if (c != null) {
            try {
                c.shutdownNow();
            } catch (Throwable ignored) {
                // best effort at shutdown
            }
        }
        httpExecutor.shutdownNow();
    }

    private static ThreadFactory daemon(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
