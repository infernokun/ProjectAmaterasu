package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.helper.IntegerListConverter;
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

    public String toJsonString() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        return objectMapper.writeValueAsString(this);
    }
}
