package com.infernokun.amaterasu.models.entities.ctf;

import com.infernokun.amaterasu.models.entities.StoredObject;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** The code a player last ran for a code question, so the editor reopens with it. */
@Entity
@Getter
@Setter
@NoArgsConstructor
@Table(name = "code_draft", uniqueConstraints = @UniqueConstraint(columnNames = {"user_id", "ctf_entity_id"}))
public class CodeDraft extends StoredObject {
    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "ctf_entity_id", nullable = false)
    private String ctfEntityId;

    @Column(columnDefinition = "TEXT")
    private String code;
}
