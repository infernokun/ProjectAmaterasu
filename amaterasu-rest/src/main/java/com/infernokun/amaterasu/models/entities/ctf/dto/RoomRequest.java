package com.infernokun.amaterasu.models.entities.ctf.dto;

import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.TeamCredit;
import com.infernokun.amaterasu.models.enums.TeamMode;

import java.util.List;

/**
 * Creates or edits a lab. On an edit, a null field is left as it is. {@code environmentId} is a
 * lab definition from /api/labs, required unless the mode is NONE.
 * A new lab is published unless {@code published} is false. A blank {@code adminScenario} clears it.
 * {@code rules}, when sent, replaces the clock, freeze and answer rate as a whole. {@code categories}, when
 * sent, replaces the lab's categories; an empty list clears them. {@code maxPlayerCopies} limits how many
 * copies of a lab with a copy per team or player run at once; 0 clears the limit. {@code autoRun} starts the lab
 * at opensAt and stops it at closesAt; {@code prepareLeadMinutes} is how early the saved roster is prepared.
 */
public record RoomRequest(String name, String surroundTag, String scenario, EnvironmentMode environmentMode,
                          String environmentId, TeamCredit teamCredit, Boolean published, TeamMode teamMode,
                          String adminScenario, RoomRules rules, List<String> categories, Integer maxPlayerCopies,
                          Boolean autoRun, Integer prepareLeadMinutes) {
    public RoomRequest(String name, String surroundTag, String scenario, EnvironmentMode environmentMode,
                       String environmentId, TeamCredit teamCredit, Boolean published, TeamMode teamMode,
                       String adminScenario, RoomRules rules, List<String> categories, Integer maxPlayerCopies) {
        this(name, surroundTag, scenario, environmentMode, environmentId, teamCredit, published, teamMode, adminScenario,
                rules, categories, maxPlayerCopies, null, null);
    }

    public RoomRequest(String name, String surroundTag, String scenario, EnvironmentMode environmentMode,
                       String environmentId, TeamCredit teamCredit, Boolean published, TeamMode teamMode,
                       String adminScenario, RoomRules rules, List<String> categories) {
        this(name, surroundTag, scenario, environmentMode, environmentId, teamCredit, published, teamMode, adminScenario,
                rules, categories, null);
    }

    public RoomRequest(String name, String surroundTag, String scenario, EnvironmentMode environmentMode,
                       String environmentId, TeamCredit teamCredit, Boolean published, TeamMode teamMode,
                       String adminScenario, RoomRules rules) {
        this(name, surroundTag, scenario, environmentMode, environmentId, teamCredit, published, teamMode, adminScenario, rules, null);
    }

    public RoomRequest(String name, String surroundTag, String scenario, EnvironmentMode environmentMode,
                       String environmentId, TeamCredit teamCredit, Boolean published, TeamMode teamMode,
                       String adminScenario) {
        this(name, surroundTag, scenario, environmentMode, environmentId, teamCredit, published, teamMode, adminScenario, null);
    }

    public RoomRequest(String name, String surroundTag, String scenario, EnvironmentMode environmentMode,
                       String environmentId, TeamCredit teamCredit, Boolean published) {
        this(name, surroundTag, scenario, environmentMode, environmentId, teamCredit, published, null, null, null);
    }
}
