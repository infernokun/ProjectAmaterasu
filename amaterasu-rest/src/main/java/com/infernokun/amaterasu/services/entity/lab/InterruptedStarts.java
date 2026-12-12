package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.services.entity.AuditService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * A start or resume cut off by a restart may have left VMs, bridges or containers behind. On boot each such copy
 * becomes FAILED where it was starting, so it shows as failed and Stop removes what is there. Only starts that began
 * before this boot count: requests and schedules may already run when this does.
 */
@Component
@Order(10)
@RequiredArgsConstructor
public class InterruptedStarts implements ApplicationRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(InterruptedStarts.class);
    public static final String INTERRUPTED = "Start interrupted by a restart";

    private final LabTrackerService labTrackerService;
    private final AuditService auditService;
    private final LabActionGuard labActionGuard;
    /** Before the web server or the schedules start, so before any start of this run. */
    private final Instant bootedAt = Instant.now();

    @Override
    public void run(ApplicationArguments args) {
        failInterrupted();
    }

    /** Marks every copy left mid-start FAILED; returns how many. */
    public int failInterrupted() {
        int failed = 0;
        for (LabTracker tracker : labTrackerService.findAllLabTrackers()) {
            if (tracker.getStartingSince() == null || tracker.getLabStatus() == LabStatus.DELETED
                    || !tracker.getStartingSince().isBefore(bootedAt) || labActionGuard.isBusy(tracker.getId())) {
                continue;
            }
            try {
                tracker.setStartingSince(null);
                tracker.setLabStatus(LabStatus.FAILED);
                LabTracker saved = labTrackerService.updateLabTracker(tracker);
                String server = saved.getRemoteServer() != null ? " on " + saved.getRemoteServer().getName() : "";
                auditService.recordAs(null, AuditService.SYSTEM, "LAB_ACTION_FAILED", "LAB_TRACKER", saved.getId(),
                        saved.getLabStarted() != null ? saved.getLabStarted().getName() : null,
                        saved.getLabOwner() != null ? saved.getLabOwner().getId() : null,
                        INTERRUPTED + server + ". Stop the copy to remove anything it left there.");
                failed++;
            } catch (RuntimeException e) {
                LOGGER.warn("Could not mark interrupted lab tracker {} failed: {}", tracker.getId(), e.getMessage());
            }
        }
        if (failed > 0) {
            LOGGER.warn("{} lab {} cut off by a restart; marked FAILED", failed, failed == 1 ? "copy was" : "copies were");
        }
        return failed;
    }
}
