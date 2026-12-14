package com.infernokun.amaterasu.models.entities.lab.dto;

import com.infernokun.amaterasu.models.LabBlueprint.Machine;

import java.util.List;
import java.util.Map;

/**
 * An environment's machines for its builder: the blueprint, the uploaded files, whether the machines changed since
 * the images were built, and the compose file Amaterasu wrote at the last build (null before one).
 */
public record BlueprintView(List<Machine> machines, int version, Integer builtVersion, String builtAt,
                            List<String> builtServerIds, Map<String, String> images, Map<String, List<String>> buildLog,
                            List<MachineFileView> files, long totalBytes, boolean changedSinceBuild, boolean ready,
                            String compose) {
}
