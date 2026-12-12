package com.infernokun.amaterasu.services.entity.lab;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Background starts of copies. Player starts (arrivals and the waiting line) take turns lab by lab, so one lab's rush
 * never holds up another's, and at most amaterasu.player-copies.launch-threads run at once. Lab work (the shared copy
 * at lab Start, copies released when players move) has its own amaterasu.player-copies.lab-threads, so it never waits
 * behind player starts. A start whose server is known waits for a place on it ({@link ServerStarts}) without holding
 * a thread. With amaterasu.player-copies.async false (tests) everything runs before the call returns.
 */
@Component
public class CopyLaunches {
    private static final Logger LOGGER = LoggerFactory.getLogger(CopyLaunches.class);
    static final int DEFAULT_THREADS = 8;
    static final int DEFAULT_LAB_THREADS = 4;

    private final boolean async;
    private final int playerThreads;
    private final int labThreads;
    private final ServerStarts servers;
    private final ExecutorService workers;
    /** Player starts by lab (one entry per environment), in turn order: the lab served last goes to the back. */
    private final LinkedHashMap<String, Deque<Task>> players = new LinkedHashMap<>();
    private final Deque<Task> labWork = new ArrayDeque<>();
    private int playersRunning;
    private int labRunning;
    private volatile boolean stopped;

    private record Task(String labKey, String serverId, Runnable job, boolean lab) {
    }

    public CopyLaunches(boolean async) {
        this(async, DEFAULT_THREADS);
    }

    public CopyLaunches(boolean async, int threads) {
        this(async, threads, DEFAULT_LAB_THREADS, new ServerStarts());
    }

    @Autowired
    public CopyLaunches(@Value("${amaterasu.player-copies.async:true}") boolean async,
                        @Value("${amaterasu.player-copies.launch-threads:" + DEFAULT_THREADS + "}") int threads,
                        @Value("${amaterasu.player-copies.lab-threads:" + DEFAULT_LAB_THREADS + "}") int labThreads,
                        ServerStarts servers) {
        this.async = async;
        this.playerThreads = Math.max(1, threads);
        this.labThreads = Math.max(1, labThreads);
        this.servers = servers;
        this.workers = async ? Executors.newCachedThreadPool(daemon("copy-launches")) : null;
        if (async) {
            servers.whenFree(this::dispatch);
        }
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
        stopped = true;
        if (workers != null) {
            workers.shutdownNow();
        }
    }

    public boolean async() {
        return async;
    }

    /** A player start with no lab or server named: it takes its turn with the others. */
    public void run(Runnable job) {
        run(null, null, job);
    }

    /**
     * A player start for the lab {@code labKey} (its environment), on {@code serverId} when known. In the
     * background; in tests before returning, on the calling thread.
     */
    public void run(String labKey, String serverId, Runnable job) {
        if (!async) {
            job.run();
            return;
        }
        Task task = new Task(labKey != null ? labKey : "", serverId, job, false);
        synchronized (players) {
            players.computeIfAbsent(task.labKey(), key -> new ArrayDeque<>()).add(task);
        }
        dispatch();
    }

    /** Lab work, ahead of player starts. In tests on its own thread, waited for (listeners run in a finished transaction). */
    public void submit(Runnable job) {
        if (!async) {
            Thread thread = new Thread(() -> guarded(job), "copy-launches");
            thread.start();
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        synchronized (players) {
            labWork.add(new Task(null, null, job, true));
        }
        dispatch();
    }

    /** Starts whatever may run now: lab work first, then one player start per lab in turn. */
    private void dispatch() {
        if (stopped) {
            return;
        }
        List<Task> ready = new ArrayList<>();
        synchronized (players) {
            for (Iterator<Task> it = labWork.iterator(); it.hasNext() && labRunning < labThreads; ) {
                Task task = it.next();
                if (servers.tryTake(task.serverId())) {
                    it.remove();
                    labRunning++;
                    ready.add(task);
                }
            }
            boolean progressed = true;
            while (progressed && playersRunning < playerThreads) {
                progressed = false;
                for (String key : List.copyOf(players.keySet())) {
                    if (playersRunning >= playerThreads) {
                        break;
                    }
                    Deque<Task> queue = players.get(key);
                    Task task = next(queue);
                    if (task == null) {
                        continue;
                    }
                    queue.remove(task);
                    // This lab had its turn: to the back, kept even when empty so its next start waits its turn too
                    players.remove(key);
                    players.put(key, queue);
                    playersRunning++;
                    ready.add(task);
                    progressed = true;
                }
            }
        }
        ready.forEach(this::launch);
    }

    /** The lab's first start whose server has a place free, taken for it. */
    private Task next(Deque<Task> queue) {
        for (Task task : queue) {
            if (servers.tryTake(task.serverId())) {
                return task;
            }
        }
        return null;
    }

    private void launch(Task task) {
        try {
            workers.execute(() -> {
                try {
                    servers.holding(task.serverId(), () -> guarded(task.job()));
                } finally {
                    finished(task);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.warn("Could not launch a copy job: {}", e.getMessage());
            finished(task);
        }
    }

    private void finished(Task task) {
        synchronized (players) {
            if (task.lab()) {
                labRunning--;
            } else {
                playersRunning--;
            }
        }
        // Giving the place back dispatches again; without a server, so does this
        if (task.serverId() != null) {
            servers.giveBack(task.serverId());
        } else {
            dispatch();
        }
    }

    private static void guarded(Runnable job) {
        try {
            job.run();
        } catch (RuntimeException e) {
            LOGGER.warn("Copy job failed: {}", e.getMessage());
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
