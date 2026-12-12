package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import com.infernokun.amaterasu.models.TeamStamp;
import com.infernokun.amaterasu.models.enums.TeamMode;

import java.time.LocalDateTime;

/** One unlocked hint, by answer record, as the boards read it, with the team its cost counted for. */
public record HintFacts(String answerId, LocalDateTime usedAt, Integer pointsDeducted, Integer usageOrder,
                        String teamId, TeamMode teamMode) {
    public TeamStamp teamStamp() {
        return new TeamStamp(teamId, teamMode);
    }
}
