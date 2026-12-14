package com.infernokun.amaterasu.models;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A Docker environment made of base machines instead of a pasted compose file: each machine is a base image with
 * files laid over it and an optional setup script, built on the Docker hosts by the agent. Amaterasu writes the
 * compose file from the built images.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LabBlueprint {
    @Builder.Default
    private List<Machine> machines = new ArrayList<>();
    /** Goes up when the machines change after a build. */
    @Builder.Default
    private int version = 1;
    /** The version the images on the hosts were built from; null before the first build. */
    private Integer builtVersion;
    /** ISO instant of the last successful build. */
    private String builtAt;
    @Builder.Default
    private List<String> builtServerIds = new ArrayList<>();
    /** Machine name to the image tag it was built as. */
    @Builder.Default
    private Map<String, String> images = new LinkedHashMap<>();
    /** Machine name to the agent's build log of the last build. */
    @Builder.Default
    private Map<String, List<String>> buildLog = new LinkedHashMap<>();

    /** Whether the hosts have images of the current machines. */
    public boolean built() {
        return builtVersion != null && builtVersion == version;
    }

    /**
     * One machine: its hostname on the lab network, its base image, and what the base says it is (bastion: players
     * SSH in here; accounts: per-player logins are made here).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Machine(String name, String base, String role, Boolean accounts, String setup, List<MachineFile> files) {
        public Machine {
            files = files == null ? List.of() : List.copyOf(files);
        }

        public boolean bastion() {
            return "bastion".equals(role);
        }

        public boolean hasAccounts() {
            return Boolean.TRUE.equals(accounts);
        }

        /** The same machine as the base on a host describes it. */
        public Machine as(String role, boolean accounts) {
            return new Machine(name, base, role, accounts, setup, files);
        }
    }

    /** An uploaded file (LabMachineFile) placed at an absolute path; owner null is root, mode null keeps 0644. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MachineFile(String id, String path, String owner, String mode) {
    }

    /** Whether the machines differ, ignoring nothing: any change needs a new build. */
    public static boolean sameMachines(List<Machine> a, List<Machine> b) {
        return Objects.equals(a == null ? List.of() : a, b == null ? List.of() : b);
    }
}
