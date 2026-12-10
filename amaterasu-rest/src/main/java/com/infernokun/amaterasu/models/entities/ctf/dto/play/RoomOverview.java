package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.TeamCredit;
import com.infernokun.amaterasu.models.enums.TeamMode;

import java.time.Instant;
import java.util.List;

/**
 * A lab as a player sees it: its scenario, its environment, its questions with how many solved
 * each, the files to download, and the viewer's own progress. {@code environment} is null for a lab
 * with nothing to run.
 */
public record RoomOverview(
        RoomInfo room,
        int playerCount,
        int teamCount,
        Me me,
        List<Challenge> challenges,
        EnvironmentView environment,
        List<LabFileView> files) {

    /**
     * {@code canRun} is true for the lab's facilitators and admins. {@code adminScenario} is only set for
     * those CurrentUser.canSeeAdminScenario lets read it, and left out of the JSON otherwise. {@code frozen}
     * says the viewer sees standings and solves as of {@code freezeAt}. {@code serverTime} lets a countdown
     * correct for the viewer's clock. {@code submissionsPaused}: answers are refused now because the lab is stopped,
     * or paused with its questions; {@code labState} says which (left out for a lab without an environment).
     */
    public record RoomInfo(String id, String name, String surroundTag, String creator, List<String> facilitators,
                           List<String> categories,
                           String scenario, EnvironmentMode environmentMode, boolean canRun, TeamCredit teamCredit,
                           TeamMode teamMode, @JsonInclude(JsonInclude.Include.NON_NULL) String adminScenario,
                           LabPhase phase,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) Instant opensAt,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) Instant closesAt,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) Instant freezeAt,
                           boolean frozen, boolean submissionsPaused, Integer answersPerMinute,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) Instant serverTime,
                           @JsonInclude(JsonInclude.Include.NON_NULL) LabRunState labState) {
    }

    /** The viewer's standing in this lab and their team, if they are on one. Rank is 0 before they score. */
    public record Me(int points, int rank, int solved, String teamId, String teamName) {
    }

    public enum ChallengeState { OPEN, LOCKED, EXPIRED }

    public record Challenge(
            String id,
            String title,
            String category,
            String difficulty,
            int points,
            String author,
            Integer maxAttempts,
            long solves,
            ChallengeState state,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant releaseDate,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant expirationDate,
            /* Left out while the challenge is locked. Markdown. */
            String description,
            List<Attachment> attachments,
            List<HintView> hints,
            int attempts,
            boolean solved,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant solvedAt,
            /* Teammates who solved it; with SHARED_SOLVES that solves it for the viewer too. */
            List<String> solvedByTeammates,
            /* Questions to solve before this one opens for the viewer; empty when it is not held back. */
            List<Requirement> requires,
            /* FLAG, CODE (the player writes code the lab's runner judges) or CHECK (the runner inspects their copy). */
            String kind,
            /* CODE: the language and the editor's starting code; left out while the challenge is locked. */
            String language,
            String starterCode) {
    }

    /** A question that has to be solved first. */
    public record Requirement(String id, String title) {
    }

    /** Who solved a question and when, first solve first. A teammate's shared credit is not a solve of its own. */
    public record Solve(int place, String username, String teamName,
                        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant solvedAt) {
    }

    /** A file a question names; {@code fileId} is set when the lab has a file by that name to download. */
    public record Attachment(String name, String fileId, Long size) {
    }

    /** The hint text is only sent once the viewer has unlocked it. */
    public record HintView(String id, int number, int cost, int unlockAfterAttempts, boolean unlocked, String text,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) Instant usedAt) {
    }
}
