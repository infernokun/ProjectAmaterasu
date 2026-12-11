package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.websocket.AnswerSubmittedEvent;
import com.infernokun.amaterasu.websocket.LabTrackerChangedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Activity is kept as it happens and written at most once a minute per copy. */
class CopyActivityServiceTest {
    private static final Instant START = Instant.parse("2026-12-08T12:00:00Z");

    private final MutableClock clock = new MutableClock();
    private LabTrackerRepository repository;
    private ApplicationEventPublisher events;
    private LabEnvironmentService environments;
    private RoomRepository rooms;
    private UserRepository users;
    private CopyActivityService activity;

    @BeforeEach
    void setUp() {
        repository = mock(LabTrackerRepository.class);
        events = mock(ApplicationEventPublisher.class);
        environments = mock(LabEnvironmentService.class);
        rooms = mock(RoomRepository.class);
        users = mock(UserRepository.class);
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(repository.touchActivity(any(), any())).thenReturn(1);
        activity = new CopyActivityService(repository, rooms, users, environments, events, new TransactionTemplate(manager),
                new com.infernokun.amaterasu.services.entity.SideWrites(false), clock);
    }

    private static LabTracker tracker(String id, Integer idleMinutes) {
        LabTracker tracker = LabTracker.builder().labStarted(Lab.builder().name("Hunt").idlePauseMinutes(idleMinutes).build()).build();
        tracker.setId(id);
        return tracker;
    }

    @Test
    void writesAtMostOnceAMinuteButRemembersEveryTouch() {
        when(repository.findById("t1")).thenReturn(Optional.of(tracker("t1", null)));
        activity.touch("t1");
        clock.advance(Duration.ofSeconds(20));
        activity.touch("t1");
        verify(repository, times(1)).touchActivity(eq("t1"), any());
        assertThat(activity.lastActivity(tracker("t1", null))).isEqualTo(START.plusSeconds(20));

        clock.advance(Duration.ofSeconds(41));
        activity.touch("t1");
        verify(repository).touchActivity("t1", START.plusSeconds(61));
        // Nobody counts down to an idle pause in this environment
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void viewersHearTheNewTimeWhenTheEnvironmentPausesIdleCopies() {
        when(repository.findById("t1")).thenReturn(Optional.of(tracker("t1", 30)));
        activity.touch("t1");
        verify(events).publishEvent(any(LabTrackerChangedEvent.class));
    }

    @Test
    void theStoredTimeWinsWhenItIsNewer() {
        LabTracker tracker = tracker("t1", null);
        tracker.setLastActivityAt(START.plusSeconds(90));
        activity.touch("t1");
        assertThat(activity.lastActivity(tracker)).isEqualTo(START.plusSeconds(90));
        assertThat(activity.lastActivity(tracker("other", null))).isNull();
    }

    @Test
    void aFailedWriteIsNotTheCallersProblem() {
        when(repository.touchActivity(any(), any())).thenThrow(new IllegalStateException("database gone"));
        activity.touch("t1");
        assertThat(activity.lastActivity(tracker("t1", null))).isEqualTo(START);
    }

    @Test
    void anAnswerCountsForThePlayersCopy() {
        Room room = Room.builder().name("Hunt lab").build();
        User user = new User();
        when(rooms.findById("room-1")).thenReturn(Optional.of(room));
        when(users.findById("u1")).thenReturn(Optional.of(user));
        when(environments.copyFor(room, user)).thenReturn(Optional.of(tracker("t1", null)));

        activity.onAnswer(new AnswerSubmittedEvent("room-1", "u1"));

        verify(repository).touchActivity("t1", START);
    }

    private static final class MutableClock extends Clock {
        private Instant now = START;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
