package com.infernokun.amaterasu.services.metrics;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsStateTest {

    @Test
    void aCopysStateTakesTheActionUnderWayFirstThenItsStatus() {
        assertThat(StateMetrics.copyState(LabStatus.PAUSED, null, LabActionGuard.RESUMING, List.of())).isEqualTo("STARTING");
        assertThat(StateMetrics.copyState(LabStatus.FAILED, Instant.now(), null, List.of())).isEqualTo("STARTING");
        assertThat(StateMetrics.copyState(LabStatus.ACTIVE, null, LabActionGuard.PAUSING, List.of())).isEqualTo("PAUSING");
        assertThat(StateMetrics.copyState(LabStatus.ACTIVE, null, LabActionGuard.REMOVING, List.of())).isEqualTo("STOPPING");
        assertThat(StateMetrics.copyState(LabStatus.ACTIVE, null, null, List.of())).isEqualTo("RUNNING");
        assertThat(StateMetrics.copyState(LabStatus.ACTIVE_FAILED, null, null, List.of())).isEqualTo("DEGRADED");
        assertThat(StateMetrics.copyState(LabStatus.PAUSED, null, null, List.of())).isEqualTo("PAUSED");
        assertThat(StateMetrics.copyState(LabStatus.FAILED, null, null, List.of())).isEqualTo("FAILED");
        assertThat(StateMetrics.copyState(LabStatus.STOPPED, null, null, List.of())).isEqualTo("STOPPED");
        assertThat(StateMetrics.copyState(null, null, null, List.of())).isEqualTo("STOPPED");
    }

    @Test
    void aVmCopyIsStartingUntilItsGuestAgentAnswers() {
        ProxmoxVM booting = ProxmoxVM.builder().vmid(101).status("running").guestAgent(true).ready(false).build();
        assertThat(StateMetrics.copyState(LabStatus.ACTIVE, null, null, List.of(booting))).isEqualTo("STARTING");
        booting.setReady(true);
        assertThat(StateMetrics.copyState(LabStatus.ACTIVE, null, null, List.of(booting))).isEqualTo("RUNNING");
    }

    @Test
    void anAccountCountsAsActiveForFiveMinutesAfterItsLastRequest() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        PlayerActivity activity = new PlayerActivity(clock);
        activity.seen("a", "MEMBER");
        activity.seen("b", "MEMBER");
        activity.seen("c", "ADMIN");
        clock.now = clock.now.plus(Duration.ofMinutes(4));
        activity.seen("a", "MEMBER");
        assertThat(activity.activeByRole()).isEqualTo(Map.of("MEMBER", 2L, "ADMIN", 1L));
        clock.now = clock.now.plus(Duration.ofMinutes(2));
        assertThat(activity.activeByRole()).isEqualTo(Map.of("MEMBER", 1L));
    }

    @Test
    void startResultsNameWhatTheCopyEndedAs() {
        assertThat(AmaterasuMetrics.startResult(LabStatus.ACTIVE)).isEqualTo("ready");
        assertThat(AmaterasuMetrics.startResult(LabStatus.DEGRADED)).isEqualTo("degraded");
        assertThat(AmaterasuMetrics.startResult(LabStatus.FAILED)).isEqualTo("failed");
    }

    static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
