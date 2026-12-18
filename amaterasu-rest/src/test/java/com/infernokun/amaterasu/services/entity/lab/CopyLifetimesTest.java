package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.LabStatus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Deadlines on start and resume, and how far Extend goes. */
class CopyLifetimesTest {
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

    private static LabTracker copy(Integer lifetime, Integer extend, Integer max) {
        Lab lab = Lab.builder().name("Hunt").copyLifetimeMinutes(lifetime).extendMinutes(extend).maxExtensions(max).build();
        return LabTracker.builder().labStarted(lab).labStatus(LabStatus.ACTIVE).build();
    }

    @Test
    void aStartSetsTheDeadlineAndAFreshStartGivesExtendsBack() {
        LabTracker tracker = copy(60, 15, 2);
        tracker.setAutoPauseReason("Paused after 1 h");
        tracker.setExtensionsUsed(2);

        CopyLifetimes.started(tracker, false, NOW);
        assertThat(tracker.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofHours(1)));
        assertThat(tracker.getLastActivityAt()).isEqualTo(NOW);
        assertThat(tracker.getAutoPauseReason()).isNull();
        assertThat(tracker.getExtensionsUsed()).as("a resume keeps the run's extends").isEqualTo(2);

        CopyLifetimes.started(tracker, true, NOW);
        assertThat(tracker.getExtensionsUsed()).isZero();
    }

    @Test
    void withoutALifetimeACopyHasNoDeadline() {
        LabTracker tracker = copy(null, 15, 2);
        CopyLifetimes.started(tracker, true, NOW);
        assertThat(tracker.getExpiresAt()).isNull();
        assertThat(CopyLifetimes.cannotExtend(tracker)).isEqualTo("Only a running copy with a time limit can be extended");
    }

    @Test
    void aTestCopyRunsItsEnvironmentsLifetimeOrTwoHoursAndIsNeverPausedOrExtended() {
        LabTracker tracker = copy(null, 15, 2);
        tracker.setTesterUserId("author");
        tracker.getLabStarted().setIdlePauseMinutes(10);
        CopyLifetimes.started(tracker, true, NOW);
        assertThat(tracker.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(CopyLifetimes.TEST_COPY_MINUTES)));
        assertThat(CopyLifetimes.idleMinutes(tracker)).isNull();
        assertThat(CopyLifetimes.due(tracker, NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(1)))).isEmpty();
        assertThat(CopyLifetimes.cannotExtend(tracker)).startsWith("Test copies cannot be extended");

        LabTracker timed = copy(45, null, null);
        timed.setTesterUserId("author");
        CopyLifetimes.started(timed, true, NOW);
        assertThat(timed.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(45)));
    }

    @Test
    void extendPushesTheDeadlineUpToTheLimit() {
        LabTracker tracker = copy(60, 15, 2);
        CopyLifetimes.started(tracker, true, NOW);

        assertThat(CopyLifetimes.cannotExtend(tracker)).isNull();
        CopyLifetimes.extend(tracker, NOW);
        assertThat(tracker.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(75)));
        CopyLifetimes.extend(tracker, NOW);
        assertThat(tracker.getExtensionsUsed()).isEqualTo(2);
        assertThat(CopyLifetimes.cannotExtend(tracker)).isEqualTo("This copy was already extended 2 times");
    }

    @Test
    void aDeadlineThatPassedIsExtendedFromNow() {
        LabTracker tracker = copy(60, 15, 1);
        tracker.setExpiresAt(NOW.minusSeconds(30));
        CopyLifetimes.extend(tracker, NOW);
        assertThat(tracker.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
    }

    @Test
    void extendIsOffWithoutAStepOrALimitAndForCopiesThatAreNotRunning() {
        LabTracker noStep = copy(60, null, 3);
        CopyLifetimes.started(noStep, true, NOW);
        assertThat(CopyLifetimes.cannotExtend(noStep)).isEqualTo("This environment cannot be extended");
        LabTracker noLimit = copy(60, 15, 0);
        CopyLifetimes.started(noLimit, true, NOW);
        assertThat(CopyLifetimes.cannotExtend(noLimit)).isEqualTo("This environment cannot be extended");

        LabTracker paused = copy(60, 15, 3);
        CopyLifetimes.started(paused, true, NOW);
        paused.setLabStatus(LabStatus.PAUSED);
        assertThat(CopyLifetimes.cannotExtend(paused)).isEqualTo("Only a running copy with a time limit can be extended");
    }

    @Test
    void durationsReadLikeAClock() {
        assertThat(CopyLifetimes.duration(45)).isEqualTo("45 m");
        assertThat(CopyLifetimes.duration(60)).isEqualTo("1 h");
        assertThat(CopyLifetimes.duration(90)).isEqualTo("1 h 30 m");
    }
}
