package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.LabStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * When a running copy pauses on its own: its lab's copyLifetimeMinutes after it starts or resumes, pushed back by
 * Extend, or idlePauseMinutes after anyone last worked in it. Labs without them run until someone pauses them,
 * except a player's own copy, which pauses after {@link #PLAYER_COPY_IDLE_MINUTES} idle when its lab sets none.
 */
public final class CopyLifetimes {
    public static final Set<LabStatus> RUNNING = Set.of(LabStatus.ACTIVE, LabStatus.DEGRADED, LabStatus.ACTIVE_FAILED,
            LabStatus.FAILED_ACTIVE);
    public static final String LIFETIME = "LIFETIME";
    public static final String IDLE = "IDLE";
    /** Idle pause for per-player copies of an environment without its own. */
    public static final int PLAYER_COPY_IDLE_MINUTES = 30;
    /** How long an author's test copy runs when its environment sets no copy lifetime. */
    public static final int TEST_COPY_MINUTES = 120;

    private CopyLifetimes() {
    }

    /** Why a copy pauses: LIFETIME or IDLE, and the reason players see. */
    public record AutoPause(String kind, String reason) {
    }

    /** A copy that just started or resumed: a new deadline and activity; a fresh one also gets its extends back. */
    public static void started(LabTracker tracker, boolean fresh, Instant now) {
        Integer lifetime = tracker.isTestCopy() ? Integer.valueOf(testMinutes(tracker)) : positive(lab(tracker).getCopyLifetimeMinutes());
        tracker.setExpiresAt(lifetime == null ? null : now.plus(Duration.ofMinutes(lifetime)));
        tracker.setLastActivityAt(now);
        tracker.setAutoPauseReason(null);
        if (fresh || tracker.getExtensionsUsed() == null) {
            tracker.setExtensionsUsed(0);
        }
    }

    /** A copy that is no longer running has no deadline. */
    public static void stopped(LabTracker tracker, String autoPauseReason) {
        tracker.setExpiresAt(null);
        tracker.setAutoPauseReason(autoPauseReason);
    }

    public static boolean running(LabTracker tracker) {
        return tracker.getLabStatus() != null && RUNNING.contains(tracker.getLabStatus());
    }

    /** A test copy's lifetime in minutes: its environment's copy lifetime, else {@link #TEST_COPY_MINUTES}. */
    public static int testMinutes(LabTracker tracker) {
        Integer set = positive(lab(tracker).getCopyLifetimeMinutes());
        return set != null ? set : TEST_COPY_MINUTES;
    }

    /** Why a running copy should pause now, or empty. {@code lastActivity} may be newer than the stored one. */
    public static Optional<AutoPause> due(LabTracker tracker, Instant lastActivity, Instant now) {
        // Test copies are stopped, never paused, by LabTestService
        if (!running(tracker) || tracker.getLabStarted() == null || tracker.isTestCopy()) {
            return Optional.empty();
        }
        Lab lab = tracker.getLabStarted();
        Integer lifetime = positive(lab.getCopyLifetimeMinutes());
        if (lifetime != null && tracker.getExpiresAt() != null && !now.isBefore(tracker.getExpiresAt())) {
            int ran = lifetime + used(tracker) * zeroIfNull(positive(lab.getExtendMinutes()));
            return Optional.of(new AutoPause(LIFETIME, "Paused after " + duration(ran)));
        }
        Integer idle = idleMinutes(tracker);
        if (idle != null && lastActivity != null && !now.isBefore(lastActivity.plus(Duration.ofMinutes(idle)))) {
            return Optional.of(new AutoPause(IDLE, "Paused after " + duration(idle) + " idle"));
        }
        return Optional.empty();
    }

    /** The copy's idle pause in minutes, or null when it never pauses for being idle. */
    public static Integer idleMinutes(LabTracker tracker) {
        if (tracker.isTestCopy()) {
            return null;
        }
        Integer set = positive(lab(tracker).getIdlePauseMinutes());
        return set != null ? set : tracker.isPlayerCopy() ? PLAYER_COPY_IDLE_MINUTES : null;
    }

    /** Why Extend is not available for the copy now, or null when it is. */
    public static String cannotExtend(LabTracker tracker) {
        if (tracker.isTestCopy()) {
            return "Test copies cannot be extended. Start a new one when it ends";
        }
        Lab lab = lab(tracker);
        Integer step = positive(lab.getExtendMinutes());
        Integer max = positive(lab.getMaxExtensions());
        if (step == null || max == null) {
            return "This environment cannot be extended";
        }
        if (!running(tracker) || tracker.getExpiresAt() == null) {
            return "Only a running copy with a time limit can be extended";
        }
        if (used(tracker) >= max) {
            return "This copy was already extended " + max + (max == 1 ? " time" : " times");
        }
        return null;
    }

    /** Pushes the deadline back one step, from now if it already passed. */
    public static void extend(LabTracker tracker, Instant now) {
        Instant from = tracker.getExpiresAt().isAfter(now) ? tracker.getExpiresAt() : now;
        tracker.setExpiresAt(from.plus(Duration.ofMinutes(positive(lab(tracker).getExtendMinutes()))));
        tracker.setExtensionsUsed(used(tracker) + 1);
    }

    /** "45 m", "1 h", "1 h 30 m". */
    public static String duration(int minutes) {
        int hours = minutes / 60;
        int rest = minutes % 60;
        if (hours == 0) {
            return rest + " m";
        }
        return rest == 0 ? hours + " h" : hours + " h " + rest + " m";
    }

    /** Null for anything below 1, which means off. */
    public static Integer positive(Integer value) {
        return value == null || value < 1 ? null : value;
    }

    private static int used(LabTracker tracker) {
        return tracker.getExtensionsUsed() == null ? 0 : tracker.getExtensionsUsed();
    }

    private static int zeroIfNull(Integer value) {
        return value == null ? 0 : value;
    }

    private static Lab lab(LabTracker tracker) {
        return tracker.getLabStarted() != null ? tracker.getLabStarted() : new Lab();
    }
}
