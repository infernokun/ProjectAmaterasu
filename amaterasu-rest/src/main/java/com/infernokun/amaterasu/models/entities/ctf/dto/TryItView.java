package com.infernokun.amaterasu.models.entities.ctf.dto;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentStatus;
import com.infernokun.amaterasu.models.enums.LabType;

import java.time.Instant;
import java.util.List;

/**
 * An author's Try it for one lab: whether a test copy can start ({@code blocked} says why not), the caller's own test
 * copy with its login, and every question with whether it was answered in a test copy. {@code answered} of
 * {@code tryable} questions have a tick that still matches their answer settings.
 */
public record TryItView(String roomId, String environmentId, String environmentName, LabType labType, boolean needsCopy,
                        String blocked, TestCopy copy, List<Question> questions, int answered, int tryable) {

    /**
     * The caller's test copy. {@code stale}: it runs another environment than the lab's now. {@code terminal}: the
     * player terminal opens on {@code bastionService}. {@code login} is null until the copy has one.
     */
    public record TestCopy(String trackerId, String target, EnvironmentStatus status, String server, Instant expiresAt,
                           boolean stale, boolean terminal, String bastionService, Login login, LabTracker tracker) {
    }

    /** How the author logs in, as a player of their own copy would. */
    public record Login(String username, String password, String address, Integer port, String bastion) {
    }

    /**
     * {@code kind}: FLAG, CODE or CHECK. {@code tryable} false with {@code why}: it cannot be answered here yet and is
     * left out of the count. {@code tickedBy}: the author of the newest tick that counts.
     */
    public record Question(String id, String title, String kind, boolean tryable, String why, boolean ticked,
                           Instant tickedAt, String tickedBy) {
    }

    /** The result of an answer tried in Try it; never a score. */
    public record Answer(boolean correct, String message, String output, Question question) {
    }

    /** A start or stop of the caller's test copy, with Try it as it is after it. */
    public record Action(boolean successful, String message, TryItView view) {
    }
}
