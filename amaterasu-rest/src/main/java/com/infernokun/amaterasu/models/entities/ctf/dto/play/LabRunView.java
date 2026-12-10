package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.services.entity.lab.SecurityOnionDatasets;

import java.time.Instant;
import java.util.List;

/**
 * A lab's run for those who run it: its state and who changed it, the schedule, the saved "prepare copies for"
 * roster, the last prepare's progress (null when none ran since the app started), who can be picked, and its
 * Security Onion dataset (null when its environment has none).
 */
public record LabRunView(LabRunState state, Instant changedAt, String changedBy, boolean autoRun, Instant opensAt,
                         Instant closesAt, int prepareLeadMinutes, Roster roster, PrepareProgress prepare,
                         Choices choices, SecurityOnionDatasets.Status securityOnion) {

    /** Everyone who can see the lab, or chosen teams and players. */
    public record Roster(boolean everyone, List<String> teamIds, List<String> playerIds) {
        public Roster {
            teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
            playerIds = playerIds == null ? List.of() : List.copyOf(playerIds);
        }

        public boolean isEmpty() {
            return !everyone && teamIds.isEmpty() && playerIds.isEmpty();
        }
    }

    public record PrepareProgress(int total, int ready, int starting, int waiting, int failed, boolean done,
                                  boolean cancelled, Instant startedAt, String by, List<String> failures) {
    }

    public record Choices(List<TeamChoice> teams, List<PlayerChoice> players) {
    }

    public record TeamChoice(String id, String name, long members) {
    }

    public record PlayerChoice(String id, String username, String teamId) {
    }
}
