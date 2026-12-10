package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.services.entity.lab.SecurityOnionDatasets;

import java.time.Instant;

/**
 * A lab's run for those who run it: its state and who changed it, the schedule, whether pausing also closes its
 * questions, the open session (null when stopped) and its Security Onion dataset (null when its environment has none).
 */
public record LabRunView(LabRunState state, Instant changedAt, String changedBy, boolean autoRun, Instant opensAt,
                         Instant closesAt, boolean pauseStopsAnswers, Session session,
                         SecurityOnionDatasets.Status securityOnion) {

    /** The open session: its number, when and by whom it started, and how many players joined. */
    public record Session(String id, int number, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startedAt,
                          String startedBy, long players) {
    }
}
