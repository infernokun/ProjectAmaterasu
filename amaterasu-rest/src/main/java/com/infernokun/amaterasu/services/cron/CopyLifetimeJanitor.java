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
import jakarta.transaction.Transactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Pauses running copies whose lifetime ran out or that sat idle too long, through the same pause as the Pause
 * button: VMs shut down and containers stop, and progress is kept. Copies with an action in progress, or on a
 * server that is offline, are left for a later run. Before an idle pause it asks the copy for open SSH sessions
 * (CopySessions); one counts as activity, so a player on their own SSH client is not paused mid-work. A lifetime
 * pause is a hard limit and does not ask.
 */
@Service
public class CopyLifetimeJanitor extends BaseService {
    private final LabTrackerService labTrackerService;
    private final LabService labService;
    private final LabActionGuard labActionGuard;
    private final CopyActivityService copyActivity;
    private final List<CopySessions> sessions;
    private final Clock clock;

    @Autowired
    public CopyLifetimeJanitor(LabTrackerService labTrackerService, LabService labService, LabActionGuard labActionGuard,
                               CopyActivityService copyActivity, List<CopySessions> sessions) {
        this(labTrackerService, labService, labActionGuard, copyActivity, sessions, Clock.systemUTC());
    }

    CopyLifetimeJanitor(LabTrackerService labTrackerService, LabService labService, LabActionGuard labActionGuard,
                        CopyActivityService copyActivity, List<CopySessions> sessions, Clock clock) {
        this.labTrackerService = labTrackerService;
        this.labService = labService;
        this.labActionGuard = labActionGuard;
        this.copyActivity = copyActivity;
        this.sessions = sessions;
        this.clock = clock;
    }

    // No surrounding transaction: pausing calls Proxmox and the agent, and one failure must not roll back the rest
    @Scheduled(cron = "30 * * * * *")
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void pauseDueCopies() {
        for (LabTracker tracker : labTrackerService.findAllLabTrackers()) {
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
            try {
                labService.autoPause(tracker.getId(), stored -> decide(stored, copyActivity.lastActivity(stored),
                        clock.instant(), false).map(AutoPause::reason).orElse(null));
            } catch (RuntimeException e) {
                LOGGER.warn("Could not pause lab tracker {} automatically: {}", tracker.getId(), e.getMessage());
            }
        }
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
