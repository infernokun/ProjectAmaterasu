package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lab-wide Pause and Stop run here in the background, one at a time per lab: the request returns once the lab's state
 * changed, and its copies pause or stop afterwards. A newer action on the lab takes the job's place; the older job
 * notices the lab changed and stops where it is. With amaterasu.player-copies.async false (tests) a job runs before
 * the call returns. Start and Resume register too while they run. What runs is kept in memory only, cleared when it
 * ends however it ends, and each begin and end is pushed to the lab's open views.
 */
@Component
public class LabRunJobs {
    private static final Logger LOGGER = LoggerFactory.getLogger(LabRunJobs.class);

    public enum Kind { STARTING, PAUSING, RESUMING, STOPPING }

    private record Job(Kind kind, Instant stateAt) {
    }

    private final ExecutorService executor;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private ApplicationEventPublisher events;

    @Autowired
    public LabRunJobs(@Value("${amaterasu.player-copies.async:true}") boolean async, ApplicationEventPublisher events) {
        this(async);
        this.events = events;
    }

    public LabRunJobs(boolean async) {
        this.executor = async ? Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "lab-run-jobs");
            thread.setDaemon(true);
            return thread;
        }) : null;
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** Whether jobs run in the background; false in tests, where they are done when {@link #run} returns. */
    public boolean async() {
        return executor != null;
    }

    /** What the lab's copies are going through now; empty when no job runs for it. */
    public Optional<Kind> current(String roomId) {
        return Optional.ofNullable(roomId == null ? null : jobs.get(roomId)).map(Job::kind);
    }

    /** Marks the lab busy with {@code kind} until {@link #end}; the returned token ends exactly this mark. */
    public Object begin(String roomId, Kind kind, Instant stateAt) {
        Job mine = new Job(kind, stateAt);
        jobs.put(roomId, mine);
        changed(roomId);
        return mine;
    }

    public void end(String roomId, Object token) {
        if (token != null && jobs.remove(roomId, token)) {
            changed(roomId);
        }
    }

    private void changed(String roomId) {
        if (events != null) {
            events.publishEvent(new RoomActivityEvent(roomId));
        }
    }

    /** Runs the job for the lab state set at {@code stateAt}; it replaces whatever job the lab had. */
    public void run(String roomId, Kind kind, Instant stateAt, Runnable job) {
        run(roomId, begin(roomId, kind, stateAt), job);
    }

    /** Runs the job marked by {@code token} from {@link #begin}, which ends when the job does. */
    public void run(String roomId, Object token, Runnable job) {
        Object mine = token;
        Runnable body = () -> {
            try {
                job.run();
            } catch (RuntimeException e) {
                LOGGER.warn("Lab job {} on {} failed: {}", mine instanceof Job held ? held.kind() : null, roomId, e.getMessage());
            } finally {
                end(roomId, mine);
            }
        };
        if (executor == null) {
            body.run();
            return;
        }
        try {
            executor.execute(body);
        } catch (RuntimeException e) {
            end(roomId, mine);
            throw e;
        }
    }
}
