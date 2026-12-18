package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability.Fit;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability.Template;
import com.infernokun.amaterasu.models.enums.EnvironmentFit;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.alt.DockerService;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.utils.ComposeFacts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Which environments each server can start. A VM environment fits a Proxmox node that has every one of its
 * templates; a Compose environment fits a Docker host once its file has been validated and the host has every
 * image it uses (hosts never pull). Template and image lists are read from the servers and kept for a minute.
 * Not transactional: it talks to the servers.
 * <p>
 * New copies go where there is room. Memory is in GiB, as {@link RemoteServerStats} holds it. A copy of a VM
 * environment needs the configured memory of its templates (PVE's maxmem, in bytes); a copy of a Compose environment
 * the memory limits of its services (amaterasu.placement.docker-service-default-mb for one without). A node's free
 * memory is its available memory, less what its running lab VMs may still claim (maxmem - mem), less what starts in
 * progress hold; a Docker host's is the lower of its available memory and its total less the limits of the copies
 * running there (containers grow toward their limits), less what starts in progress hold. A Docker host that already
 * has a copy using a subnet the environment's compose file fixes is never picked: Docker refuses the second network.
 * Those holds live here, in memory: the app runs as one instance. A Docker host missing one of a Compose
 * environment's images is never picked or held, whatever its free memory.
 * <p>
 * A rebuild tears a copy down and starts it again on the same server before that server's numbers are read again;
 * its start alone is given a {@link Credit} for what the torn-down copy still counts there.
 * <p>
 * CPU counts too, in cores: a server offers its cores times amaterasu.placement.cpu-overcommit (lab machines idle
 * most of the time), less the cores of the copies up there and of starts in progress. A VM copy needs its templates'
 * vCPUs, a Compose copy its services' CPU limits (amaterasu.placement.docker-service-default-cpus for one without).
 * A server that reports no cores is not checked for CPU. A copy goes only where both memory and CPU fit;
 * amaterasu.placement.check-memory and check-cpu turn either check off.
 * <p>
 * An environment's own per-copy spec ({@link Lab#getMemoryGb()}, {@link Lab#getCpuCores()}) replaces either need.
 */
@Service
public class EnvironmentAvailabilityService {
    private static final Logger LOGGER = LoggerFactory.getLogger(EnvironmentAvailabilityService.class);
    static final Duration TEMPLATE_TTL = Duration.ofSeconds(60);
    /** A start that never reported back gives its memory up this long after it began. */
    static final Duration START_TIMEOUT = Duration.ofMinutes(45);
    /** A hold for an admitted copy whose start never began (it waits for a launch thread): a safety net only. */
    static final Duration QUEUED_TIMEOUT = Duration.ofHours(6);
    /** A started copy's hold ends once its server's numbers are read again, or after this. */
    static final Duration REFRESH_TIMEOUT = Duration.ofMinutes(5);
    private static final double GIB = 1024d * 1024 * 1024;

    private final RemoteServerService remoteServerService;
    private final LabService labService;
    private final LabTrackerService labTrackerService;
    private final ProxmoxService proxmoxService;
    private final DockerHosts dockerHosts;
    private final Clock clock;
    /** Reads templates outside the caller's transaction: a node that fails must not mark it rollback-only. */
    private final TransactionTemplate outside;
    private final Map<String, Templates> templates = new ConcurrentHashMap<>();
    private final Map<String, Images> images = new ConcurrentHashMap<>();
    /** Memory kept free on every server. */
    private final double headroomGb;
    /** Off: copies still spread by free memory but nothing is refused for lack of it. */
    private final boolean checkMemory;
    /** What a Compose service without a memory limit counts for, in bytes. */
    private long dockerServiceDefaultBytes = 256L * 1024 * 1024;
    /** Cores a server offers per physical core. */
    private double cpuOvercommit = 4;
    /** Off: nothing is refused for lack of CPU. */
    private boolean checkCpu = true;
    /** What a Compose service without a CPU limit counts for, in cores. */
    private double dockerServiceDefaultCpus = 0.5;
    /** Starts in progress, by server id. Guarded by itself. */
    private final Map<String, List<Reservation>> reservations = new HashMap<>();

    /**
     * A node's templates by VMID with their configured memory, and each running VM's memory in use (mem), what it
     * may still claim (maxmem - mem) and what its process holds on the host (memhost, else maxmem), all in bytes;
     * or why they could not be read.
     */
    record Templates(Map<Integer, String> byId, Map<Integer, Long> memory, Map<Integer, Integer> cpus,
                     Map<Integer, Long> used, Map<Integer, Long> unclaimed, Map<Integer, Long> onHost, String problem,
                     Instant readAt) {
        Templates(Map<Integer, String> byId, String problem, Instant readAt) {
            this(byId, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), problem, readAt);
        }
    }

    /** Whether a host has each image reference asked about so far, or why they could not be read. */
    record Images(Map<String, Boolean> present, String problem, Instant readAt) {
    }

    /** Memory and CPU held on a server for a copy that is starting there, and the subnets its compose file fixes. */
    public static final class Reservation {
        final String serverId;
        final double gb;
        /** Cores: held until the start ends, after which the copy counts as up. */
        double cpus;
        final Instant at;
        /** When the start itself began; null while an admitted copy waits its turn to start. */
        Instant begunAt;
        Instant finishedAt;
        /** The started copy's VMs: once listed, they count as running VMs and only their memory in use stays held. */
        Set<Integer> vmIds = Set.of();
        List<String> subnets = List.of();
        String environmentName;
        /** The existing copy it is for, if any. */
        String trackerId;

        Reservation(String serverId, double gb, Instant at) {
            this.serverId = serverId;
            this.gb = gb;
            this.at = at;
            this.begunAt = at;
        }
    }

    /**
     * What a copy torn down for a rebuild still counts on its server, for the start that brings it back there only:
     * what its server's stats count (its VMs' memory on the host on a node, its Compose need on a host) until they are read
     * after the teardown, its VMs' unclaimed memory while the node still lists them, and its own start's hold.
     */
    public static final class Credit {
        final String serverId;
        final double statsGb;
        final Set<Integer> vmIds;
        /** When the copy's own start hold ended: the stats count the copy once read after this. Null without one. */
        final Instant upSince;
        /** The rebuilt copy, which never counts against itself. */
        final String trackerId;
        Instant tornDownAt;

        Credit(String serverId, double statsGb, Set<Integer> vmIds, Instant upSince) {
            this(serverId, statsGb, vmIds, upSince, null);
        }

        Credit(String serverId, double statsGb, Set<Integer> vmIds, Instant upSince, String trackerId) {
            this.serverId = serverId;
            this.statsGb = statsGb;
            this.vmIds = vmIds;
            this.upSince = upSince;
            this.trackerId = trackerId;
        }
    }

    /** Where a new copy starts and the memory held for it, or why it cannot start. */
    public record Placement(RemoteServer server, String problem, Reservation reservation) {
        static Placement refused(String problem) {
            return new Placement(null, problem, null);
        }
    }

    /**
     * One environment's need on one server and that server's free memory, in GiB, and CPU, in cores. A need is null
     * when unknown; {@code cpuFree} is null when the server reports no cores.
     */
    record Free(Double need, double free, int starting, Double cpuNeed, Double cpuFree) {
    }

    /** What one copy reserves, and about how many more fit on the servers taking new labs now; null when unknown. */
    public record Estimate(Double memoryGb, Double cpuCores, boolean declared, Integer moreCopies) {
    }

    @Autowired
    public EnvironmentAvailabilityService(RemoteServerService remoteServerService, LabService labService,
                                          LabTrackerService labTrackerService, ProxmoxService proxmoxService,
                                          DockerHosts dockerHosts, PlatformTransactionManager transactionManager,
                                          @Value("${amaterasu.placement.headroom-gb:1}") double headroomGb,
                                          @Value("${amaterasu.placement.check-memory:true}") boolean checkMemory,
                                          @Value("${amaterasu.placement.docker-service-default-mb:256}") long dockerServiceDefaultMb,
                                          @Value("${amaterasu.placement.cpu-overcommit:4}") double cpuOvercommit,
                                          @Value("${amaterasu.placement.check-cpu:true}") boolean checkCpu,
                                          @Value("${amaterasu.placement.docker-service-default-cpus:0.5}") double dockerServiceDefaultCpus) {
        this(remoteServerService, labService, labTrackerService, proxmoxService, dockerHosts, Clock.systemUTC(),
                notSupported(transactionManager), headroomGb, checkMemory);
        dockerServiceDefault(dockerServiceDefaultMb);
        cpu(cpuOvercommit, checkCpu, dockerServiceDefaultCpus);
    }

    void dockerServiceDefault(long megabytes) {
        this.dockerServiceDefaultBytes = Math.max(0, megabytes) * 1024 * 1024;
    }

    void cpu(double overcommit, boolean check, double serviceDefaultCpus) {
        this.cpuOvercommit = overcommit > 0 ? overcommit : 1;
        this.checkCpu = check;
        this.dockerServiceDefaultCpus = Math.max(0, serviceDefaultCpus);
    }

    EnvironmentAvailabilityService(RemoteServerService remoteServerService, LabService labService,
                                   LabTrackerService labTrackerService, ProxmoxService proxmoxService,
                                   DockerHosts dockerHosts, Clock clock, TransactionTemplate outside,
                                   double headroomGb, boolean checkMemory) {
        this.remoteServerService = remoteServerService;
        this.labService = labService;
        this.labTrackerService = labTrackerService;
        this.proxmoxService = proxmoxService;
        this.dockerHosts = dockerHosts;
        this.clock = clock;
        this.outside = outside;
        this.headroomGb = headroomGb;
        this.checkMemory = checkMemory;
    }

    private static TransactionTemplate notSupported(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }

    /** Every server, by name, with every environment's fit on it. */
    public List<ServerAvailability> all() {
        List<Lab> environments = labService.findAllLabs().stream()
                .filter(lab -> lab.getStatus() != LabStatus.DELETED)
                .sorted(Comparator.comparing(lab -> String.valueOf(lab.getName()), String.CASE_INSENSITIVE_ORDER))
                .toList();
        return remoteServerService.findAllServers().stream()
                .sorted(Comparator.comparing(server -> String.valueOf(server.getName()), String.CASE_INSENSITIVE_ORDER))
                .map(server -> {
                    Templates found = online(server) && server.getServerType() == ServerType.PROXMOX ? templates(server) : null;
                    Images loaded = online(server) && server.getServerType() == ServerType.DOCKER_HOST
                            ? images(server, environments.stream().filter(lab -> lab.getLabType() == LabType.DOCKER_COMPOSE)
                            .flatMap(lab -> composeImages(lab).stream()).toList()) : null;
                    String problem = found != null ? found.problem() : loaded != null ? loaded.problem() : null;
                    return new ServerAvailability(server.getId(), server.getName(), server.getServerType(), online(server),
                            RemoteServerService.takesNoNewLabs(server), problem,
                            environments.stream().map(lab -> fit(lab, server, found, loaded)).toList());
                })
                .toList();
    }

    /** One environment on every server of its kind, by name; each entry carries just its fit. */
    public List<ServerAvailability> forEnvironment(Lab environment) {
        ServerType wanted = serverTypeFor(environment);
        return remoteServerService.findAllServers().stream()
                .filter(server -> server.getServerType() == wanted)
                .sorted(Comparator.comparing(server -> String.valueOf(server.getName()), String.CASE_INSENSITIVE_ORDER))
                .map(server -> new ServerAvailability(server.getId(), server.getName(), server.getServerType(),
                        online(server), RemoteServerService.takesNoNewLabs(server), null,
                        List.of(fit(environment, server))))
                .toList();
    }

    /** One environment on one server. */
    public Fit fit(Lab environment, RemoteServer server) {
        return fit(environment, server, needsTemplates(environment, server) ? templates(server) : null,
                needsImages(environment, server) ? images(server, composeImages(environment)) : null);
    }

    private static boolean needsTemplates(Lab environment, RemoteServer server) {
        return server.getServerType() == ServerType.PROXMOX && onProxmox(environment) && online(server);
    }

    /** A validated Compose environment on an online Docker host: its images are checked there. */
    private static boolean needsImages(Lab environment, RemoteServer server) {
        return server.getServerType() == ServerType.DOCKER_HOST && environment.getLabType() == LabType.DOCKER_COMPOSE
                && online(server) && environment.isReady();
    }

    /** Where a new copy would start now, counting copies still starting. Holds nothing. */
    public Optional<RemoteServer> placement(Lab environment) {
        return Optional.ofNullable(preview(environment).server());
    }

    /** Why no server can take a new copy, for the start button. Null when one can. */
    public String whyNoServer(Lab environment) {
        return preview(environment).problem();
    }

    /** Where a new copy would start now, or why none can, in one look. Holds nothing. */
    public Placement preview(Lab environment) {
        return place(environment, null, false, null, null, false, false);
    }

    /**
     * Picks the server for a new copy, or takes the one asked for, and holds the memory the copy needs there
     * until {@link #release}. Two starts cannot both take the last room.
     */
    public Placement reserve(Lab environment, RemoteServer requested) {
        return place(environment, requested, true, null, null, false, false);
    }

    /** As {@link #reserve(Lab, RemoteServer)}, counting what a rebuilt copy gave back on its server. */
    public Placement reserve(Lab environment, RemoteServer requested, Credit credit) {
        return place(environment, requested, true, credit, credit != null ? credit.trackerId : null, false, false);
    }

    /**
     * Holds room on {@code server} for an existing copy that resumes there, such as a paused one whose VMs or containers
     * were shut down and gave their memory back. Refused when the server no longer has room for it.
     */
    public Placement reserveOn(Lab environment, RemoteServer server, LabTracker tracker) {
        return place(environment, server, true, null, tracker != null ? tracker.getId() : null, false, false);
    }

    /**
     * As {@link #reserve(Lab, RemoteServer)} for a copy admitted under its lab's line lock: only what is already
     * known of the servers is used (see {@link #warm}), never a call to one, and the hold waits for its start to
     * {@link #begins begin}.
     */
    public Placement admit(Lab environment) {
        return place(environment, null, true, null, null, true, true);
    }

    /** As {@link #reserveOn} for a copy admitted under its lab's line lock; see {@link #admit}. */
    public Placement admitOn(Lab environment, RemoteServer server, LabTracker tracker) {
        return place(environment, server, true, null, tracker != null ? tracker.getId() : null, true, true);
    }

    /** The admitted copy's start begins: its hold now times out like any start's. */
    public void begins(Placement placement) {
        Reservation reservation = placement != null ? placement.reservation() : null;
        if (reservation != null) {
            synchronized (reservations) {
                reservation.begunAt = clock.instant();
            }
        }
    }

    /**
     * Reads what placing a copy of the environment needs from the servers (templates, images) unless read in the last
     * minute. Called before admitting, outside any lock, so a slow server delays only this caller.
     */
    public void warm(Lab environment) {
        ServerType wanted = serverTypeFor(environment);
        for (RemoteServer server : remoteServerService.findAllServers()) {
            if (server.getServerType() != wanted || !online(server) || RemoteServerService.takesNoNewLabs(server)) {
                continue;
            }
            if (needsTemplates(environment, server)) {
                templates(server);
            }
            if (needsImages(environment, server)) {
                images(server, composeImages(environment));
            }
        }
    }

    /**
     * What a copy about to be torn down for a rebuild counts on its server. Read before the teardown: on a node its
     * VMs' memory on the host comes from the node's VM list. Not their mem: with a balloon driver that is the
     * guest's own figure, often half of what the node's available memory lost to them.
     */
    public Credit credit(Lab environment, RemoteServer server, LabTracker tracker) {
        Set<Integer> vmIds = tracker != null && tracker.getVms() != null
                ? tracker.getVms().stream().map(ProxmoxVM::getVmid).collect(Collectors.toUnmodifiableSet()) : Set.of();
        double statsGb = 0;
        if (server.getServerType() == ServerType.PROXMOX) {
            Templates found = online(server) ? templates(server) : null;
            if (found != null && found.problem() == null) {
                statsGb = vmIds.stream().mapToLong(vmid -> found.onHost().getOrDefault(vmid, 0L)).sum() / GIB;
            }
        } else if (environment.getLabType() == LabType.DOCKER_COMPOSE && EnvironmentStatuses.isUp(tracker)) {
            // A paused copy's containers are stopped and use nothing
            Double need = containerGb(environment);
            statsGb = need != null ? need : 0;
        }
        Instant upSince;
        synchronized (reservations) {
            upSince = reservations.getOrDefault(server.getId(), List.of()).stream()
                    .filter(reservation -> owns(vmIds, reservation) && reservation.finishedAt != null)
                    .map(reservation -> reservation.finishedAt).max(Comparator.naturalOrder()).orElse(null);
        }
        return new Credit(server.getId(), statsGb, vmIds, upSince, tracker != null ? tracker.getId() : null);
    }

    /** The copy is gone: the credit's stats part lasts until the server's stats are read after now. */
    public void tornDown(Credit credit) {
        if (credit != null) {
            credit.tornDownAt = clock.instant();
        }
    }

    /** Why a rebuilt copy could not start again on its server once torn down, or null when it could. Holds nothing. */
    public String whyNoRoom(Lab environment, RemoteServer server, Credit credit) {
        return place(environment, server, false, credit, credit != null ? credit.trackerId : null, false, false).problem();
    }

    /** A start is over. A failed one gives its memory back now; a started one once its server is read again. */
    public void release(Placement placement, boolean started, Collection<Integer> vmIds) {
        Reservation reservation = placement != null ? placement.reservation() : null;
        if (reservation == null) {
            return;
        }
        synchronized (reservations) {
            if (started) {
                reservation.finishedAt = clock.instant();
                reservation.vmIds = vmIds != null ? Set.copyOf(vmIds) : Set.of();
            } else {
                held(reservation.serverId).remove(reservation);
            }
        }
        // The next placement reads the node's VMs again, new clones included
        forget(reservation.serverId);
    }

    /**
     * Among the servers of the right type that are online and take new labs: one known to fit with room for a
     * copy, most free memory first; else, when none is known to fit, one that could not be checked. Never one
     * missing a template or an image, and never one known to fit but short of memory. A server asked for by name
     * is refused when it lacks an image or room. {@code self}: the copy being placed, if it exists. {@code queued}: the
     * hold waits for its start to begin. {@code cachedOnly}: no server is called, whatever was last read is used.
     */
    private Placement place(Lab environment, RemoteServer requested, boolean hold, Credit credit, String self,
                            boolean queued, boolean cachedOnly) {
        ServerType wanted = serverTypeFor(environment);
        String kind = wanted == ServerType.PROXMOX ? "Proxmox node" : "Docker host";
        List<RemoteServer> open = requested != null ? List.of(requested) : remoteServerService.findAllServers().stream()
                .filter(server -> server.getServerType() == wanted && online(server) && !RemoteServerService.takesNoNewLabs(server))
                .toList();
        if (open.isEmpty()) {
            return Placement.refused("No " + kind + " is online and taking new labs for " + environment.getName()
                    + ". Check the servers.");
        }
        // Copies starting after this moment are seen by their holds below
        Instant snapshot = clock.instant();
        List<LabTracker> copies = labTrackerService.findAllLabTrackers();
        Map<String, List<LabTracker>> onHosts = wanted == ServerType.DOCKER_HOST ? containersByHost(copies) : Map.of();
        List<String> fixed = wanted == ServerType.DOCKER_HOST ? FixedSubnets.of(environment.getComposeContent()) : List.of();
        if (!fixed.isEmpty()) {
            Map<RemoteServer, String> clashes = new LinkedHashMap<>();
            for (RemoteServer server : open) {
                String clash = FixedSubnets.clash(environment, server, onHosts.getOrDefault(server.getId(), List.of()), self);
                if (clash != null) {
                    clashes.put(server, clash);
                }
            }
            if (requested != null && clashes.containsKey(requested)) {
                return Placement.refused(requested.getName() + " already runs a copy using subnet " + clashes.get(requested)
                        + ", and " + environment.getName() + " fixes an overlapping one in its compose file. Docker"
                        + " cannot run both on one host; pick another Docker host.");
            }
            if (!clashes.isEmpty() && clashes.size() == open.size()) {
                Map.Entry<RemoteServer, String> first = clashes.entrySet().iterator().next();
                return Placement.refused("Every Docker host taking new labs already runs a copy using a subnet "
                        + environment.getName() + " fixes in its compose file (" + first.getKey().getName() + ": "
                        + first.getValue() + "). Docker cannot run two on one host: stop a copy or add a Docker host.");
            }
            open = open.stream().filter(server -> !clashes.containsKey(server)).toList();
        }
        // Read outside the lock: this may call the nodes
        Map<RemoteServer, Templates> found = new HashMap<>();
        Map<RemoteServer, Fit> fits = new LinkedHashMap<>();
        for (RemoteServer server : open) {
            Templates read = !needsTemplates(environment, server) ? null : cachedOnly ? knownTemplates(server) : templates(server);
            if (read != null) {
                found.put(server, read);
            }
            Images loaded = !needsImages(environment, server) ? null
                    : cachedOnly ? knownImages(server, composeImages(environment)) : images(server, composeImages(environment));
            fits.put(server, fit(environment, server, read, loaded));
        }
        if (requested != null && fits.get(requested).fit() == EnvironmentFit.MISSING_IMAGES) {
            return Placement.refused(requested.getName() + " does not have " + String.join(", ",
                    fits.get(requested).missingImages()) + ", which " + environment.getName() + " needs. Load "
                    + (fits.get(requested).missingImages().size() == 1 ? "it" : "them") + " on the host; hosts never pull.");
        }
        Map<String, Set<Integer>> labVms = found.isEmpty() ? Map.of() : labVmsByServer(copies);
        Map<String, Double> cpusUp = cpusUp(copies, self);
        List<RemoteServer> candidates = open;

        synchronized (reservations) {
            prune(candidates);
            if (!fixed.isEmpty()) {
                // Copies admitted or starting, which the stored copies do not show yet
                Map<RemoteServer, String> starting = new LinkedHashMap<>();
                for (RemoteServer server : candidates) {
                    String clash = heldClash(server, fixed, self, snapshot);
                    if (clash != null) {
                        starting.put(server, clash);
                    }
                }
                if (requested != null && starting.containsKey(requested)) {
                    return Placement.refused(requested.getName() + " is already starting a copy using subnet "
                            + starting.get(requested) + ", and " + environment.getName() + " fixes an overlapping one in"
                            + " its compose file. Docker cannot run both on one host; pick another Docker host.");
                }
                if (!starting.isEmpty() && starting.size() == candidates.size()) {
                    Map.Entry<RemoteServer, String> first = starting.entrySet().iterator().next();
                    return Placement.refused("Every Docker host taking new labs already runs or is starting a copy using"
                            + " a subnet " + environment.getName() + " fixes in its compose file (" + first.getKey().getName()
                            + ": " + first.getValue() + "). Docker cannot run two on one host: stop a copy or add a Docker host.");
                }
                candidates = candidates.stream().filter(server -> !starting.containsKey(server)).toList();
            }
            Map<RemoteServer, Free> rooms = new LinkedHashMap<>();
            candidates.forEach(server -> rooms.put(server, room(environment, server, found.get(server),
                    labVms.getOrDefault(server.getId(), Set.of()), credit,
                    committedGb(onHosts.getOrDefault(server.getId(), List.of()), self),
                    cpusUp.getOrDefault(server.getId(), 0d), snapshot)));
            if (requested != null) {
                Free room = rooms.get(requested);
                if (!memoryFits(room)) {
                    return Placement.refused(requested.getName() + " does not have room for " + environment.getName()
                            + ": it needs " + gb(room.need()) + " and " + requested.getName() + " has "
                            + gb(usable(room)) + " free" + keptFree("") + "." + starting(rooms));
                }
                if (!cpuFits(room)) {
                    return Placement.refused(requested.getName() + " does not have the CPU for " + environment.getName()
                            + ": it needs " + cores(room.cpuNeed()) + " and " + requested.getName() + " has "
                            + cores(Math.max(0, room.cpuFree())) + " free" + overcommitted() + "." + starting(rooms));
                }
                return held(requested, room, hold, environment, fixed, self, queued);
            }
            List<RemoteServer> ready = candidates.stream().filter(server -> fits.get(server).fit() == EnvironmentFit.READY).toList();
            List<RemoteServer> roomy = ready.stream().filter(server -> fits(rooms.get(server))).toList();
            if (!roomy.isEmpty()) {
                RemoteServer best = roomy.stream().min(order(roomy, rooms)).orElseThrow();
                return held(best, rooms.get(best), hold, environment, fixed, self, queued);
            }
            List<RemoteServer> enoughMemory = ready.stream().filter(server -> memoryFits(rooms.get(server))).toList();
            if (!enoughMemory.isEmpty()) {
                RemoteServer most = enoughMemory.stream()
                        .max(Comparator.comparingDouble(server -> rooms.get(server).cpuFree())).orElseThrow();
                return Placement.refused("No " + kind + " has the CPU for " + environment.getName() + ": it needs "
                        + cores(rooms.get(most).cpuNeed()) + ", the most free is " + cores(Math.max(0, rooms.get(most).cpuFree()))
                        + " on " + most.getName() + overcommitted() + "." + starting(rooms));
            }
            if (!ready.isEmpty()) {
                RemoteServer most = ready.stream().max(Comparator.comparingDouble(server -> rooms.get(server).free())).orElseThrow();
                return Placement.refused("No " + kind + " has room for " + environment.getName() + ": it needs "
                        + gb(rooms.get(most).need()) + ", the most free is " + gb(usable(rooms.get(most))) + " on "
                        + most.getName() + keptFree(" on each") + "." + starting(rooms));
            }
            List<RemoteServer> unchecked = candidates.stream()
                    .filter(server -> fits.get(server).fit() == EnvironmentFit.UNKNOWN || fits.get(server).fit() == EnvironmentFit.NOT_READY)
                    .toList();
            if (!unchecked.isEmpty()) {
                RemoteServer best = unchecked.stream().min(order(unchecked, rooms)).orElseThrow();
                return held(best, rooms.get(best), hold, environment, fixed, self, queued);
            }
        }
        Fit closest = fits.values().stream()
                .min(Comparator.comparingInt(fit -> fit.missing().size() + fit.missingImages().size())).orElseThrow();
        RemoteServer server = fits.entrySet().stream().filter(entry -> entry.getValue() == closest)
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        if (closest.fit() == EnvironmentFit.MISSING_IMAGES) {
            return Placement.refused("No online Docker host has every image " + environment.getName() + " needs: "
                    + server.getName() + " is missing " + String.join(", ", closest.missingImages())
                    + ". Load them on a host; hosts never pull.");
        }
        return Placement.refused("No online " + kind + " has every template " + environment.getName() + " needs: "
                + server.getName() + " is missing " + ids(closest.missing()) + ".");
    }

    /**
     * What one copy reserves and about how many more fit: on each server taking new labs that has what the environment
     * needs, the fewer of its free memory and CPU over the copy's need, added up (one at most where the compose file
     * fixes a subnet, none where it clashes). Uses what is already known of the servers and never calls one; moreCopies
     * is null when a need, or whether a server has the templates or images, is not known.
     */
    public Estimate estimate(Lab environment) {
        ServerType wanted = serverTypeFor(environment);
        List<RemoteServer> open = remoteServerService.findAllServers().stream()
                .filter(server -> server.getServerType() == wanted && online(server) && !RemoteServerService.takesNoNewLabs(server))
                .toList();
        Instant snapshot = clock.instant();
        List<LabTracker> copies = labTrackerService.findAllLabTrackers();
        Map<String, List<LabTracker>> onHosts = wanted == ServerType.DOCKER_HOST ? containersByHost(copies) : Map.of();
        List<String> fixed = wanted == ServerType.DOCKER_HOST ? FixedSubnets.of(environment.getComposeContent()) : List.of();
        Map<String, Set<Integer>> labVms = labVmsByServer(copies);
        Map<String, Double> cpusUp = cpusUp(copies, null);
        Double memory = null;
        Double cpus = null;
        boolean known = true;
        long more = 0;
        synchronized (reservations) {
            prune(open);
            for (RemoteServer server : open) {
                Templates found = needsTemplates(environment, server) ? knownTemplates(server) : null;
                Images loaded = needsImages(environment, server) ? knownImages(server, composeImages(environment)) : null;
                EnvironmentFit fit = fit(environment, server, found, loaded).fit();
                if (fit != EnvironmentFit.READY) {
                    known &= fit == EnvironmentFit.MISSING_TEMPLATES || fit == EnvironmentFit.MISSING_IMAGES;
                    continue;
                }
                Free room = room(environment, server, found, labVms.getOrDefault(server.getId(), Set.of()), null,
                        committedGb(onHosts.getOrDefault(server.getId(), List.of()), null),
                        cpusUp.getOrDefault(server.getId(), 0d), snapshot);
                memory = memory != null ? memory : room.need();
                cpus = cpus != null ? cpus : room.cpuNeed();
                long fits = copiesFit(room);
                if (!fixed.isEmpty()) {
                    boolean clash = FixedSubnets.clash(environment, server, onHosts.getOrDefault(server.getId(), List.of()), null) != null
                            || heldClash(server, fixed, null, snapshot) != null;
                    fits = clash ? 0 : Math.min(fits, 1);
                }
                if (fits == Long.MAX_VALUE) {
                    known = false;
                } else {
                    more += fits;
                }
            }
        }
        if (memory == null || cpus == null) {
            Templates any = open.stream().map(server -> templates.get(server.getId()))
                    .filter(found -> found != null && found.problem() == null).findFirst().orElse(null);
            memory = memory != null ? memory : memoryNeed(environment, any);
            cpus = cpus != null ? cpus : cpuNeed(environment, any);
        }
        return new Estimate(round(memory), round(cpus), positive(environment.getMemoryGb()) || positive(environment.getCpuCores()),
                known ? (int) Math.min(more, Integer.MAX_VALUE) : null);
    }

    /** How many copies the server's free memory and CPU take; Long.MAX_VALUE when neither limits them. */
    long copiesFit(Free room) {
        long byMemory = !checkMemory || room.need() == null || room.need() <= 0 ? Long.MAX_VALUE
                : (long) Math.floor(usable(room) / room.need() + 1e-9);
        long byCpu = !checkCpu || room.cpuNeed() == null || room.cpuNeed() <= 0 || room.cpuFree() == null ? Long.MAX_VALUE
                : (long) Math.floor(Math.max(0, room.cpuFree()) / room.cpuNeed() + 1e-9);
        return Math.min(byMemory, byCpu);
    }

    private static Double round(Double value) {
        return value == null ? null : Math.round(value * 100) / 100d;
    }

    /** Most free memory first; when the need is unknown, fewest starts in progress first. */
    private static Comparator<RemoteServer> order(List<RemoteServer> servers, Map<RemoteServer, Free> rooms) {
        Comparator<RemoteServer> byFree = Comparator.comparingDouble(server -> -rooms.get(server).free());
        boolean sized = servers.stream().allMatch(server -> rooms.get(server).need() != null);
        return sized ? byFree : Comparator.<RemoteServer>comparingInt(server -> rooms.get(server).starting()).thenComparing(byFree);
    }

    private boolean fits(Free room) {
        return memoryFits(room) && cpuFits(room);
    }

    private boolean memoryFits(Free room) {
        return !checkMemory || room.need() == null || usable(room) >= room.need();
    }

    private boolean cpuFits(Free room) {
        return !checkCpu || room.cpuNeed() == null || room.cpuFree() == null || room.cpuFree() >= room.cpuNeed() - 1e-9;
    }

    private double usable(Free room) {
        return Math.max(0, room.free() - headroomGb);
    }

    private Placement held(RemoteServer server, Free room, boolean hold, Lab environment, List<String> subnets,
                           String self, boolean queued) {
        if (!hold) {
            return new Placement(server, null, null);
        }
        Reservation reservation = new Reservation(server.getId(),
                room.need() != null ? room.need() : 0, clock.instant());
        reservation.cpus = room.cpuNeed() != null ? room.cpuNeed() : 0;
        reservation.subnets = subnets;
        reservation.environmentName = environment.getName();
        reservation.trackerId = self;
        if (queued) {
            reservation.begunAt = null;
        }
        held(server.getId()).add(reservation);
        return new Placement(server, null, reservation);
    }

    /**
     * A subnet in {@code wanted} that a copy admitted or starting on the server fixes too, as "10.200.1.0/24 (Web Lab)";
     * null when none does. Starts that ended before {@code snapshot} show in the stored copies instead.
     */
    private String heldClash(RemoteServer server, List<String> wanted, String self, Instant snapshot) {
        for (Reservation reservation : reservations.getOrDefault(server.getId(), List.of())) {
            if (reservation.subnets.isEmpty() || (self != null && self.equals(reservation.trackerId))
                    || (reservation.finishedAt != null && !reservation.finishedAt.isAfter(snapshot))) {
                continue;
            }
            for (String theirs : reservation.subnets) {
                for (String mine : wanted) {
                    if (FixedSubnets.overlap(mine, theirs)) {
                        return theirs + " (" + reservation.environmentName + ")";
                    }
                }
            }
        }
        return null;
    }

    private List<Reservation> held(String serverId) {
        return reservations.computeIfAbsent(serverId, id -> new ArrayList<>());
    }

    /**
     * One environment's need on one server, and that server's free memory and CPU after starts in progress.
     * {@code committedGb}: the memory limits of the copies whose containers run on a Docker host. {@code cpusUp}: the
     * cores of the copies up there. Holds of starts that ended before {@code snapshot} count no CPU: their copies are up.
     */
    Free room(Lab environment, RemoteServer server, Templates found, Set<Integer> labVms, Credit credit,
              double committedGb, double cpusUp, Instant snapshot) {
        RemoteServerStats stats = server.getRemoteServerStats();
        double free = stats != null ? stats.getAvailableRam() : 0;
        if (server.getServerType() == ServerType.DOCKER_HOST && stats != null && stats.getTotalRam() > 0 && committedGb > 0) {
            // Running containers grow toward their limits; available memory only shows what they use now
            free = Math.min(free, stats.getTotalRam() - committedGb);
        }
        if (found != null && found.problem() == null) {
            free -= labVms.stream().mapToLong(vmid -> found.unclaimed().getOrDefault(vmid, 0L)).sum() / GIB;
        }
        boolean credited = active(credit, server);
        List<Reservation> held = reservations.getOrDefault(server.getId(), List.of()).stream()
                .filter(reservation -> !credited || !owns(credit.vmIds, reservation)).toList();
        free -= held.stream().mapToDouble(reservation -> holding(reservation, found)).sum();
        if (credited) {
            free += credited(credit, server, found, labVms);
        }
        Double cpuFree = null;
        if (stats != null && stats.getCpu() > 0) {
            cpuFree = stats.getCpu() * cpuOvercommit - cpusUp - held.stream()
                    .filter(reservation -> reservation.finishedAt == null || reservation.finishedAt.isAfter(snapshot))
                    .mapToDouble(reservation -> reservation.cpus).sum();
        }
        return new Free(memoryNeed(environment, found), free, held.size(), cpuNeed(environment, found), cpuFree);
    }

    /** GiB one copy reserves: its spec, else its templates' memory or its services' limits. Null when unknown. */
    Double memoryNeed(Lab environment, Templates found) {
        if (positive(environment.getMemoryGb())) {
            return environment.getMemoryGb();
        }
        if (environment.getLabType() == LabType.DOCKER_COMPOSE) {
            return composeNeed(environment);
        }
        return onProxmox(environment) ? templateSum(environment, found, Templates::memory, GIB) : null;
    }

    /** Cores one copy reserves: its spec, else its templates' vCPUs or its services' CPU limits. Null when unknown. */
    Double cpuNeed(Lab environment, Templates found) {
        if (positive(environment.getCpuCores())) {
            return environment.getCpuCores();
        }
        if (environment.getLabType() == LabType.DOCKER_COMPOSE) {
            return composeCpus(environment);
        }
        return onProxmox(environment) ? templateSum(environment, found, Templates::cpus, 1) : null;
    }

    /** The templates' figures added up, when the node lists every one with a figure. */
    private static Double templateSum(Lab environment, Templates found,
                                      java.util.function.Function<Templates, Map<Integer, ? extends Number>> figures,
                                      double unit) {
        if (found == null || found.problem() != null) {
            return null;
        }
        List<Integer> vmIds = environment.getVmIds() != null ? environment.getVmIds() : List.of();
        List<Double> sizes = vmIds.stream().map(id -> {
            Number size = figures.apply(found).get(id);
            return size != null ? size.doubleValue() : 0d;
        }).toList();
        return !sizes.isEmpty() && sizes.stream().allMatch(size -> size > 0)
                ? sizes.stream().mapToDouble(Double::doubleValue).sum() / unit : null;
    }

    private static boolean positive(Double value) {
        return value != null && value > 0;
    }

    /** GiB a copy's containers count on their Docker host: a Compose environment's spec, else its services' limits. */
    Double containerGb(Lab environment) {
        return environment.getLabType() == LabType.DOCKER_COMPOSE && positive(environment.getMemoryGb())
                ? environment.getMemoryGb() : composeNeed(environment);
    }

    /** Cores a copy's containers count on their Docker host, as {@link #containerGb}. */
    Double containerCpus(Lab environment) {
        return environment.getLabType() == LabType.DOCKER_COMPOSE && positive(environment.getCpuCores())
                ? environment.getCpuCores() : composeCpus(environment);
    }

    /** A Compose copy's cores: its services' CPU limits, a service without one at the configured default. */
    Double composeCpus(Lab environment) {
        String compose = environment.getComposeContent();
        if (compose == null || compose.isBlank()) {
            return null;
        }
        ComposeFacts.Cpus cpus = ComposeFacts.cpus(compose, dockerServiceDefaultCpus);
        return cpus.perService().isEmpty() ? null : cpus.total();
    }

    /**
     * Cores of the copies up on each server, by server id, except {@code self}: a VM or mixed copy's VMs on its node,
     * a Compose or mixed copy's containers on their Docker host. Paused copies count nothing.
     */
    private Map<String, Double> cpusUp(List<LabTracker> copies, String self) {
        Map<String, Double> byServer = new HashMap<>();
        for (LabTracker copy : copies) {
            Lab lab = copy.getLabStarted();
            if (lab == null || !EnvironmentStatuses.isUp(copy) || java.util.Objects.equals(copy.getId(), self)) {
                continue;
            }
            if (onProxmox(lab) && copy.getRemoteServer() != null) {
                Double cpus = cpuNeed(lab, templates.get(copy.getRemoteServer().getId()));
                if (cpus == null && copy.getVms() != null) {
                    cpus = (double) copy.getVms().stream().mapToInt(ProxmoxVM::getCpus).sum();
                }
                byServer.merge(copy.getRemoteServer().getId(), cpus != null ? cpus : 0, Double::sum);
            }
            RemoteServer host = FixedSubnets.containersOn(copy);
            if (host != null) {
                Double cpus = containerCpus(lab);
                byServer.merge(host.getId(), cpus != null ? cpus : 0, Double::sum);
            }
        }
        return byServer;
    }

    private boolean active(Credit credit, RemoteServer server) {
        return credit != null && credit.serverId.equals(server.getId())
                && (credit.tornDownAt == null || !credit.tornDownAt.plus(REFRESH_TIMEOUT).isBefore(clock.instant()));
    }

    /** A finished start of the copy with these VMs. */
    private static boolean owns(Set<Integer> vmIds, Reservation reservation) {
        return !reservation.vmIds.isEmpty() && !Collections.disjoint(reservation.vmIds, vmIds);
    }

    /** GiB a credit gives back: exactly what room() still counts for the torn-down copy, no more. */
    private static double credited(Credit credit, RemoteServer server, Templates found, Set<Integer> labVms) {
        boolean inStats = (credit.upSince == null || statsReadSince(server, credit.upSince))
                && (credit.tornDownAt == null || !statsReadSince(server, credit.tornDownAt));
        double gb = inStats ? credit.statsGb : 0;
        if (found != null && found.problem() == null) {
            // Taken off above while the node still lists the VMs; gone once it is read again
            gb += credit.vmIds.stream().filter(labVms::contains)
                    .mapToLong(vmid -> found.unclaimed().getOrDefault(vmid, 0L)).sum() / GIB;
        }
        return gb;
    }

    /** A Compose copy's memory: its services' limits, a service without one at the configured default. Null without a stored file. */
    Double composeNeed(Lab environment) {
        String compose = environment.getComposeContent();
        if (compose == null || compose.isBlank()) {
            return null;
        }
        ComposeFacts.Memory memory = ComposeFacts.memory(compose, dockerServiceDefaultBytes);
        return memory.perService().isEmpty() ? null : memory.totalBytes() / GIB;
    }

    /** GiB a hold still counts: all of it, until the node's VM list shows the started copy's VMs. */
    private static double holding(Reservation reservation, Templates found) {
        if (reservation.finishedAt == null || reservation.vmIds.isEmpty() || found == null || found.problem() != null
                || !found.readAt().isAfter(reservation.finishedAt) || !found.used().keySet().containsAll(reservation.vmIds)) {
            return reservation.gb;
        }
        // Their unclaimed memory counts as lab VMs now; what they use shows in the stats at the next read
        return reservation.vmIds.stream().mapToLong(vmid -> found.used().getOrDefault(vmid, 0L)).sum() / GIB;
    }

    /** Copies whose containers are deployed on each Docker host: a compose copy's server, a mixed copy's Docker host. */
    private static Map<String, List<LabTracker>> containersByHost(List<LabTracker> copies) {
        Map<String, List<LabTracker>> byHost = new HashMap<>();
        for (LabTracker tracker : copies) {
            RemoteServer host = FixedSubnets.containersOn(tracker);
            if (host != null) {
                byHost.computeIfAbsent(host.getId(), id -> new ArrayList<>()).add(tracker);
            }
        }
        return byHost;
    }

    /** GiB the running copies' memory limits add up to; a paused copy's containers are stopped and count nothing. */
    private double committedGb(List<LabTracker> copies, String self) {
        double total = 0;
        for (LabTracker copy : copies) {
            if (EnvironmentStatuses.isUp(copy) && !java.util.Objects.equals(copy.getId(), self)) {
                Double need = containerGb(copy.getLabStarted());
                total += need != null ? need : 0;
            }
        }
        return total;
    }

    /** The VMIDs of lab copies on each server: only their unclaimed memory counts against a node. */
    private static Map<String, Set<Integer>> labVmsByServer(List<LabTracker> copies) {
        Map<String, Set<Integer>> byServer = new HashMap<>();
        for (LabTracker tracker : copies) {
            if (tracker.getRemoteServer() != null && tracker.getVms() != null && tracker.getLabStatus() != LabStatus.DELETED) {
                tracker.getVms().forEach(vm -> byServer.computeIfAbsent(tracker.getRemoteServer().getId(), id -> new HashSet<>())
                        .add(vm.getVmid()));
            }
        }
        return byServer;
    }

    /** Ends holds whose memory the server's own numbers now show, and holds that outlived their start. */
    private void prune(List<RemoteServer> servers) {
        Instant now = clock.instant();
        for (RemoteServer server : servers) {
            List<Reservation> held = reservations.get(server.getId());
            if (held == null) {
                continue;
            }
            held.removeIf(reservation -> reservation.finishedAt == null
                    ? reservation.begunAt != null ? reservation.begunAt.plus(START_TIMEOUT).isBefore(now)
                    : reservation.at.plus(QUEUED_TIMEOUT).isBefore(now)
                    : reservation.finishedAt.plus(REFRESH_TIMEOUT).isBefore(now)
                    || readSince(server, reservation.finishedAt));
        }
    }

    /** Both the server's stats and, on a node, its VM list were read after the given moment. */
    private boolean readSince(RemoteServer server, Instant moment) {
        if (!statsReadSince(server, moment)) {
            return false;
        }
        if (server.getServerType() != ServerType.PROXMOX) {
            return true;
        }
        Templates found = templates.get(server.getId());
        return found != null && found.readAt().isAfter(moment);
    }

    private static boolean statsReadSince(RemoteServer server, Instant moment) {
        LocalDateTime updated = server.getRemoteServerStats() != null ? server.getRemoteServerStats().getUpdatedAt() : null;
        return updated != null && updated.atZone(ZoneId.systemDefault()).toInstant().isAfter(moment);
    }

    private String keptFree(String where) {
        return headroomGb > 0 ? " (keeping " + gb(headroomGb) + " free" + where + ")" : "";
    }

    private static String starting(Map<RemoteServer, Free> rooms) {
        int count = rooms.values().stream().mapToInt(Free::starting).sum();
        return count == 0 ? "" : " " + count + (count == 1 ? " start in progress or just finished still holds"
                : " starts in progress or just finished still hold") + " memory; try again in a minute.";
    }

    private String overcommitted() {
        return " (each core counts " + number(cpuOvercommit) + " times; lab machines are mostly idle)";
    }

    static String cores(double cores) {
        return number(cores) + (cores == 1 ? " core" : " cores");
    }

    private static String number(double value) {
        String text = String.format(Locale.ROOT, "%.1f", value);
        return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
    }

    static String gb(double gb) {
        String text = String.format(Locale.ROOT, "%.1f", gb);
        return (text.endsWith(".0") ? text.substring(0, text.length() - 2) : text) + " GB";
    }

    /** Drops a server's cached templates and images, after a check or an edit. */
    public void forget(String serverId) {
        templates.remove(serverId);
        images.remove(serverId);
    }

    /** The images a Compose environment's stored file uses. */
    static List<String> composeImages(Lab environment) {
        String compose = environment.getComposeContent();
        return compose == null || compose.isBlank() ? List.of() : DockerService.composeImages(compose);
    }

    Fit fit(Lab environment, RemoteServer server, Templates found) {
        return fit(environment, server, found, null);
    }

    Fit fit(Lab environment, RemoteServer server, Templates found, Images loaded) {
        // A mixed copy is placed by its VMs; its containers go to a Docker host when it starts
        boolean vm = onProxmox(environment);
        boolean compose = environment.getLabType() == LabType.DOCKER_COMPOSE;
        List<Integer> vmIds = environment.getVmIds() != null ? environment.getVmIds() : List.of();
        boolean rightType = (vm && server.getServerType() == ServerType.PROXMOX)
                || (compose && server.getServerType() == ServerType.DOCKER_HOST);
        if (!rightType) {
            return fit(environment, EnvironmentFit.WRONG_TYPE, List.of(), List.of(),
                    vm || compose ? (vm ? "VM environments run on Proxmox nodes" : "Compose environments run on Docker hosts")
                            : "Not supported yet");
        }
        if (vm && vmIds.isEmpty()) {
            return fit(environment, EnvironmentFit.NOT_READY, List.of(), List.of(), "No VM templates picked yet");
        }
        if (!online(server)) {
            return fit(environment, EnvironmentFit.OFFLINE, List.of(), List.of(), server.getName() + " is offline");
        }
        if (compose) {
            return composeFit(environment, loaded);
        }
        if (found == null || found.problem() != null) {
            return fit(environment, EnvironmentFit.UNKNOWN, List.of(), List.of(),
                    "Templates could not be read" + (found != null ? ": " + found.problem() : ""));
        }
        List<Template> present = vmIds.stream().filter(found.byId()::containsKey)
                .map(id -> new Template(id, found.byId().get(id))).toList();
        List<Integer> missing = vmIds.stream().filter(id -> !found.byId().containsKey(id)).toList();
        return missing.isEmpty()
                ? fit(environment, EnvironmentFit.READY, present, missing, null)
                : fit(environment, EnvironmentFit.MISSING_TEMPLATES, present, missing, "Missing " + ids(missing));
    }

    private static Fit fit(Lab environment, EnvironmentFit fit, List<Template> templates, List<Integer> missing, String note) {
        return new Fit(environment.getId(), environment.getName(), environment.getLabType(),
                LabService.isPublished(environment), fit, templates, missing, note);
    }

    private static Fit composeFit(Lab environment, Images loaded) {
        if (!environment.isReady()) {
            return fit(environment, EnvironmentFit.NOT_READY, List.of(), List.of(),
                    environment.getBlueprint() != null && !environment.getBlueprint().built()
                            ? "Its machines need building" : "Its compose file has not passed docker compose config yet");
        }
        List<String> wanted = composeImages(environment);
        if (wanted.isEmpty()) {
            return fit(environment, EnvironmentFit.READY, List.of(), List.of(), null);
        }
        if (loaded == null || loaded.problem() != null) {
            return imageFit(environment, EnvironmentFit.UNKNOWN, List.of(), List.of(),
                    "Images could not be read" + (loaded != null ? ": " + loaded.problem() : ""));
        }
        List<String> present = wanted.stream().filter(image -> Boolean.TRUE.equals(loaded.present().get(image))).toList();
        List<String> missing = wanted.stream().filter(image -> !Boolean.TRUE.equals(loaded.present().get(image))).toList();
        return missing.isEmpty()
                ? imageFit(environment, EnvironmentFit.READY, present, missing, null)
                : imageFit(environment, EnvironmentFit.MISSING_IMAGES, present, missing, "Missing " + String.join(", ", missing));
    }

    private static Fit imageFit(Lab environment, EnvironmentFit fit, List<String> images, List<String> missing, String note) {
        return new Fit(environment.getId(), environment.getName(), environment.getLabType(),
                LabService.isPublished(environment), fit, List.of(), List.of(), note, images, missing);
    }

    /** Whether the host has each image, from the cache when every one was asked about in the last minute. */
    Images images(RemoteServer server, Collection<String> wanted) {
        Instant now = clock.instant();
        Images cached = images.get(server.getId());
        boolean fresh = cached != null && cached.readAt().plus(TEMPLATE_TTL).isAfter(now);
        if (fresh && (cached.problem() != null || cached.present().keySet().containsAll(wanted))) {
            return cached;
        }
        Set<String> asked = new LinkedHashSet<>(wanted);
        if (fresh) {
            asked.addAll(cached.present().keySet());
        }
        Images read;
        try {
            var check = outside != null
                    ? outside.execute(status -> dockerHosts.client(server).checkImages(server, asked))
                    : dockerHosts.client(server).checkImages(server, asked);
            Map<String, Boolean> present = new LinkedHashMap<>();
            asked.forEach(image -> present.put(image, check != null && check.present().containsKey(image)));
            read = new Images(present, null, now);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not read the images on {}: {}", server.getName(), e.getMessage());
            read = new Images(Map.of(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), now);
        }
        images.put(server.getId(), read);
        return read;
    }

    /** What was last read of the node's templates, however old; never calls it. */
    private Templates knownTemplates(RemoteServer server) {
        Templates cached = templates.get(server.getId());
        return cached != null ? cached : new Templates(Map.of(), "Not read yet", clock.instant());
    }

    /** What was last read of the host's images, however old; never calls it. */
    private Images knownImages(RemoteServer server, Collection<String> wanted) {
        Images cached = images.get(server.getId());
        return cached != null && (cached.problem() != null || cached.present().keySet().containsAll(wanted))
                ? cached : new Images(Map.of(), "Not read yet", clock.instant());
    }

    Templates templates(RemoteServer server) {
        Instant now = clock.instant();
        Templates cached = templates.get(server.getId());
        if (cached != null && cached.readAt().plus(TEMPLATE_TTL).isAfter(now)) {
            return cached;
        }
        Templates read;
        try {
            Map<Integer, String> byId = new LinkedHashMap<>();
            Map<Integer, Long> memory = new HashMap<>();
            Map<Integer, Integer> cpus = new HashMap<>();
            Map<Integer, Long> used = new HashMap<>();
            Map<Integer, Long> unclaimed = new HashMap<>();
            Map<Integer, Long> onHost = new HashMap<>();
            List<ProxmoxVM> listed = outside != null
                    ? outside.execute(status -> proxmoxService.getVMs(server))
                    : proxmoxService.getVMs(server);
            for (ProxmoxVM vm : listed != null ? listed : List.<ProxmoxVM>of()) {
                if (vm.isTemplate()) {
                    byId.put(vm.getVmid(), vm.getName());
                    memory.put(vm.getVmid(), vm.getMaxmem());
                    cpus.put(vm.getVmid(), vm.getCpus());
                } else if ("running".equals(vm.getStatus())) {
                    used.put(vm.getVmid(), vm.getMem());
                    unclaimed.put(vm.getVmid(), Math.max(0, vm.getMaxmem() - vm.getMem()));
                    // Without memhost, at most what it is configured for
                    onHost.put(vm.getVmid(), vm.getMemhost() > 0 ? vm.getMemhost() : vm.getMaxmem());
                }
            }
            read = new Templates(byId, memory, cpus, used, unclaimed, onHost, null, now);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not read the templates on {}: {}", server.getName(), e.getMessage());
            read = new Templates(Map.of(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), now);
        }
        templates.put(server.getId(), read);
        return read;
    }

    public static boolean online(RemoteServer server) {
        return server.getRemoteServerStats() != null && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE;
    }

    static ServerType serverTypeFor(Lab environment) {
        return onProxmox(environment) ? ServerType.PROXMOX : ServerType.DOCKER_HOST;
    }

    static boolean onProxmox(Lab environment) {
        return environment.getLabType() == LabType.VIRTUAL_MACHINE || environment.getLabType() == LabType.MIXED;
    }

    private static String ids(List<Integer> ids) {
        return (ids.size() == 1 ? "template " : "templates ") + String.join(", ", ids.stream().map(String::valueOf).toList());
    }
}
