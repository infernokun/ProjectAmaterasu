package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.entities.StoredObject;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A player waiting for a free slot to start their own copy in a per-player lab; one per player and lab. */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "player_copy_wait", uniqueConstraints = @UniqueConstraint(columnNames = {"roomId", "userId"}))
public class PlayerCopyWait extends StoredObject {
    private String roomId;
    private String userId;
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant joinedAt;
}
