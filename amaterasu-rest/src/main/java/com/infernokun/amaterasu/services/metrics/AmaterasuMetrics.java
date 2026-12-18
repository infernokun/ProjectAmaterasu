package com.infernokun.amaterasu.services.metrics;

import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;

/**
 * Counters and timers for what happens during an event, scraped from the management port as amaterasu_*. Labels are
 * lab, environment and server names only: never a user, an address or an answer.
 */
@Component
public class AmaterasuMetrics {
    public static final String CORRECT = "correct";
    public static final String INCORRECT = "incorrect";
    public static final String RATE_LIMITED = "rate_limited";

    /** From a resume in seconds to a cold Proxmox clone in tens of minutes. */
    private static final Duration[] START_BUCKETS = {
            Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofSeconds(30),
            Duration.ofSeconds(45), Duration.ofMinutes(1), Duration.ofSeconds(90), Duration.ofMinutes(2),
            Duration.ofMinutes(3), Duration.ofMinutes(5), Duration.ofMinutes(10), Duration.ofMinutes(15),
            Duration.ofMinutes(30)};

    private final MeterRegistry registry;

    @Autowired
    public AmaterasuMetrics(MeterRegistry registry, @Value("${app.version:unknown}") String version,
                            @Value("${GIT_SHA:unknown}") String commit) {
        this.registry = registry;
        Gauge.builder("amaterasu.build.info", () -> 1)
                .description("The running build")
                .tags("version", orUnknown(version), "commit", orUnknown(commit))
                .register(registry);
    }

    /** Records to a registry of its own, for tests that build services by hand. */
    public static AmaterasuMetrics detached() {
        return new AmaterasuMetrics(new SimpleMeterRegistry(), "test", "test");
    }

    /** A player's answer, counted once its transaction commits, so a retried or refused one counts once or not at all. */
    public void answer(Room room, boolean correct) {
        String lab = name(room);
        afterCommit(() -> answers(lab, correct ? CORRECT : INCORRECT, false).increment());
    }

    /** An answer the lab's per-minute limit turned away. */
    public void rateLimited(Room room) {
        answers(name(room), RATE_LIMITED, false).increment();
    }

    /** An author's answer in a test copy (Try it): never scored, kept apart from players' by the test label. */
    public void testAnswer(Room room, boolean correct) {
        answers(name(room), correct ? CORRECT : INCORRECT, true).increment();
    }

    /**
     * A copy's start or resume, from the moment it was marked starting to the server's answer. {@code status} is what
     * the copy ended as: ACTIVE (ready), DEGRADED (up with a service down) or anything else (failed).
     */
    public void labStart(Lab environment, RemoteServer server, LabStatus status, boolean fresh, boolean test,
                         Instant since) {
        if (since == null) {
            return;
        }
        Duration took = Duration.between(since, Instant.now());
        Timer.builder("amaterasu.lab.start")
                .description("Time from a copy start to its server's answer")
                .tags("environment", environment != null ? orEmpty(environment.getName()) : "",
                        "server", server != null ? orEmpty(server.getName()) : "",
                        "result", startResult(status),
                        "kind", fresh ? "fresh" : "resume",
                        "test", Boolean.toString(test))
                .serviceLevelObjectives(START_BUCKETS)
                .register(registry)
                .record(took.isNegative() ? Duration.ZERO : took);
    }

    static String startResult(LabStatus status) {
        if (status == LabStatus.ACTIVE) {
            return "ready";
        }
        return status == LabStatus.DEGRADED ? "degraded" : "failed";
    }

    private Counter answers(String lab, String result, boolean test) {
        return Counter.builder("amaterasu.answers")
                .description("Answers players sent, by lab and result")
                .tags("lab", lab, "result", result, "test", Boolean.toString(test))
                .register(registry);
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private static String name(Room room) {
        return room != null ? orEmpty(room.getName()) : "";
    }

    static String orEmpty(String value) {
        return value != null ? value : "";
    }

    private static String orUnknown(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }
}
