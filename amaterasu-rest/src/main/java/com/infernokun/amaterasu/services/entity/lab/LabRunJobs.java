package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabRunView.PrepareProgress;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Each lab's latest prepare run, for its progress; kept in memory, one at a time per lab. */
@Component
public class LabRunJobs {
    private static final int MAX_FAILURES = 10;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    public static final class Job {
        final int total;
        final Instant startedAt = Instant.now();
        final String by;
        final AtomicInteger ready = new AtomicInteger();
        final AtomicInteger starting = new AtomicInteger();
        final AtomicInteger waiting = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final List<String> failures = new ArrayList<>();
        volatile boolean done;
        volatile boolean cancelled;

        Job(int total, String by) {
            this.total = total;
            this.by = by;
        }

        public boolean cancelled() {
            return cancelled;
        }

        void fail(String why) {
            failed.incrementAndGet();
            synchronized (failures) {
                if (failures.size() < MAX_FAILURES) {
                    failures.add(why);
                }
            }
        }

        PrepareProgress progress() {
            List<String> copied;
            synchronized (failures) {
                copied = List.copyOf(failures);
            }
            return new PrepareProgress(total, ready.get(), starting.get(), waiting.get(), failed.get(), done, cancelled,
                    startedAt, by, copied);
        }
    }

    /** A new run, unless one is still going for the lab. */
    public Job begin(String roomId, int total, String by) {
        Job job = new Job(total, by);
        Job[] began = new Job[1];
        jobs.compute(roomId, (id, current) -> {
            if (current != null && !current.done) {
                return current;
            }
            began[0] = job;
            return job;
        });
        return began[0];
    }

    public boolean running(String roomId) {
        Job job = jobs.get(roomId);
        return job != null && !job.done;
    }

    public void cancel(String roomId) {
        Job job = jobs.get(roomId);
        if (job != null && !job.done) {
            job.cancelled = true;
        }
    }

    /** Cancels the lab's run if it is going and drops its progress, so a stopped or paused lab shows none. */
    public void forget(String roomId) {
        Job job = jobs.remove(roomId);
        if (job != null && !job.done) {
            job.cancelled = true;
        }
    }

    public PrepareProgress progress(String roomId) {
        Job job = jobs.get(roomId);
        return job == null ? null : job.progress();
    }
}
