package com.infernokun.amaterasu.models.entities.ctf.dto.manage;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;

import java.time.Instant;
import java.util.List;

/**
 * One session of a lab for its staff: who started and stopped it, how long it ran and was paused, and who joined.
 * A player's points and solved count are their standing when it ended; for the open session ({@code endedAt} null)
 * they are as of now.
 */
public record LabSessionView(String id, int number,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startedAt, String startedBy,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) Instant endedAt, String endedBy,
                             LabSessionEnd endReason, long durationSeconds, long pausedSeconds, int pauses, boolean paused,
                             List<Player> players) {

    public record Player(String userId, String username, String teamId, String teamName,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) Instant joinedAt, int points, int solved) {
    }
}
