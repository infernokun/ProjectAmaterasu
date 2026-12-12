package com.infernokun.amaterasu.services.cron;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.entity.lab.CopyActivityService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes.AutoPause;
import com.infernokun.amaterasu.services.entity.lab.LabService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.services.sessions.CopySessions;
import com.infernokun.amaterasu.models.LabActionResult;
import jakarta.annotation.PreDestroy;
import jakarta.transaction.Transactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Pauses running copies whose lifetime ran out or that sat idle too long, through the same pause as the Pause
 * button: VMs shut down and containers stop, and progress is kept. Copies with an action in progress, or on a
 * server that is offline, are left for a later run. Before an idle pause it asks the copy for open SSH sessions
 * (CopySessions); one counts as activity, so a player on their own SSH client is not paused mid-work. A lifetime
 * pause is a hard limit and does not ask. Pauses run on a small pool of their own, so a slow one never holds up other
 * scheduled work. A copy whose pause failed and that still runs is tried again later and later (1, 2, 4 ... up to 30
 * minutes), and only the first failure in a row is audited, which is what notifies its team and staff.
 */
@Service
public class CopyLifetimeJanitor extends BaseService {
    private final LabTrackerService labTrackerService;
    private final LabService labService;
    private final LabActionGuard labActionGuard;
    private final CopyActivityService copyActivity;
    private final List<CopySessions> sessions;
    private final Clock clock;
    /** Null: pauses run on the scheduler's thread (tests). */
    private final ExecutorService pauses;
    /** Copies being paused now, so the next run does not queue them again. */
    private final Set<String> pausing = ConcurrentHashMap.newKeySet();
    /** Copies whose last pauses failed while they kept running: how many in a row, and when to try again. */
    private final Map<String, Streak> failed = new ConcurrentHashMap<>();
    static final Duration FIRST_RETRY = Duration.ofMinutes(1);
    static final Duration LAST_RETRY = Duration.ofMinutes(30);

    record Streak(int failures, Instant retryAt) {
    }

    @Autowired
    public CopyLifetimeJanitor(LabTrackerService labTrackerService, LabService labService, LabActionGuard labActionGuard,
                               CopyActivityService copyActivity, List<CopySessions> sessions,
                               @Value("${amaterasu.player-copies.async:true}") boolean async) {
        this(labTrackerService, labService, labActionGuard, copyActivity, sessions, Clock.systemUTC(), async ? pool() : null);
    }

    CopyLifetimeJanitor(LabTrackerService labTrackerService, LabService labService, LabActionGuard labActionGuard,
                        CopyActivityService copyActivity, List<CopySessions> sessions, Clock clock) {
        this(labTrackerService, labService, labActionGuard, copyActivity, sessions, clock, null);
    }

    CopyLifetimeJanitor(LabTrackerService labTrackerService, LabService labService, LabActionGuard labActionGuard,
                        CopyActivityService copyActivity, List<CopySessions> sessions, Clock clock, ExecutorService pauses) {
        this.labTrackerService = labTrackerService;
        this.labService = labService;
        this.labActionGuard = labActionGuard;
        this.copyActivity = copyActivity;
        this.sessions = sessions;
        this.clock = clock;
        this.pauses = pauses;
    }

    private static ExecutorService pool() {
        return new ThreadPoolExecutor(4, 4, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(500), runnable -> {
            Thread thread = new Thread(runnable, "copy-auto-pause");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void stop() {
        if (pauses != null) {
            pauses.shutdownNow();
        }
    }

    // No surrounding transaction: pausing calls Proxmox and the agent, and one failure must not roll back the rest
    @Scheduled(cron = "30 * * * * *")
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void pauseDueCopies() {
        List<LabTracker> all = labTrackerService.findAllLabTrackers();
        Set<String> running = new HashSet<>();
        all.stream().filter(CopyLifetimes::running).forEach(tracker -> running.add(tracker.getId()));
        failed.keySet().retainAll(running);
        for (LabTracker tracker : all) {
            Instant lastActivity = copyActivity.lastActivity(tracker);
            if (lastActivity == null && CopyLifetimes.running(tracker) && idleLimited(tracker)) {
                // Running since before activity was kept: its idle clock starts now
                copyActivity.touch(tracker.getId());
                continue;
            }
            Optional<AutoPause> due = decide(tracker, lastActivity, clock.instant(), labActionGuard.isBusy(tracker.getId()));
            if (due.isEmpty()) {
                continue;
            }
            if (CopyLifetimes.IDLE.equals(due.get().kind()) && sshOpen(tracker)) {
                copyActivity.touch(tracker.getId());
                continue;
            }
            Streak streak = failed.get(tracker.getId());
            if (streak != null && clock.instant().isBefore(streak.retryAt())) {
                continue;
            }
            if (!pausing.add(tracker.getId())) {
                continue;
            }
            Runnable pause = () -> {
                try {
                    pause(tracker.getId(), streak);
                } finally {
                    pausing.remove(tracker.getId());
                }
            };
            if (pauses == null) {
                pause.run();
                continue;
            }
            try {
                pauses.execute(pause);
            } catch (RejectedExecutionException e) {
                pausing.remove(tracker.getId());
                LOGGER.warn("Too many automatic pauses waiting; lab tracker {} waits for the next run", tracker.getId());
            }
        }
    }

    private void pause(String trackerId, Streak streak) {
        LabActionResult result;
        try {
            result = labService.autoPause(trackerId, stored -> decide(stored, copyActivity.lastActivity(stored),
                    clock.instant(), false).map(AutoPause::reason).orElse(null), streak == null);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not pause lab tracker {} automatically: {}", trackerId, e.getMessage());
            failedAgain(trackerId, streak);
            return;
        }
        if (result == null || LabService.BUSY.equals(result.getOutput())) {
            return;
        }
        LabTracker after = result.getLabTracker();
        if (!result.isSuccessful() && after != null && CopyLifetimes.running(after)
                && !LabService.NOTHING_TO_PAUSE.equals(result.getOutput())) {
            failedAgain(trackerId, streak);
        } else {
            failed.remove(trackerId);
        }
    }

    private void failedAgain(String trackerId, Streak streak) {
        int failures = streak == null ? 1 : streak.failures() + 1;
        failed.put(trackerId, new Streak(failures, clock.instant().plus(backoff(failures))));
    }

    /** 1, 2, 4 ... minutes after the {@code failures}th failure in a row, never more than 30. */
    static Duration backoff(int failures) {
        int doublings = Math.min(Math.max(0, failures - 1), 10);
        Duration wait = FIRST_RETRY.multipliedBy(1L << doublings);
        return wait.compareTo(LAST_RETRY) > 0 ? LAST_RETRY : wait;
    }

    /** Why the copy pauses now, or empty: never while an action runs on it or one of its servers is offline. */
    static Optional<AutoPause> decide(LabTracker tracker, Instant lastActivity, Instant now, boolean busy) {
        if (busy || tracker.getLabStatus() == LabStatus.DELETED || !online(tracker.getRemoteServer())
                || tracker.getPeerServer() != null && !online(tracker.getPeerServer())) {
            return Optional.empty();
        }
        return CopyLifetimes.due(tracker, lastActivity, now);
    }

    /** Someone is logged in over SSH now; a copy that cannot tell counts as nobody. */
    private boolean sshOpen(LabTracker tracker) {
        for (CopySessions backend : sessions) {
            if (backend.supports(tracker) && backend.open(tracker).orElse(0) > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean idleLimited(LabTracker tracker) {
        return tracker.getLabStarted() != null && CopyLifetimes.idleMinutes(tracker) != null;
    }

    private static boolean online(RemoteServer server) {
        return server != null && server.getRemoteServerStats() != null
                && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE;
    }
}
