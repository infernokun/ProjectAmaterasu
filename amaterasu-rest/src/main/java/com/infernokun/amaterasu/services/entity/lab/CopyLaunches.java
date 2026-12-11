package com.infernokun.amaterasu.services.entity.lab;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Background work for copies: starts on arrival, lab-wide jobs and batches. At most
 * amaterasu.player-copies.launch-threads run at once; the rest wait their turn. With
 * amaterasu.player-copies.async false (tests) everything runs before the call returns.
 */
@Component
public class CopyLaunches {
    private static final Logger LOGGER = LoggerFactory.getLogger(CopyLaunches.class);
    static final int DEFAULT_THREADS = 8;
    private final ExecutorService executor;

    public CopyLaunches(boolean async) {
        this(async, DEFAULT_THREADS);
    }

    @Autowired
    public CopyLaunches(@Value("${amaterasu.player-copies.async:true}") boolean async,
                        @Value("${amaterasu.player-copies.launch-threads:" + DEFAULT_THREADS + "}") int threads) {
        this.executor = async ? bounded(Math.max(1, threads)) : null;
    }

    private static ExecutorService bounded(int threads) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), daemon("copy-launches"));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    public boolean async() {
        return executor != null;
    }

    /** Runs the job in the background; in tests before returning, on the calling thread. */
    public void run(Runnable job) {
        if (executor != null) {
            submit(job);
            return;
        }
        job.run();
    }

    /** Runs the job in the background; in tests on its own thread, waited for (listeners run in a finished transaction). */
    public void submit(Runnable job) {
        Runnable guarded = () -> {
            try {
                job.run();
            } catch (RuntimeException e) {
                LOGGER.warn("Copy job failed: {}", e.getMessage());
            }
        };
        if (executor != null) {
            executor.execute(guarded);
            return;
        }
        Thread thread = new Thread(guarded, "copy-launches");
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs {@code task} for every item, at most {@code concurrency} at once, and returns when all are done. */
    public static <T> void batch(List<T> items, int concurrency, Consumer<T> task) {
        if (items.isEmpty()) {
            return;
        }
        int threads = Math.max(1, Math.min(concurrency, items.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads, daemon("copy-batch"));
        AtomicInteger next = new AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    int index;
                    while ((index = next.getAndIncrement()) < items.size()) {
                        try {
                            task.accept(items.get(index));
                        } catch (RuntimeException e) {
                            LOGGER.warn("Copy batch item failed: {}", e.getMessage());
                        }
                    }
                });
            }
        } finally {
            pool.shutdown();
        }
        try {
            while (!pool.awaitTermination(1, TimeUnit.MINUTES)) {
                LOGGER.debug("Still waiting for a copy batch");
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
