package com.infernokun.amaterasu.models.entities.lab;

import com.infernokun.amaterasu.models.entities.StoredObject;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * A player who joined a lab session, with their team when they joined. {@code points} and {@code solved} are their
 * standing in the lab when the session ended; null while it runs.
 */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab_session_player", uniqueConstraints = @UniqueConstraint(columnNames = {"session_id", "user_id"}),
        indexes = @Index(name = "idx_lab_session_player_session", columnList = "session_id"))
public class LabSessionPlayer extends StoredObject {
    @Column(name = "session_id", nullable = false)
    private String sessionId;
    @Column(name = "user_id", nullable = false)
    private String userId;
    private String username;
    private String teamId;
    private String teamName;
    private Instant joinedAt;
    private Integer points;
    private Integer solved;
}
