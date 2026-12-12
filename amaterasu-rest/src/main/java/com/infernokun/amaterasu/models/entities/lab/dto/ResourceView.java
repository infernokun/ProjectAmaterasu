package com.infernokun.amaterasu.models.entities.lab.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.enums.EnvironmentStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService;

import java.time.Instant;
import java.util.List;

/**
 * What lab copies use now, read live from their servers. CPU is in cores (0.25 is a quarter of one CPU), memory in
 * bytes. A null figure was not measured: the unit is not running, or its server could not say.
 */
public final class ResourceView {
    private ResourceView() {
    }

    /**
     * One container. {@code tracker} is the copy it belongs to (the agent's label, or the Compose project over SSH);
     * {@code managed} whether Amaterasu made it. Limits are null when unlimited or unknown.
     */
    public record Container(String id, String name, String service, String project, String tracker, boolean managed,
                            String image, String state, String health, String startedAt, List<String> ipAddresses,
                            Double cpuCores, Double cpuLimitCores, Long memoryBytes, Long memoryLimitBytes,
                            Long netRxBytes, Long netTxBytes) {
    }

    /** One VM as its node lists it. {@code cpuLimitCores} is its vCPUs, {@code memoryLimitBytes} its memory. */
    public record Vm(int vmid, String name, String node, String status, boolean template, Double cpuCores,
                     Double cpuLimitCores, Long memoryBytes, Long memoryLimitBytes, Long uptimeSeconds) {
    }

    /** Totals: units, running units, what they use and the sum of their limits or allocations. */
    public record Usage(int containers, int vms, int running, double cpuCores, double cpuLimitCores, long memoryBytes,
                        long memoryLimitBytes) {
        public static final Usage NONE = new Usage(0, 0, 0, 0, 0, 0, 0);

        public Usage plus(Usage other) {
            return new Usage(containers + other.containers, vms + other.vms, running + other.running,
                    cpuCores + other.cpuCores, cpuLimitCores + other.cpuLimitCores, memoryBytes + other.memoryBytes,
                    memoryLimitBytes + other.memoryLimitBytes);
        }
    }

    /**
     * A server a view asked. {@code usage}: it gave live figures; {@code note} says why not, or why it was not
     * reachable.
     */
    public record Reach(String serverId, String serverName, ServerType serverType, boolean reachable, boolean usage,
                        String note) {
    }

    /**
     * One lab copy: {@code kind} is shared, team, player or solo. {@code server} runs its VMs or containers;
     * {@code dockerServer} a mixed copy's containers. {@code note} says why figures are missing.
     */
    public record Copy(String trackerId, String label, String kind, String labId, String labName, LabType labType,
                       EnvironmentStatus status, String server, String dockerServer, String note,
                       List<Container> containers, List<Vm> vms, Usage usage) {
    }

    /** Copies running (or starting) and paused, and what they all use. */
    public record Summary(int copies, int running, int paused, Usage usage) {
    }

    /**
     * A lab's copies and what they use, for the lab's Resources tab. {@code capacity}: what one copy needs and about how
     * many more fit now; null without an environment.
     */
    public record LabResources(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant at, Summary summary, List<Copy> copies,
                               List<Reach> servers, EnvironmentAvailabilityService.Estimate capacity) {
    }

    /** The host's totals at its last stats check: CPUs, memory in bytes. */
    public record Host(int cpus, double cpuUsagePercent, long memoryBytes, long memoryUsedBytes) {
    }

    /** One lab's copies on a server. */
    public record LabOnServer(String labId, String labName, LabType labType, Usage usage, List<Copy> copies) {
    }

    /**
     * Everything on one server: the copies by lab, and what no copy owns. {@code othersListed} is false when the
     * server cannot list what is not a copy (an older agent). Templates are listed apart from other VMs.
     */
    public record ServerResources(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant at, String serverId,
                                  String serverName, ServerType serverType, Reach reach, Host host, Summary summary,
                                  List<LabOnServer> labs, boolean othersListed, List<Container> otherContainers,
                                  List<Vm> otherVms, List<Vm> templates) {
    }
}
