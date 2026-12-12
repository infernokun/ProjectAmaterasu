package com.infernokun.amaterasu.services.entity.lab;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * At most amaterasu.player-copies.starts-per-server copy starts run on one server at once, whichever path they come
 * from (a player's arrival, the waiting line, the shared copy, a staff action), so a rush never floods a node. A start
 * that waits here (a staff action on a request thread) goes before queued launches when a place frees up.
 */
@Component
public class ServerStarts {
    static final int DEFAULT_PER_SERVER = 4;

    private final int perServer;
    private final Map<String, Integer> running = new HashMap<>();
    private final Map<String, Integer> waiting = new HashMap<>();
    /** Servers a launch thread was given a place on before its start began. */
    private final ThreadLocal<Set<String>> given = ThreadLocal.withInitial(HashSet::new);
    private final List<Runnable> onFree = new CopyOnWriteArrayList<>();

    public ServerStarts() {
        this(DEFAULT_PER_SERVER);
    }

    @Autowired
    public ServerStarts(@Value("${amaterasu.player-copies.starts-per-server:" + DEFAULT_PER_SERVER + "}") int perServer) {
        this.perServer = Math.max(1, perServer);
    }

    /** Called each time a place frees up. */
    void whenFree(Runnable listener) {
        onFree.add(listener);
    }

    /** Takes a place on the server if one is free and nobody waits for it; null server ids always get one. */
    synchronized boolean tryTake(String serverId) {
        if (serverId == null) {
            return true;
        }
        if (waiting.getOrDefault(serverId, 0) > 0 || running.getOrDefault(serverId, 0) >= perServer) {
            return false;
        }
        running.merge(serverId, 1, Integer::sum);
        return true;
    }

    /** Gives back a place taken with {@link #tryTake}. */
    void giveBack(String serverId) {
        if (serverId == null) {
            return;
        }
        synchronized (this) {
            running.computeIfPresent(serverId, (id, count) -> count <= 1 ? null : count - 1);
            notifyAll();
        }
        onFree.forEach(Runnable::run);
    }

    /** Marks the calling thread as holding the place taken for it, while {@code job} runs. */
    void holding(String serverId, Runnable job) {
        boolean added = serverId != null && given.get().add(serverId);
        try {
            job.run();
        } finally {
            if (added) {
                given.get().remove(serverId);
            }
        }
    }

    /** Runs the start with a place on the server: the one its launch was given, or the next free one. */
    public <T> T around(String serverId, Supplier<T> start) {
        if (serverId == null || given.get().contains(serverId)) {
            return start.get();
        }
        take(serverId);
        given.get().add(serverId);
        try {
            return start.get();
        } finally {
            given.get().remove(serverId);
            giveBack(serverId);
        }
    }

    private synchronized void take(String serverId) {
        waiting.merge(serverId, 1, Integer::sum);
        boolean interrupted = false;
        try {
            while (running.getOrDefault(serverId, 0) >= perServer) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            running.merge(serverId, 1, Integer::sum);
        } finally {
            waiting.computeIfPresent(serverId, (id, count) -> count <= 1 ? null : count - 1);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    synchronized int running(String serverId) {
        return running.getOrDefault(serverId, 0);
    }
}
