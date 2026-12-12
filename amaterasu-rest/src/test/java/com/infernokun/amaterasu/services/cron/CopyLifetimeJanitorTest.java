package com.infernokun.amaterasu.services.cron;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.entity.lab.CopyActivityService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes.AutoPause;
import com.infernokun.amaterasu.services.entity.lab.LabService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.services.sessions.CopySessions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.OptionalInt;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which running copies the janitor pauses, and which it leaves alone. */
class CopyLifetimeJanitorTest {
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

    private LabTrackerService trackers;
    private LabService labService;
    private LabActionGuard guard;
    private CopyActivityService activity;
    private CopySessions sessions;
    private CopyLifetimeJanitor janitor;

    @BeforeEach
    void setUp() {
        trackers = mock(LabTrackerService.class);
        labService = mock(LabService.class);
        guard = new LabActionGuard();
        activity = mock(CopyActivityService.class);
        when(activity.lastActivity(any())).thenAnswer(call -> ((LabTracker) call.getArgument(0)).getLastActivityAt());
        when(labService.autoPause(any(), any(), anyBoolean())).thenReturn(new LabActionResult(true, null, "paused"));
        sessions = mock(CopySessions.class);
        janitor = new CopyLifetimeJanitor(trackers, labService, guard, activity, List.of(sessions), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static RemoteServer server(LabStatus status) {
        RemoteServerStats stats = new RemoteServerStats();
        stats.setStatus(status);
        RemoteServer server = RemoteServer.builder().name("pve-a").build();
        server.setRemoteServerStats(stats);
        return server;
    }

    private static Lab lab(Integer lifetime, Integer idle, Integer extend, Integer max) {
        return Lab.builder().name("Hunt").labType(LabType.VIRTUAL_MACHINE).copyLifetimeMinutes(lifetime)
                .idlePauseMinutes(idle).extendMinutes(extend).maxExtensions(max).build();
    }

    private static LabTracker copy(String id, Lab lab, LabStatus status, Instant expiresAt, Instant lastActivity) {
        LabTracker tracker = LabTracker.builder().labStarted(lab).labStatus(status).remoteServer(server(LabStatus.ACTIVE))
                .expiresAt(expiresAt).lastActivityAt(lastActivity).extensionsUsed(0).build();
        tracker.setId(id);
        return tracker;
    }

    @Test
    void anExpiredCopyPausesWithHowLongItRan() {
        LabTracker tracker = copy("t1", lab(60, null, 15, 2), LabStatus.ACTIVE, NOW.minusSeconds(1), NOW);
        assertThat(CopyLifetimeJanitor.decide(tracker, NOW, NOW, false))
                .contains(new AutoPause(CopyLifetimes.LIFETIME, "Paused after 1 h"));

        tracker.setExtensionsUsed(2);
        assertThat(CopyLifetimeJanitor.decide(tracker, NOW, NOW, false).map(AutoPause::reason)).contains("Paused after 1 h 30 m");
    }

    @Test
    void aCopyBeforeItsDeadlineKeepsRunning() {
        LabTracker tracker = copy("t1", lab(60, null, null, null), LabStatus.DEGRADED, NOW.plusSeconds(60), NOW);
        assertThat(CopyLifetimeJanitor.decide(tracker, NOW, NOW, false)).isEmpty();
    }

    @Test
    void anIdleCopyPausesAndAnActiveOneDoesNot() {
        Lab lab = lab(null, 30, null, null);
        LabTracker tracker = copy("t1", lab, LabStatus.ACTIVE, null, NOW.minus(Duration.ofMinutes(30)));
        assertThat(CopyLifetimeJanitor.decide(tracker, tracker.getLastActivityAt(), NOW, false))
                .contains(new AutoPause(CopyLifetimes.IDLE, "Paused after 30 m idle"));
        // Activity this instance saw but has not written yet counts too
        assertThat(CopyLifetimeJanitor.decide(tracker, NOW.minusSeconds(20), NOW, false)).isEmpty();
    }

    @Test
    void aCopyWithAnActionInProgressIsLeftAlone() {
        LabTracker tracker = copy("t1", lab(60, 30, null, null), LabStatus.ACTIVE, NOW.minusSeconds(1), NOW.minus(Duration.ofHours(2)));
        assertThat(CopyLifetimeJanitor.decide(tracker, tracker.getLastActivityAt(), NOW, true)).isEmpty();

        when(trackers.findAllLabTrackers()).thenReturn(List.of(tracker));
        guard.tryAcquire("t1", LabActionGuard.STARTING);
        janitor.pauseDueCopies();
        verify(labService, never()).autoPause(any(), any(), anyBoolean());
    }

    @Test
    void onlyRunningCopiesOnOnlineServersPause() {
        Lab lab = lab(60, 30, null, null);
        Instant old = NOW.minus(Duration.ofHours(2));
        for (LabStatus status : List.of(LabStatus.PAUSED, LabStatus.STOPPED, LabStatus.FAILED, LabStatus.DELETED, LabStatus.NONE)) {
            assertThat(CopyLifetimeJanitor.decide(copy("t1", lab, status, old, old), old, NOW, false)).as(status.name()).isEmpty();
        }
        LabTracker offline = copy("t2", lab, LabStatus.ACTIVE, old, old);
        offline.setRemoteServer(server(LabStatus.OFFLINE));
        assertThat(CopyLifetimeJanitor.decide(offline, old, NOW, false)).isEmpty();
        LabTracker mixed = copy("t3", lab, LabStatus.ACTIVE, old, old);
        mixed.setPeerServer(server(LabStatus.OFFLINE));
        assertThat(CopyLifetimeJanitor.decide(mixed, old, NOW, false)).isEmpty();
    }

    @Test
    void aCopyWithoutLimitsRunsUntilSomeonePausesIt() {
        Instant old = NOW.minus(Duration.ofDays(3));
        LabTracker tracker = copy("t1", lab(null, null, null, null), LabStatus.ACTIVE, old, old);
        assertThat(CopyLifetimeJanitor.decide(tracker, old, NOW, false)).isEmpty();
        // A lifetime removed from the environment no longer pauses copies that still carry a deadline
        tracker.getLabStarted().setCopyLifetimeMinutes(0);
        assertThat(CopyLifetimeJanitor.decide(tracker, old, NOW, false)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void pausesDueCopiesAndChecksAgainOnceItHoldsThem() {
        LabTracker due = copy("due", lab(60, null, 15, 1), LabStatus.ACTIVE, NOW.minusSeconds(5), NOW);
        LabTracker fine = copy("fine", lab(60, null, 15, 1), LabStatus.ACTIVE, NOW.plusSeconds(600), NOW);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(due, fine));

        janitor.pauseDueCopies();

        ArgumentCaptor<Function<LabTracker, String>> recheck = ArgumentCaptor.forClass(Function.class);
        verify(labService).autoPause(eq("due"), recheck.capture(), anyBoolean());
        verify(labService, never()).autoPause(eq("fine"), any(), anyBoolean());
        assertThat(recheck.getValue().apply(due)).isEqualTo("Paused after 1 h");
        // Extended between the sweep and the pause
        LabTracker extended = copy("due", lab(60, null, 15, 1), LabStatus.ACTIVE, NOW.plusSeconds(900), NOW);
        assertThat(recheck.getValue().apply(extended)).isNull();
    }

    @Test
    void aCopyRunningSinceBeforeActivityWasKeptStartsItsIdleClock() {
        LabTracker tracker = copy("t1", lab(null, 30, null, null), LabStatus.ACTIVE, null, null);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(tracker));

        janitor.pauseDueCopies();

        verify(activity).touch("t1");
        verify(labService, never()).autoPause(any(), any(), anyBoolean());
    }

    @Test
    void oneFailedPauseDoesNotStopTheRest() {
        LabTracker first = copy("a", lab(60, null, null, null), LabStatus.ACTIVE, NOW.minusSeconds(5), NOW);
        LabTracker second = copy("b", lab(60, null, null, null), LabStatus.ACTIVE, NOW.minusSeconds(5), NOW);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(first, second));
        when(labService.autoPause(eq("a"), any(), anyBoolean())).thenThrow(new IllegalStateException("node gone"));

        janitor.pauseDueCopies();

        verify(labService).autoPause(eq("b"), any(), anyBoolean());
    }

    @Test
    void aPauseThatKeepsFailingIsTriedLaterAndLaterAndReportedOncePerStreak() {
        Instant[] now = {NOW};
        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now[0];
            }
        };
        janitor = new CopyLifetimeJanitor(trackers, labService, guard, activity, List.of(sessions), clock);
        LabTracker stuck = copy("stuck", lab(60, null, null, null), LabStatus.ACTIVE, NOW.minusSeconds(5), NOW);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(stuck));
        when(labService.autoPause(eq("stuck"), any(), anyBoolean())).thenReturn(new LabActionResult(false, stuck, "VM 105 is locked"));

        janitor.pauseDueCopies();
        verify(labService).autoPause(eq("stuck"), any(), eq(true));

        // Not again within a minute, then after 1 and 2 more minutes, without reporting it again
        now[0] = NOW.plusSeconds(30);
        janitor.pauseDueCopies();
        verify(labService, org.mockito.Mockito.times(1)).autoPause(eq("stuck"), any(), anyBoolean());
        now[0] = NOW.plusSeconds(60);
        janitor.pauseDueCopies();
        now[0] = NOW.plusSeconds(150);
        janitor.pauseDueCopies();
        verify(labService, org.mockito.Mockito.times(2)).autoPause(eq("stuck"), any(), anyBoolean());
        now[0] = NOW.plusSeconds(180);
        janitor.pauseDueCopies();
        verify(labService, org.mockito.Mockito.times(2)).autoPause(eq("stuck"), any(), eq(false));

        // Once it pauses the streak ends; a later failure is reported again
        when(labService.autoPause(eq("stuck"), any(), anyBoolean())).thenReturn(new LabActionResult(true, stuck, "paused"));
        now[0] = NOW.plusSeconds(600);
        janitor.pauseDueCopies();
        when(labService.autoPause(eq("stuck"), any(), anyBoolean())).thenReturn(new LabActionResult(false, stuck, "VM 105 is locked"));
        now[0] = NOW.plusSeconds(601);
        janitor.pauseDueCopies();
        verify(labService, org.mockito.Mockito.times(2)).autoPause(eq("stuck"), any(), eq(true));

        assertThat(CopyLifetimeJanitor.backoff(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(CopyLifetimeJanitor.backoff(3)).isEqualTo(Duration.ofMinutes(4));
        assertThat(CopyLifetimeJanitor.backoff(40)).isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void anOpenSshSessionCountsAsActivityForAnIdlePause() {
        LabTracker idle = copy("ssh", lab(null, 30, null, null), LabStatus.ACTIVE, null, NOW.minus(Duration.ofHours(1)));
        when(trackers.findAllLabTrackers()).thenReturn(List.of(idle));
        when(sessions.supports(idle)).thenReturn(true);
        when(sessions.open(idle)).thenReturn(OptionalInt.of(1));

        janitor.pauseDueCopies();

        verify(activity).touch("ssh");
        verify(labService, never()).autoPause(any(), any(), anyBoolean());

        // Nobody logged in, or sessions that cannot be read: it pauses as before
        when(sessions.open(idle)).thenReturn(OptionalInt.of(0), OptionalInt.empty());
        janitor.pauseDueCopies();
        janitor.pauseDueCopies();
        verify(labService, org.mockito.Mockito.times(2)).autoPause(eq("ssh"), any(), anyBoolean());
    }

    @Test
    void aLifetimePauseDoesNotAskForSessions() {
        LabTracker expired = copy("old", lab(60, 30, null, null), LabStatus.ACTIVE, NOW.minusSeconds(5), NOW.minus(Duration.ofHours(1)));
        when(trackers.findAllLabTrackers()).thenReturn(List.of(expired));
        when(sessions.supports(expired)).thenReturn(true);
        when(sessions.open(expired)).thenReturn(OptionalInt.of(2));

        janitor.pauseDueCopies();

        verify(labService).autoPause(eq("old"), any(), anyBoolean());
        verify(sessions, never()).open(any());
    }

    @Test
    void aPlayerCopyPausesAfterThirtyIdleMinutesWhenItsLabSetsNone() {
        Lab lab = lab(null, null, null, null);
        LabTracker team = copy("team", lab, LabStatus.ACTIVE, null, NOW.minus(Duration.ofMinutes(31)));
        LabTracker player = copy("player", lab, LabStatus.ACTIVE, null, NOW.minus(Duration.ofMinutes(31)));
        player.setOwnerUserId("u1");
        assertThat(CopyLifetimeJanitor.decide(team, team.getLastActivityAt(), NOW, false)).isEmpty();
        assertThat(CopyLifetimeJanitor.decide(player, player.getLastActivityAt(), NOW, false))
                .contains(new AutoPause(CopyLifetimes.IDLE, "Paused after 30 m idle"));
        assertThat(player.idlePauseMinutes()).isEqualTo(CopyLifetimes.PLAYER_COPY_IDLE_MINUTES);
        // The lab's own setting wins
        lab.setIdlePauseMinutes(90);
        assertThat(CopyLifetimeJanitor.decide(player, player.getLastActivityAt(), NOW, false)).isEmpty();
    }
}
