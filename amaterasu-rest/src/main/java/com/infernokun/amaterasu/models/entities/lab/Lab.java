package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.LabBlueprint;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.helper.IntegerListConverter;
import com.infernokun.amaterasu.models.helper.LabBlueprintConverter;
import jakarta.persistence.*;
import lombok.*;

import java.util.ArrayList;
import java.util.List;

@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab")
public class Lab extends StoredObject {
    private String name;
    @Column(columnDefinition = "TEXT")
    private String description;
    @Builder.Default
    @Enumerated(EnumType.STRING)
    private LabStatus status = LabStatus.ACTIVE;
    private String version;
    private Integer capacity;
    @Enumerated(EnumType.STRING)
    private LabType labType;
    @Builder.Default
    private boolean ready = false;
    private String dockerFile;
    /**
     * The compose file as uploaded, sent to whichever Docker host starts a copy. Labs saved before it was
     * stored here have only the copy on the host they were uploaded to; LabComposeService copies it in.
     * Never serialized: it can hold answers.
     */
    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String composeContent;
    @Builder.Default
    @Column(columnDefinition = "TEXT")
    @Convert(converter = IntegerListConverter.class)
    private List<Integer> vmIds = new ArrayList<>();
    /** Drafts are hidden from teams and cannot be started until an author publishes them. */
    @Builder.Default
    private Boolean published = false;
    /** A running copy pauses this long after it starts or resumes; null runs until someone pauses it. */
    private Integer copyLifetimeMinutes;
    /** A running copy nobody works in pauses after this long; null never. */
    private Integer idlePauseMinutes;
    /** What Extend adds to a copy's lifetime; null or 0 offers no Extend. */
    private Integer extendMinutes;
    /** Extends per run, reset when a copy starts fresh. */
    private Integer maxExtensions;

    /**
     * A dataset on the Security Onion node (amaterasu-so-agent) that is loaded while a lab using this environment
     * runs or is paused, and removed when it stops; null for none.
     */
    private String securityOnionDataset;

    /** On a shared copy, players may open the VMs' consoles too; off (null) keeps them to staff. */
    private Boolean sharedConsolesForPlayers;

    /**
     * What one copy needs, set by its author: placement reserves this instead of what its machines are configured
     * for, and a Compose copy's services are limited to fit it. Null derives it. On a mixed lab it covers the VMs.
     */
    private Double memoryGb;
    private Double cpuCores;

    /**
     * Set on a Docker environment built from base machines (LabMachineService): Amaterasu writes its compose file
     * from these. Never serialized: setup scripts can hold answers.
     */
    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    @Convert(converter = LabBlueprintConverter.class)
    private LabBlueprint blueprint;

    /** Whether the environment is built from base machines rather than a pasted compose file. */
    public boolean isMachineBuilder() {
        return blueprint != null;
    }

    public String toJsonString() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        return objectMapper.writeValueAsString(this);
    }
}
