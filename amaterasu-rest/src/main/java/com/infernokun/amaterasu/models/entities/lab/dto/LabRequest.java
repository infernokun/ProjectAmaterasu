package com.infernokun.amaterasu.models.entities.lab.dto;

import com.infernokun.amaterasu.models.enums.LabType;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class LabRequest {
    private String name;
    private String description;
    private String version;
    private LabType labType;
    private int capacity;
    private String dockerFile;
    private String createdBy;
    private List<Integer> vms = new ArrayList<>();
    /** When set, replaces all four limits; a null or 0 limit is off. Left out, an edit keeps them. */
    private CopyLifetime copyLifetime;
    /** The Security Onion dataset; left out keeps it, blank removes it. */
    private String securityOnionDataset;
    /** Players may open VM consoles on the shared copy; left out keeps the setting. */
    private Boolean sharedConsolesForPlayers;
    /** What one copy needs; when set, replaces both figures (null or 0 derives one). Left out, an edit keeps them. */
    private CopySpec copySpec;
    /** A new Docker Compose environment built from base machines instead of a pasted file; dockerFile stays empty. */
    private Boolean machines;

    /** How long copies run: the lifetime, the idle pause, and Extend's step and limit. */
    public record CopyLifetime(Integer lifetimeMinutes, Integer idlePauseMinutes, Integer extendMinutes,
                               Integer maxExtensions) {
    }

    /** Memory in GB and CPU cores for one copy. */
    public record CopySpec(Double memoryGb, Double cpuCores) {
    }
}
