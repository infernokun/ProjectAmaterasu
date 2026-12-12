package com.infernokun.amaterasu.models;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import com.infernokun.amaterasu.models.enums.TeamMode;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class PointsHistoryEntry {
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss")
    @JsonDeserialize(using = LocalDateTimeDeserializer.class)
    @JsonSerialize(using = LocalDateTimeSerializer.class)
    private LocalDateTime timestamp;
    private Integer totalPoints;
    private Integer pointsChange;
    private String reason;
    /** Username of the facilitator or admin who awarded the change; empty for solves and hints. */
    private String awardedBy;
    /** AWARD, CREDIT or RESET for changes staff made; null for solves, hints and older awards. */
    private String kind;
    /** The team the change counted for, and the lab's team mode then: see {@link TeamStamp}. */
    private String teamId;
    private TeamMode teamMode;

    public PointsHistoryEntry(LocalDateTime timestamp, Integer totalPoints, Integer pointsChange, String reason) {
        this(timestamp, totalPoints, pointsChange, reason, null, null);
    }

    public PointsHistoryEntry(LocalDateTime timestamp, Integer totalPoints, Integer pointsChange, String reason,
                              String awardedBy) {
        this(timestamp, totalPoints, pointsChange, reason, awardedBy, null);
    }

    public PointsHistoryEntry(LocalDateTime timestamp, Integer totalPoints, Integer pointsChange, String reason,
                              String awardedBy, String kind) {
        this(timestamp, totalPoints, pointsChange, reason, awardedBy, kind, null, null);
    }

    public TeamStamp teamStamp() {
        return new TeamStamp(teamId, teamMode);
    }

    public PointsHistoryEntry stamped(TeamStamp stamp) {
        TeamStamp known = TeamStamp.orUnknown(stamp);
        this.teamId = known.teamId();
        this.teamMode = known.mode();
        return this;
    }
}