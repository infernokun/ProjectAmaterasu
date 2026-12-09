package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.LabAccountState;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One player's own login on one copy (tracker), made the first time they ask for access, or a team's one login on
 * its team copy ({@code userId} is "team:" and the team's id; {@code members} who it was last given to). The username and password
 * stay the same for the life of the row, so a player's saved details keep working when the copy is rebuilt.
 * Never sent to clients; GET /api/lab-tracker/{id}/access returns the caller's own username and password.
 */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab_account", uniqueConstraints = {
        @UniqueConstraint(name = "uk_lab_account_user", columnNames = {"tracker_id", "user_id"}),
        @UniqueConstraint(name = "uk_lab_account_username", columnNames = {"tracker_id", "username"})},
        indexes = @Index(name = "ix_lab_account_user", columnList = "user_id"))
public class LabAccount extends StoredObject {
    @Column(name = "tracker_id", nullable = false)
    private String trackerId;
    @Column(name = "user_id", nullable = false)
    private String userId;
    /** The login name in the copy, such as p-ana. */
    @Column(nullable = false, length = 32)
    private String username;
    /** AES encrypted. */
    @JsonIgnore
    @Column(nullable = false, columnDefinition = "TEXT")
    private String password;
    /** The copy's generation the account was last made on; another one means it has to be made again. */
    private Integer generation;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private LabAccountState state;
    /** Whether the copy's containers of that generation already reflect the state. */
    private Boolean applied;
    /** The shared group on a team copy, or null. */
    private String groupName;
    private LocalDateTime lockedAt;
    /** A team login: the member ids it was last given to, comma separated; one leaving rotates its password. */
    @Column(columnDefinition = "TEXT")
    private String members;

    public boolean isApplied() {
        return Boolean.TRUE.equals(applied);
    }
}
