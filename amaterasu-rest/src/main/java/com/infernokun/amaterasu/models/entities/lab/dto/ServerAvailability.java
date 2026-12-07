package com.infernokun.amaterasu.models.entities.lab.dto;

import com.infernokun.amaterasu.models.enums.EnvironmentFit;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;

import java.util.List;

/** One server and, for every environment, whether it can start there. */
public record ServerAvailability(String serverId, String serverName, ServerType serverType, boolean online,
                                 boolean noNewLabs, String problem, List<Fit> environments) {

    /**
     * templates: the ones it uses that the node has; missing: the ids it does not have. images and
     * missingImages: the same for a compose environment's images on a Docker host.
     */
    public record Fit(String labId, String labName, LabType labType, boolean published, EnvironmentFit fit,
                      List<Template> templates, List<Integer> missing, String note, List<String> images,
                      List<String> missingImages) {
        public Fit(String labId, String labName, LabType labType, boolean published, EnvironmentFit fit,
                   List<Template> templates, List<Integer> missing, String note) {
            this(labId, labName, labType, published, fit, templates, missing, note, List.of(), List.of());
        }
    }

    public record Template(int vmid, String name) {
    }
}
