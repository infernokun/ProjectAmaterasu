package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class LabRunJobsTest {
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final LabRunJobs jobs = new LabRunJobs(false, events);

    @Test
    void theLabIsBusyWhileItsJobRunsAndNotAfterEvenWhenItFails() {
        AtomicReference<Optional<LabRunJobs.Kind>> during = new AtomicReference<>();
        jobs.run("room", LabRunJobs.Kind.STOPPING, Instant.now(), () -> {
            during.set(jobs.current("room"));
            throw new IllegalStateException("node went away");
        });

        assertThat(during.get()).contains(LabRunJobs.Kind.STOPPING);
        assertThat(jobs.current("room")).isEmpty();
        // Open views hear of the start and the end
        verify(events, times(2)).publishEvent(any(RoomActivityEvent.class));
    }

    @Test
    void anOlderJobEndingLeavesTheNewerOne() {
        Object pausing = jobs.begin("room", LabRunJobs.Kind.PAUSING, Instant.now());
        Object stopping = jobs.begin("room", LabRunJobs.Kind.STOPPING, Instant.now());

        jobs.end("room", pausing);
        assertThat(jobs.current("room")).contains(LabRunJobs.Kind.STOPPING);
        jobs.end("room", stopping);
        assertThat(jobs.current("room")).isEmpty();
    }
}
