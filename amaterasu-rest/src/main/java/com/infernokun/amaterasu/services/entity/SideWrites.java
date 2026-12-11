package com.infernokun.amaterasu.services.entity;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Writes that go alongside an action (audit rows, copy activity, notifications) and must never need a second
 * database connection while the action's transaction holds one. They run on a small pool of their own, each in its
 * own transaction, so a burst of requests can never hold every connection while waiting for another. With
 * {@code amaterasu.side-writes.async} false (tests) they run on the calling thread instead.
 */
@Component
public class SideWrites {
    private static final Logger LOGGER = LoggerFactory.getLogger(SideWrites.class);
    static final int THREADS = 2;
    static final int QUEUE = 10_000;

    private final ThreadPoolExecutor pool;

    public SideWrites(@Value("${amaterasu.side-writes.async:true}") boolean async) {
        if (!async) {
            this.pool = null;
            return;
        }
        AtomicInteger count = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(THREADS, THREADS, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(QUEUE),
                runnable -> {
                    Thread thread = new Thread(runnable, "side-writes-" + count.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Queues {@code work} on the pool; on the calling thread when there is no pool. */
    public void submit(String what, Runnable work) {
        if (pool == null) {
            run(what, work);
            return;
        }
        try {
            pool.execute(() -> run(what, work));
        } catch (RejectedExecutionException e) {
            LOGGER.warn("Dropped {}: {} writes are already waiting", what, QUEUE);
        }
    }

    private static void run(String what, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            LOGGER.warn("Could not {}", what, e);
        }
    }

    /** Lets queued writes finish when the app stops. */
    @PreDestroy
    void stop() throws InterruptedException {
        if (pool != null) {
            pool.shutdown();
            if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
                LOGGER.warn("{} side writes were still waiting at shutdown", pool.getQueue().size());
            }
        }
    }
}
