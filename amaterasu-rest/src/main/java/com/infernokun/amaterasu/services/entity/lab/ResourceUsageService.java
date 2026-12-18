package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Container;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Copy;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Reach;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Usage;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Vm;
import com.infernokun.amaterasu.models.enums.EnvironmentStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.DockerService;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import jakarta.annotation.PreDestroy;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * What lab copies use now, for staff: one call per server (the node's VM list, the agent's container stats, or
 * docker stats over SSH), all servers at once with a short timeout. A server that does not answer is reported as
 * such and its copies show what was last stored, without usage. Answers are shared for a few seconds, so several
 * people watching do not multiply the calls. Nothing is stored.
 */
@Service
public class ResourceUsageService extends BaseService {
    static final String NEEDS_AGENT = "Usage needs agent 0.2.0+";
    private static final Duration FRESH = Duration.ofSeconds(5);
    /** Calls at once to an older agent, which answers one copy at a time. */
    private static final int PER_HOST = 6;

    private final LabEnvironmentService environments;
    private final LabTrackerRepository trackers;
    private final RemoteServerService servers;
    private final UserRepository users;
    private final RoomRepository rooms;
    private final ProxmoxService proxmox;
    private final AgentDockerClient agent;
    private final DockerService ssh;
    private final EnvironmentAvailabilityService availability;
    private final ExecutorService pool = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "resource-usage");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private Duration timeout = Duration.ofSeconds(10);

    public ResourceUsageService(LabEnvironmentService environments, LabTrackerRepository trackers,
                                RemoteServerService servers, UserRepository users, RoomRepository rooms,
                                ProxmoxService proxmox, AgentDockerClient agent, DockerService ssh,
                                EnvironmentAvailabilityService availability) {
        this.environments = environments;
        this.trackers = trackers;
        this.servers = servers;
        this.users = users;
        this.rooms = rooms;
        this.proxmox = proxmox;
        this.agent = agent;
        this.ssh = ssh;
        this.availability = availability;
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
    }

    /** One server's answer. {@code listsAll}: it lists what is not a copy too. */
    record Snapshot(boolean reachable, boolean usage, boolean listsAll, String note, List<Container> containers,
                    Map<Integer, Vm> vms) {
        static Snapshot unreachable(String note) {
            return new Snapshot(false, false, false, note, List.of(), Map.of());
        }
    }

    private record Cached(Instant at, CompletableFuture<Snapshot> snapshot) {
    }

    // --- Views ---------------------------------------------------------------------------------------------------

    /** Every copy of a lab with what it uses. Runs outside any transaction, so a server's error rolls nothing back. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public ResourceView.LabResources forLab(Room room) {
        List<LabTracker> copies = Stream.concat(environments.trackers(room).stream(), environments.testTrackers(room).stream()).toList();
        Map<String, RemoteServer> wanted = new LinkedHashMap<>();
        copies.stream().flatMap(ResourceUsageService::serversOf).forEach(server -> wanted.putIfAbsent(server.getId(), server));
        Map<String, Snapshot> snapshots = gather(wanted);
        List<Copy> views = copies.stream().map(tracker -> copy(tracker, label(tracker, false), snapshots)).toList();
        EnvironmentAvailabilityService.Estimate capacity = null;
        if (room.getEnvironment() != null) {
            // Templates and images are read at most once a minute, shared with placement
            availability.warm(room.getEnvironment());
            capacity = availability.estimate(room.getEnvironment());
        }
        return new ResourceView.LabResources(Instant.now(), summary(views), views, reach(wanted, snapshots), capacity);
    }

    /** Every copy on a server by lab, and the containers or VMs there that no copy owns. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public ResourceView.ServerResources forServer(String serverId) {
        RemoteServer server = servers.findServerById(serverId);
        Map<String, LabTracker> here = new LinkedHashMap<>();
        Stream.concat(trackers.findByRemoteServer(server).stream(), trackers.findByPeerServer(server).stream())
                .filter(tracker -> serversOf(tracker).anyMatch(on -> on.getId().equals(serverId)))
                .forEach(tracker -> here.putIfAbsent(tracker.getId(), tracker));
        Map<String, RemoteServer> wanted = Map.of(serverId, server);
        Map<String, Snapshot> snapshots = gather(wanted);
        Snapshot snapshot = snapshots.get(serverId);

        Map<String, List<Copy>> byLab = new TreeMap<>();
        Map<String, Lab> labs = new HashMap<>();
        for (LabTracker tracker : here.values()) {
            Lab lab = tracker.getLabStarted();
            String key = lab != null ? lab.getId() : "";
            labs.putIfAbsent(key, lab);
            byLab.computeIfAbsent(key, k -> new ArrayList<>()).add(copy(tracker, label(tracker, true), snapshots));
        }
        List<ResourceView.LabOnServer> labViews = new ArrayList<>();
        byLab.forEach((key, copies) -> {
            Lab lab = labs.get(key);
            copies.sort(Comparator.comparing(Copy::label, String.CASE_INSENSITIVE_ORDER));
            labViews.add(new ResourceView.LabOnServer(lab != null ? lab.getId() : null, lab != null ? lab.getName() : "Removed lab",
                    lab != null ? lab.getLabType() : null, copies.stream().map(Copy::usage).reduce(Usage.NONE, Usage::plus), copies));
        });
        labViews.sort(Comparator.comparing(ResourceView.LabOnServer::labName, String.CASE_INSENSITIVE_ORDER));
        List<Copy> all = labViews.stream().flatMap(lab -> lab.copies().stream()).toList();

        Set<Integer> ownedVms = new HashSet<>();
        here.values().stream().filter(tracker -> tracker.getRemoteServer() != null && serverId.equals(tracker.getRemoteServer().getId()))
                .forEach(tracker -> tracker.getVms().forEach(vm -> ownedVms.add(vm.getVmid())));
        List<Container> otherContainers = snapshot.listsAll() ? snapshot.containers().stream()
                .filter(container -> container.tracker() == null || !here.containsKey(container.tracker()))
                .toList() : List.of();
        List<Vm> otherVms = new ArrayList<>();
        List<Vm> templates = new ArrayList<>();
        snapshot.vms().values().stream().filter(vm -> !ownedVms.contains(vm.vmid())).sorted(Comparator.comparingInt(Vm::vmid))
                .forEach(vm -> (vm.template() ? templates : otherVms).add(vm));

        return new ResourceView.ServerResources(Instant.now(), server.getId(), server.getName(), server.getServerType(),
                reach(wanted, snapshots).get(0), host(server), summary(all), labViews, snapshot.listsAll(), otherContainers,
                otherVms, templates);
    }

    // --- One copy ------------------------------------------------------------------------------------------------

    /** The servers a deployed copy runs on: its node or host, and a mixed copy's Docker host. */
    static Stream<RemoteServer> serversOf(LabTracker tracker) {
        RemoteServer on = LabEnvironmentService.deployedOn(tracker);
        if (on == null) {
            return Stream.empty();
        }
        RemoteServer peer = mixed(tracker) ? tracker.getPeerServer() : null;
        return peer != null ? Stream.of(on, peer) : Stream.of(on);
    }

    private static boolean mixed(LabTracker tracker) {
        return tracker.getLabStarted() != null && tracker.getLabStarted().getLabType() == LabType.MIXED;
    }

    /** A copy's units from the snapshots of its servers; a server not asked contributes nothing. */
    private Copy copy(LabTracker tracker, String label, Map<String, Snapshot> snapshots) {
        Lab lab = tracker.getLabStarted();
        RemoteServer on = LabEnvironmentService.deployedOn(tracker);
        RemoteServer vmServer = on != null && on.getServerType() == ServerType.PROXMOX ? on : null;
        RemoteServer dockerServer = on == null ? null : mixed(tracker) ? tracker.getPeerServer()
                : on.getServerType() == ServerType.DOCKER_HOST ? on : null;
        Set<String> notes = new LinkedHashSet<>();
        List<Container> containers = new ArrayList<>();
        List<Vm> vms = new ArrayList<>();
        Snapshot docker = dockerServer != null ? snapshots.get(dockerServer.getId()) : null;
        if (docker != null) {
            if (docker.reachable()) {
                docker.containers().stream().filter(container -> tracker.getId().equals(container.tracker()))
                        .forEach(containers::add);
            } else {
                tracker.getServices().forEach(service -> containers.add(stored(service, tracker.getId())));
            }
            if (!docker.usage() && docker.note() != null) {
                notes.add(docker.note());
            }
        }
        Snapshot node = vmServer != null ? snapshots.get(vmServer.getId()) : null;
        if (node != null) {
            for (ProxmoxVM vm : tracker.getVms()) {
                Vm live = node.reachable() ? node.vms().get(vm.getVmid()) : null;
                if (live != null) {
                    vms.add(live);
                } else {
                    vms.add(new Vm(vm.getVmid(), vm.getName(), vmServer.getNodeName(), node.reachable() ? "missing"
                            : vm.getStatus(), false, null, vm.getCpus() > 0 ? (double) vm.getCpus() : null, null,
                            vm.getMaxmem() > 0 ? vm.getMaxmem() : null, null));
                }
            }
            if (!node.reachable() && node.note() != null) {
                notes.add(node.note());
            }
        }
        EnvironmentStatus status = EnvironmentStatuses.of(environments.withPending(tracker));
        return new Copy(tracker.getId(), label, kind(tracker), lab != null ? lab.getId() : null,
                lab != null ? lab.getName() : "Removed lab", lab != null ? lab.getLabType() : null, status,
                on != null ? on.getName() : null, mixed(tracker) && dockerServer != null ? dockerServer.getName() : null,
                notes.isEmpty() ? null : String.join("; ", notes), containers, vms, usage(containers, vms));
    }

    private static Container stored(DockerServiceInfo service, String trackerId) {
        return new Container(null, service.getName(), service.getService(), trackerId, trackerId, true, service.getImage(),
                service.getState(), service.getHealth(), null, service.getIpAddresses(), null, null, null, null, null, null);
    }

    private static String kind(LabTracker tracker) {
        if (tracker.isShared()) {
            return "shared";
        }
        if (tracker.isPlayerCopy()) {
            return "player";
        }
        return tracker.isSolo() ? "solo" : "team";
    }

    /** "Night Owls", a player's username, "Shared copy" (with its lab's name on a server's page) or "Solo copy". */
    private String label(LabTracker tracker, boolean withLab) {
        if (tracker.isTestCopy()) {
            return "Test copy · " + users.findById(tracker.getTesterUserId()).map(User::getUsername).orElse("Removed author");
        }
        if (tracker.isShared()) {
            String room = withLab ? rooms.findById(tracker.getRoomId()).map(Room::getName).orElse(null) : null;
            return room != null ? "Shared copy · " + room : "Shared copy";
        }
        if (tracker.isPlayerCopy()) {
            return users.findById(tracker.getOwnerUserId()).map(User::getUsername).orElse("Removed player");
        }
        if (tracker.isSolo()) {
            return "Solo copy";
        }
        return tracker.getLabOwner() != null && tracker.getLabOwner().getName() != null ? tracker.getLabOwner().getName() : "Copy";
    }

    static Usage usage(List<Container> containers, List<Vm> vms) {
        int running = 0;
        double cpu = 0;
        double cpuLimit = 0;
        long memory = 0;
        long memoryLimit = 0;
        for (Container container : containers) {
            running += "running".equals(container.state()) ? 1 : 0;
            cpu += container.cpuCores() != null ? container.cpuCores() : 0;
            cpuLimit += container.cpuLimitCores() != null ? container.cpuLimitCores() : 0;
            memory += container.memoryBytes() != null ? container.memoryBytes() : 0;
            memoryLimit += container.memoryLimitBytes() != null ? container.memoryLimitBytes() : 0;
        }
        for (Vm vm : vms) {
            running += "running".equals(vm.status()) ? 1 : 0;
            cpu += vm.cpuCores() != null ? vm.cpuCores() : 0;
            cpuLimit += vm.cpuLimitCores() != null ? vm.cpuLimitCores() : 0;
            memory += vm.memoryBytes() != null ? vm.memoryBytes() : 0;
            memoryLimit += vm.memoryLimitBytes() != null ? vm.memoryLimitBytes() : 0;
        }
        return new Usage(containers.size(), vms.size(), running, cpu, cpuLimit, memory, memoryLimit);
    }

    private static ResourceView.Summary summary(List<Copy> copies) {
        int running = (int) copies.stream().filter(copy -> copy.status() == EnvironmentStatus.RUNNING
                || copy.status() == EnvironmentStatus.STARTING).count();
        int paused = (int) copies.stream().filter(copy -> copy.status() == EnvironmentStatus.PAUSED).count();
        return new ResourceView.Summary(copies.size(), running, paused,
                copies.stream().map(Copy::usage).reduce(Usage.NONE, Usage::plus));
    }

    private static ResourceView.Host host(RemoteServer server) {
        RemoteServerStats stats = server.getRemoteServerStats();
        if (stats == null) {
            return null;
        }
        double gib = 1024d * 1024 * 1024;
        return new ResourceView.Host(stats.getCpu(), stats.getCpuUsagePercent(), (long) (stats.getTotalRam() * gib),
                (long) (stats.getUsedRam() * gib));
    }

    // --- Servers -------------------------------------------------------------------------------------------------

    private static List<Reach> reach(Map<String, RemoteServer> servers, Map<String, Snapshot> snapshots) {
        List<Reach> list = new ArrayList<>();
        servers.forEach((id, server) -> {
            Snapshot snapshot = snapshots.get(id);
            list.add(new Reach(id, server.getName(), server.getServerType(), snapshot.reachable(), snapshot.usage(),
                    snapshot.note()));
        });
        return list;
    }

    /** Every server's snapshot, asked at once; one that takes too long is unreachable for this answer. */
    Map<String, Snapshot> gather(Map<String, RemoteServer> wanted) {
        Map<String, CompletableFuture<Snapshot>> pending = new LinkedHashMap<>();
        wanted.forEach((id, server) -> pending.put(id, snapshot(server)));
        long deadline = System.nanoTime() + timeout.toNanos();
        Map<String, Snapshot> answers = new LinkedHashMap<>();
        pending.forEach((id, future) -> {
            String name = wanted.get(id).getName();
            try {
                answers.put(id, future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            } catch (TimeoutException e) {
                answers.put(id, Snapshot.unreachable(name + " did not answer within " + timeout.toSeconds() + " s"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                answers.put(id, Snapshot.unreachable(name + " was not asked"));
            } catch (Exception e) {
                answers.put(id, Snapshot.unreachable(name + " could not be read"));
            }
        });
        return answers;
    }

    private CompletableFuture<Snapshot> snapshot(RemoteServer server) {
        Instant now = Instant.now();
        return cache.compute(server.getId(), (id, old) -> old != null && old.at().plus(FRESH).isAfter(now)
                ? old : new Cached(now, CompletableFuture.supplyAsync(() -> read(server), pool))).snapshot();
    }

    /** One call to the server for everything on it. Never throws. */
    Snapshot read(RemoteServer server) {
        try {
            return switch (server.getServerType()) {
                case PROXMOX -> readNode(server);
                case DOCKER_HOST -> RemoteServer.usesAgent(server) ? readAgent(server)
                        : new Snapshot(true, true, true, null, ssh.containerStats(server), Map.of());
                default -> new Snapshot(true, false, false, null, List.of(), Map.of());
            };
        } catch (AgentException e) {
            return Snapshot.unreachable(e.full());
        } catch (RuntimeException e) {
            LOGGER.warn("Could not read what runs on {}: {}", server.getName(), e.getMessage());
            return Snapshot.unreachable(server.getName() + " did not answer: " + e.getMessage());
        }
    }

    private Snapshot readNode(RemoteServer server) {
        Map<Integer, Vm> vms = new HashMap<>();
        for (ProxmoxVM vm : proxmox.getVMs(server)) {
            boolean running = "running".equals(vm.getStatus());
            vms.put(vm.getVmid(), new Vm(vm.getVmid(), vm.getName(), server.getNodeName(), vm.getStatus(), vm.isTemplate(),
                    running ? vm.getCpu() * Math.max(1, vm.getCpus()) : null, vm.getCpus() > 0 ? (double) vm.getCpus() : null,
                    running ? vm.getMem() : null, vm.getMaxmem() > 0 ? vm.getMaxmem() : null, running ? vm.getUptime() : null));
        }
        return new Snapshot(true, true, true, null, List.of(), vms);
    }

    /** Agent 0.2.0+ in one call; an older one copy by copy, with state and limits but no usage. */
    private Snapshot readAgent(RemoteServer server) {
        try {
            return new Snapshot(true, true, true, null, agent.containerStats(server), Map.of());
        } catch (AgentException e) {
            if (!"not_found".equals(e.code())) {
                throw e;
            }
        }
        Semaphore slots = new Semaphore(PER_HOST);
        List<CompletableFuture<List<Container>>> copies = agent.projects(server).stream()
                .map(project -> CompletableFuture.supplyAsync(() -> {
                    slots.acquireUninterruptibly();
                    try {
                        return agent.copyContainers(server, project);
                    } catch (AgentException e) {
                        // Removed meanwhile, or failing on its own: the other copies still show
                        return List.<Container>of();
                    } finally {
                        slots.release();
                    }
                }, pool)).toList();
        List<Container> containers = new ArrayList<>();
        copies.forEach(future -> containers.addAll(future.join()));
        return new Snapshot(true, false, false, NEEDS_AGENT, containers, Map.of());
    }
}
