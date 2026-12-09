package com.infernokun.amaterasu.models.entities.ctf;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.TeamCredit;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.utils.AmaterasuConstants;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.DynamicUpdate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A lab as players see it: a scenario, its questions and, optionally, an environment to work in.
 * Stored as a room; the environment is a lab definition.
 */
@Entity
// Editor saves and run state changes write only their own columns
@DynamicUpdate
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Room extends StoredObject {
    private String name;
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "creator")
    @JsonIgnore
    private User creator;
    @ElementCollection(fetch = FetchType.EAGER)
    @JsonIgnore
    @Builder.Default
    private List<String> facilitators = new ArrayList<>();
    /** Free-text labels players filter the Labs list by, in the author's order (RoomCategories). */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "room_categories", joinColumns = @JoinColumn(name = "room_id"))
    @Column(name = "category", length = 40)
    @OrderColumn(name = "category_order")
    @Builder.Default
    private List<String> categories = new ArrayList<>();
    @Builder.Default
    private String surroundTag = AmaterasuConstants.DEFAULT_SURROUND_TAG;
    /** Markdown: the situation, objectives, how to get in and the rules. */
    @Column(columnDefinition = "TEXT")
    private String scenario;
    /** Markdown for staff only (CurrentUser.canSeeAdminScenario); never serialized with the room. */
    @Column(columnDefinition = "TEXT")
    @JsonIgnore
    private String adminScenario;
    /** The lab definition players work in; null for a plain CTF. */
    @ManyToOne
    @JoinColumn(name = "environment_id")
    @JsonIgnore
    private Lab environment;
    @Enumerated(EnumType.STRING)
    @Builder.Default
    private EnvironmentMode environmentMode = EnvironmentMode.NONE;
    /** Copies per team or player: how many may run at once (a team's counts once); null is no lab limit. */
    private Integer maxPlayerCopies;
    /** How a site team's solves count here. */
    @Enumerated(EnumType.STRING)
    @Builder.Default
    private TeamCredit teamCredit = TeamCredit.SEE_TEAMMATES;
    /** Whose teams count here. Not team_mode: an older migration drops a column of that name. */
    @Enumerated(EnumType.STRING)
    @Column(name = "lab_team_mode")
    @Builder.Default
    private TeamMode teamMode = TeamMode.SITE;
    /** Drafts are seen only by authors and the lab's facilitators. */
    @Builder.Default
    private Boolean published = true;
    /** Optional clock: questions show from opensAt and answers count until closesAt. Null is no limit. */
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant opensAt;
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant closesAt;
    /** Players see standings as of this time once it passes; staff always see them live. */
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant freezeAt;
    @Builder.Default
    private Boolean submissionsPaused = false;
    /** Answers a player may send per minute in this lab; null or 0 is no limit. */
    @Builder.Default
    private Integer answersPerMinute = DEFAULT_ANSWERS_PER_MINUTE;

    /** Whether staff started the lab; arriving players get copies only while RUNNING. */
    @Enumerated(EnumType.STRING)
    @JsonIgnore
    @Builder.Default
    private LabRunState labState = LabRunState.STOPPED;
    @JsonIgnore
    private Instant labStateAt;
    /** Username of who changed it last, or "system" for the schedule. */
    @JsonIgnore
    private String labStateBy;
    /** When the current (or last) run started. */
    @JsonIgnore
    private Instant labStartedAt;
    /** Starts itself at opensAt and stops itself at closesAt. */
    @Builder.Default
    private Boolean autoRun = true;
    /** Minutes before opensAt the saved roster's copies are prepared. */
    @Builder.Default
    private Integer prepareLeadMinutes = DEFAULT_PREPARE_LEAD_MINUTES;
    /** The opensAt / closesAt the schedule already acted on, so it acts once per time. */
    @JsonIgnore
    private Instant autoStartedFor;
    @JsonIgnore
    private Instant autoStoppedFor;
    @JsonIgnore
    private Instant preparedFor;
    /** Saved "prepare copies for" roster: everyone, or chosen team and player ids (comma separated). */
    @JsonIgnore
    private Boolean rosterEveryone;
    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String rosterTeamIds;
    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String rosterPlayerIds;
    /** Who saved the roster; the schedule prepares it in their name. */
    @JsonIgnore
    private String rosterBy;

    public static final int DEFAULT_PREPARE_LEAD_MINUTES = 10;
    public static final int DEFAULT_ANSWERS_PER_MINUTE = 10;
    public static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    @JsonProperty("environmentId")
    public String getEnvironmentId() {
        return environment != null ? environment.getId() : null;
    }

    @JsonIgnore
    public boolean isLive() {
        return !Boolean.FALSE.equals(published);
    }

    @JsonIgnore
    public TeamCredit effectiveTeamCredit() {
        return teamCredit == null ? TeamCredit.SEE_TEAMMATES : teamCredit;
    }

    @JsonIgnore
    public TeamMode effectiveTeamMode() {
        return teamMode == null ? TeamMode.SITE : teamMode;
    }

    @JsonIgnore
    public LabPhase phaseAt(Instant now) {
        if (opensAt != null && now.isBefore(opensAt)) {
            return LabPhase.UPCOMING;
        }
        if (closesAt != null && !now.isBefore(closesAt)) {
            return LabPhase.CLOSED;
        }
        return LabPhase.OPEN;
    }

    /** The freeze time once it has passed, else null. */
    @JsonIgnore
    public Instant frozenAt(Instant now) {
        return freezeAt != null && !now.isBefore(freezeAt) ? freezeAt : null;
    }

    @JsonIgnore
    public boolean isPaused() {
        return Boolean.TRUE.equals(submissionsPaused);
    }

    /** The running player copy limit, or null without one. */
    @JsonIgnore
    public Integer playerCopyLimit() {
        return maxPlayerCopies == null || maxPlayerCopies < 1 ? null : maxPlayerCopies;
    }

    @JsonIgnore
    public LabRunState runState() {
        return labState == null ? LabRunState.STOPPED : labState;
    }

    @JsonIgnore
    public boolean isRunning() {
        return runState() == LabRunState.RUNNING;
    }

    @JsonIgnore
    public boolean runsOnSchedule() {
        return !Boolean.FALSE.equals(autoRun);
    }

    @JsonIgnore
    public int prepareLead() {
        return prepareLeadMinutes == null || prepareLeadMinutes < 0 ? DEFAULT_PREPARE_LEAD_MINUTES : prepareLeadMinutes;
    }

    /** NONE when there is nothing to run, whatever the stored mode says. */
    @JsonIgnore
    public EnvironmentMode effectiveMode() {
        return environment == null || environmentMode == null ? EnvironmentMode.NONE : environmentMode;
    }
}
