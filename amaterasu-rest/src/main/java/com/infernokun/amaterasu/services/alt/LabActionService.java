package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.LabSegment;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.services.entity.lab.FixedSubnets;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.utils.ComposeFacts;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Routes lab actions to the Docker or Proxmox implementation, or both for a mixed lab.
 * <ul>
 *   <li>start: deploys the lab, or resumes it if it was paused</li>
 *   <li>pause: brings the lab down but keeps containers and VM disks</li>
 *   <li>teardown: removes everything, so the next start is a fresh copy</li>
 * </ul>
 * A mixed copy runs on a Proxmox node (its remoteServer) and a Docker host with the agent (its peerServer). Each
 * compose network named after a template's bridge becomes a shared segment: an SDN VXLAN vnet on the node that
 * the agent joins to the network's bridge.
 */
@Service
// Server calls: no transaction of its own, which would hold a database connection for the whole call
@jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.SUPPORTS)
public class LabActionService extends BaseService {
    private final DockerHosts dockerHosts;
    private final LabComposeService labComposeService;
    private final ProxmoxService proxmoxService;
    private final RemoteServerRepository remoteServerRepository;
    private final LabTrackerRepository labTrackerRepository;

    public LabActionService(DockerHosts dockerHosts, LabComposeService labComposeService, ProxmoxService proxmoxService,
                            RemoteServerRepository remoteServerRepository, LabTrackerRepository labTrackerRepository) {
        this.dockerHosts = dockerHosts;
        this.labComposeService = labComposeService;
        this.proxmoxService = proxmoxService;
        this.remoteServerRepository = remoteServerRepository;
        this.labTrackerRepository = labTrackerRepository;
    }

    private LabActionResult startCompose(LabTracker labTracker, RemoteServer remoteServer) {
        Optional<String> compose = labComposeService.compose(labTracker.getLabStarted(), remoteServer);
        if (compose.isEmpty()) {
            return noCompose(labTracker);
        }
        return dockerHosts.client(remoteServer).start(labTracker, remoteServer, compose.get());
    }

    public LabActionResult startLab(LabTracker labTracker, RemoteServer remoteServer) {
        return switch (labTracker.getLabStarted().getLabType()) {
            case DOCKER_COMPOSE -> remoteServer.getServerType() != ServerType.DOCKER_HOST
                    ? new LabActionResult(false, labTracker, "Server NOT DockerHost")
                    : startCompose(labTracker, remoteServer);
            case VIRTUAL_MACHINE -> remoteServer.getServerType() != ServerType.PROXMOX
                    ? new LabActionResult(false, labTracker, "Server NOT Proxmox")
                    : labTracker.getVms().isEmpty()
                    ? proxmoxService.deployProxmoxLab(labTracker, remoteServer)
                    : proxmoxService.resumeProxmoxLab(labTracker, remoteServer);
            case MIXED -> remoteServer.getServerType() != ServerType.PROXMOX
                    ? new LabActionResult(false, labTracker, "A mixed lab starts on a Proxmox node")
                    : labTracker.getVms().isEmpty()
                    ? deployMixed(labTracker, remoteServer)
                    : resumeMixed(labTracker, remoteServer);
            default -> notSupported(labTracker);
        };
    }

    public LabActionResult pauseLab(LabTracker labTracker, RemoteServer remoteServer) {
        return switch (labTracker.getLabStarted().getLabType()) {
            case DOCKER_COMPOSE -> dockerHosts.client(remoteServer).pause(labTracker, remoteServer);
            case VIRTUAL_MACHINE -> proxmoxService.pauseProxmoxLab(labTracker, remoteServer);
            case MIXED -> both(labTracker,
                    labTracker.getPeerServer() == null ? null : dockerHosts.agent().pause(labTracker, labTracker.getPeerServer()),
                    proxmoxService.pauseProxmoxLab(labTracker, remoteServer));
            default -> notSupported(labTracker);
        };
    }

    public LabActionResult teardownLab(LabTracker labTracker, RemoteServer remoteServer) {
        return switch (labTracker.getLabStarted().getLabType()) {
            case DOCKER_COMPOSE -> dockerHosts.client(remoteServer).teardown(labTracker, remoteServer);
            case VIRTUAL_MACHINE -> proxmoxService.teardownProxmoxLab(labTracker, remoteServer);
            case MIXED -> teardownMixed(labTracker, remoteServer);
            default -> notSupported(labTracker);
        };
    }

    // --- Mixed labs ------------------------------------------------------------------------------------------------

    private LabActionResult deployMixed(LabTracker labTracker, RemoteServer node) {
        Lab lab = labTracker.getLabStarted();
        List<String> output = new ArrayList<>();
        RemoteServer docker = labTracker.getPeerServer() != null ? labTracker.getPeerServer() : pickDockerHost(labTracker);
        if (docker == null) {
            return new LabActionResult(false, labTracker, "No Docker host with the agent is ACTIVE, taking new labs and"
                    + " free of the subnets this lab's compose file fixes, for the lab's containers");
        }
        if (!RemoteServer.usesAgent(docker)) {
            return new LabActionResult(false, labTracker, docker.getName() + " has no agent; mixed labs need one");
        }
        Optional<String> compose = labComposeService.compose(lab, docker);
        if (compose.isEmpty()) {
            return noCompose(labTracker);
        }
        Set<String> bridges = proxmoxService.templateBridges(node, lab.getVmIds());
        Map<String, String> shared = new LinkedHashMap<>();
        ComposeFacts.networks(compose.get()).stream().filter(bridges::contains).forEach(n -> shared.put(n, n));
        if (shared.isEmpty()) {
            return new LabActionResult(false, labTracker, "No network is shared: name a compose network after the bridge"
                    + " of the template NICs it joins (" + String.join(", ", bridges) + ")");
        }
        labTracker.setPeerServer(docker);

        List<LabSegment> segments = proxmoxService.createSegments(node, labTracker, shared, docker.getIpAddress(),
                takenVnis(labTracker), output);
        if (segments.size() != shared.size()) {
            return new LabActionResult(false, labTracker, "Failed to create the shared networks\n" + String.join("\n", output));
        }
        Map<String, String> vnets = new LinkedHashMap<>();
        segments.forEach(segment -> vnets.put(segment.bridge(), segment.vnet()));

        LabActionResult vms = proxmoxService.deployProxmoxLab(labTracker, node, vnets);
        output.add(vms.getOutput());
        if (!vms.isSuccessful()) {
            return new LabActionResult(false, labTracker, String.join("\n", output));
        }
        LabActionResult containers = dockerHosts.agent().start(labTracker, docker, compose.get(), agentSegments(labTracker, node));
        output.add(docker.getName() + ": " + containers.getOutput());
        return new LabActionResult(containers.isSuccessful(), labTracker, String.join("\n", output));
    }

    private LabActionResult resumeMixed(LabTracker labTracker, RemoteServer node) {
        LabActionResult vms = proxmoxService.resumeProxmoxLab(labTracker, node);
        RemoteServer docker = labTracker.getPeerServer();
        if (!vms.isSuccessful() || docker == null) {
            return docker == null ? new LabActionResult(false, labTracker, "The copy has no Docker host; stop it to redeploy") : vms;
        }
        Optional<String> compose = labComposeService.compose(labTracker.getLabStarted(), docker);
        if (compose.isEmpty()) {
            return noCompose(labTracker);
        }
        return both(labTracker, dockerHosts.agent().start(labTracker, docker, compose.get(), agentSegments(labTracker, node)), vms);
    }

    private LabActionResult teardownMixed(LabTracker labTracker, RemoteServer node) {
        LabActionResult containers = labTracker.getPeerServer() == null ? null
                : dockerHosts.agent().teardown(labTracker, labTracker.getPeerServer());
        LabActionResult vms = proxmoxService.teardownProxmoxLab(labTracker, node);
        LabActionResult result = both(labTracker, containers, vms);
        if (result.isSuccessful()) {
            labTracker.setPeerServer(null);
        }
        return result;
    }

    private static List<Map<String, Object>> agentSegments(LabTracker labTracker, RemoteServer node) {
        return labTracker.getSegments().stream()
                .map(segment -> Map.<String, Object>of("network", segment.network(), "vni", segment.vni(),
                        "peers", List.of(node.getIpAddress())))
                .toList();
    }

    /** VNIs other copies hold, on any node: one Docker host may join copies from several nodes. */
    private Set<Integer> takenVnis(LabTracker labTracker) {
        Set<Integer> taken = new HashSet<>();
        for (LabTracker other : labTrackerRepository.findAll()) {
            if (!Objects.equals(other.getId(), labTracker.getId()) && other.getSegments() != null) {
                other.getSegments().forEach(segment -> taken.add(segment.vni()));
            }
        }
        return taken;
    }

    /**
     * The ACTIVE agent host taking new labs with the fewest copies on it, skipping hosts with a copy already using a
     * subnet the lab fixes (Docker refuses the second network).
     */
    private RemoteServer pickDockerHost(LabTracker labTracker) {
        List<LabTracker> trackers = labTrackerRepository.findAll().stream()
                .filter(t -> t.getLabStatus() != LabStatus.DELETED && t.getLabStatus() != LabStatus.STOPPED).toList();
        return remoteServerRepository.findByServerType(ServerType.DOCKER_HOST).stream()
                .filter(RemoteServer::usesAgent)
                .filter(server -> !Boolean.TRUE.equals(server.getNoNewLabs()))
                .filter(server -> FixedSubnets.clash(labTracker.getLabStarted(), server, trackers, labTracker.getId()) == null)
                .filter(server -> server.getRemoteServerStats() != null
                        && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE)
                .min(Comparator.comparingLong(server -> trackers.stream()
                        .filter(t -> sameServer(server, t.getRemoteServer()) || sameServer(server, t.getPeerServer())).count()))
                .orElse(null);
    }

    private static boolean sameServer(RemoteServer a, RemoteServer b) {
        return a != null && b != null && Objects.equals(a.getId(), b.getId());
    }

    /** One result for both halves; a missing half counts as done. */
    private static LabActionResult both(LabTracker labTracker, LabActionResult containers, LabActionResult vms) {
        List<String> output = new ArrayList<>();
        if (containers != null) {
            output.add("Containers: " + containers.getOutput());
        }
        output.add("VMs: " + vms.getOutput());
        boolean ok = vms.isSuccessful() && (containers == null || containers.isSuccessful());
        return new LabActionResult(ok, labTracker, String.join("\n", output));
    }

    private static LabActionResult noCompose(LabTracker labTracker) {
        return new LabActionResult(false, labTracker, "Start failure: no compose file is stored for "
                + labTracker.getLabStarted().getName() + ". Save it again in the environment's builder.");
    }

    private static LabActionResult notSupported(LabTracker labTracker) {
        return new LabActionResult(false, labTracker,
                "Lab type " + labTracker.getLabStarted().getLabType() + " is not supported yet");
    }
}
