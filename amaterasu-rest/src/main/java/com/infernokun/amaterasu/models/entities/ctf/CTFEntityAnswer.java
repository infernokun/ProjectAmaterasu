package com.infernokun.amaterasu.models.entities.ctf;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.TeamStamp;
import com.infernokun.amaterasu.models.entities.ctf.dto.CTFEntityAnswerRequest;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.helper.FlagAnswerListConverter;
import com.infernokun.amaterasu.models.helper.LocalDateTimeListConverter;
import jakarta.persistence.*;
import lombok.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Entity
@Getter
@Setter
@ToString
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Table(name = "answered_ctf_entity", uniqueConstraints = @UniqueConstraint(columnNames = {"room_user_id", "ctf_entity_id"}))
public class CTFEntityAnswer extends StoredObject {

    @ManyToOne
    @JoinColumn(name = "room_user_id", nullable = false)
    private RoomUser roomUser;

    @ManyToOne
    @JoinColumn(name = "ctf_entity_id", nullable = false)
    private CTFEntity ctfEntity;

    @Builder.Default
    @Column(nullable = false)
    private Boolean correct = false;

    @Builder.Default
    @Column(nullable = false)
    private Integer attempts = 0;

    @Column(name = "answers", columnDefinition = "TEXT")
    @Convert(converter = FlagAnswerListConverter.class)
    @Builder.Default
    private List<CTFEntityAnswerRequest> answers = new ArrayList<>();

    @Column(name = "attempt_times", columnDefinition = "TEXT")
    @Convert(converter = LocalDateTimeListConverter.class)
    @Builder.Default
    private List<LocalDateTime> attemptTimes = new ArrayList<>();

    // When the challenge was solved (if correct)
    @Column(name = "solved_at")
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime solvedAt;

    // Last attempt timestamp
    @Column(name = "last_attempt_at")
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime lastAttemptAt;

    @Builder.Default
    @Column(name = "score")
    private Integer score = 0;

    @Builder.Default
    @OrderBy("usageOrder ASC")
    @OneToMany(mappedBy = "ctfEntityAnswer", cascade = CascadeType.ALL, fetch = FetchType.EAGER)
    private List<CTFEntityHintUsage> hintUsages = new ArrayList<>();

    @Column(name = "solve_time_seconds")
    private Long solveTimeSeconds;

    /** Username of the admin or facilitator who marked it solved; null when the player found the flag. */
    @Column(name = "credited_by")
    private String creditedBy;

    /** Attempts staff gave back on top of the question's limit. */
    @Column(name = "extra_attempts")
    private Integer extraAttempts;

    /** The team the solve counted for, and the lab's team mode then: see {@link com.infernokun.amaterasu.models.TeamStamp}. */
    @Column(name = "team_id")
    private String teamId;

    @Enumerated(EnumType.STRING)
    @Column(name = "team_mode")
    private TeamMode teamMode;

    public TeamStamp teamStamp() {
        return new TeamStamp(teamId, teamMode);
    }

    public void stamp(TeamStamp stamp) {
        TeamStamp known = TeamStamp.orUnknown(stamp);
        this.teamId = known.teamId();
        this.teamMode = known.mode();
    }

    @PrePersist
    protected void onCreate() {
        if (this.getCreatedAt() == null) {
            this.setCreatedAt(LocalDateTime.now());
        }
        lastAttemptAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        lastAttemptAt = LocalDateTime.now();

        // Calculate solve time if solved
        if (correct && solvedAt != null && solveTimeSeconds == null) {
            solveTimeSeconds = Duration.between(this.getCreatedAt(), solvedAt).getSeconds();
        }
    }

    public CTFEntityAnswerRequest getLatestAnswer() {
        return answers != null && !answers.isEmpty() ?
                answers.getLast() : null;
    }

    public LocalDateTime getLatestAttemptTime() {
        return attemptTimes != null && !attemptTimes.isEmpty() ?
                attemptTimes.getLast() : null;
    }

    /** The question's limit plus any extra attempts staff gave; null when there is no limit. */
    public Integer attemptLimit() {
        return attemptLimit(ctfEntity != null ? ctfEntity.getMaxAttempts() : null, extraAttempts);
    }

    public static Integer attemptLimit(Integer maxAttempts, Integer extraAttempts) {
        return maxAttempts == null ? null : maxAttempts + (extraAttempts == null ? 0 : extraAttempts);
    }

    public boolean isMaxAttemptsReached() {
        Integer limit = attemptLimit();
        return limit != null && attempts >= limit;
    }

    public int getRemainingAttempts() {
        Integer limit = attemptLimit();
        return limit == null ? Integer.MAX_VALUE : Math.max(0, limit - attempts);
    }

    public boolean isCompleted() {
        return correct || isMaxAttemptsReached();
    }

    public List<Hint> getHintsUsed() {
        return hintUsages.stream()
                .map(CTFEntityHintUsage::getHint)
                .collect(Collectors.toList());
    }

    public int getTotalPointsDeductedFromHints() {
        return hintUsages.stream()
                .mapToInt(CTFEntityHintUsage::getPointsDeducted)
                .sum();
    }

    public boolean hasUsedHint(Hint hint) {
        return hintUsages.stream()
                .anyMatch(usage -> usage.getHint().getId().equals(hint.getId()));
    }
}