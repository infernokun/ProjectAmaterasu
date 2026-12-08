package com.infernokun.amaterasu.models.entities.ctf;

import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.FlagType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "flags")
public class Flag extends StoredObject {
    @Column(columnDefinition = "TEXT")
    private String flag;
    private Boolean surroundWithTag = false;
    private Boolean caseSensitive = true;
    private Double weight = 1.0;
    /** Null on flags saved before types existed, which are STATIC. */
    @Enumerated(EnumType.STRING)
    private FlagType type = FlagType.STATIC;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "ctf_entity_id")
    @JsonBackReference
    private CTFEntity ctfEntity;

    @JsonIgnore
    public FlagType effectiveType() {
        return type == null ? FlagType.STATIC : type;
    }
}
