package com.infernokun.amaterasu.models.entities.lab;

import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * One run of a lab, from Start to Stop. Its players joined it; scores are not part of it and survive it. While the lab
 * is paused {@code pausedAt} says since when; {@code pausedSeconds} adds up the pauses that ended.
 */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab_session", indexes = @Index(name = "idx_lab_session_room", columnList = "room_id"))
public class LabSession extends StoredObject {
    @Column(name = "room_id", nullable = false)
    private String roomId;
    private Integer number;
    private Instant startedAt;
    /** Username, or "system" for the schedule. */
    private String startedBy;
    private Instant endedAt;
    private String endedBy;
    @Enumerated(EnumType.STRING)
    private LabSessionEnd endReason;
    private Instant pausedAt;
    @Builder.Default
    private Long pausedSeconds = 0L;
    @Builder.Default
    private Integer pauses = 0;

    public boolean isOpen() {
        return endedAt == null;
    }

    /** Seconds paused so far, the current pause included up to {@code now}. */
    public long pausedSecondsAt(Instant now) {
        long total = pausedSeconds == null ? 0 : pausedSeconds;
        return pausedAt == null ? total : total + Math.max(0, now.getEpochSecond() - pausedAt.getEpochSecond());
    }
}
