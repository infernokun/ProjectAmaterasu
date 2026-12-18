package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.exceptions.FileUploadException;
import com.infernokun.amaterasu.exceptions.LabReadinessException;
import com.infernokun.amaterasu.exceptions.ResourceInUseException;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.dto.LabRequest;
import com.infernokun.amaterasu.models.entities.*;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabFileChangeLog;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.models.LabBlueprint;
import com.infernokun.amaterasu.repositories.lab.LabFileChangeLogRepository;
import com.infernokun.amaterasu.repositories.lab.LabMachineFileRepository;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.services.alt.DockerHostClient.ComposeCheck;
import com.infernokun.amaterasu.utils.ComposeFacts;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.alt.LabComposeService;
import com.infernokun.amaterasu.services.alt.LabFileUploadService;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.accounts.CopyStartedEvent;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.TeamService;
import com.infernokun.amaterasu.services.entity.UserService;
import com.infernokun.amaterasu.services.entity.ctf.CTFEntityService;
import com.infernokun.amaterasu.services.metrics.AmaterasuMetrics;
import com.infernokun.amaterasu.websocket.LabTrackerBusyEvent;
import jakarta.transaction.Transactional;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

@Service
public class LabService extends BaseService {
    private final LabRepository labRepository;

    private final UserService userService;
    private final TeamService teamService;
    private final LabTrackerService labTrackerService;
    private final LabActionService labActionService;
    private final LabFileUploadService labFileUploadService;
    private final LabComposeService labComposeService;
    private final DockerHosts dockerHosts;
    private final LabFileChangeLogRepository labFileChangeLogRepository;

    private final AmaterasuConfig amaterasuConfig;
    private final LabActionGuard labActionGuard;
    private final CurrentUser currentUser;
    private final AuditService auditService;
    private final CTFEntityService ctfEntityService;
    private final ApplicationEventPublisher events;
    private final RoomRepository roomRepository;
    private final LabMachineFileRepository labMachineFileRepository;
    /** What placement counts for a Compose service without a memory limit. */
    @Value("${amaterasu.placement.docker-service-default-mb:256}")
    private long dockerServiceDefaultMb = 256;
    private ServerStarts serverStarts = new ServerStarts();
    /** What a player sees on a copy whose pause stopped only some of its machines. */
    public static final String PAUSE_UNFINISHED = "Pausing your copy did not finish";
    public static final String BUSY = "Another action is already running for this lab";
    public static final String NOTHING_TO_PAUSE = "Nothing to pause";

    private AmaterasuMetrics metrics = AmaterasuMetrics.detached();

    @org.springframework.beans.factory.annotation.Autowired
    public void setServerStarts(ServerStarts serverStarts) {
        this.serverStarts = serverStarts;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(AmaterasuMetrics metrics) {
        this.metrics = metrics;
    }

    public LabService(
            LabRepository labRepository, UserService userService,
            TeamService teamService, LabTrackerService labTrackerService,
            LabActionService labActionService, LabFileUploadService labFileUploadService,
            LabComposeService labComposeService, DockerHosts dockerHosts,
            LabFileChangeLogRepository labFileChangeLogRepository,
            AmaterasuConfig amaterasuConfig, LabActionGuard labActionGuard, CurrentUser currentUser,
            AuditService auditService, CTFEntityService ctfEntityService, ApplicationEventPublisher events,
            RoomRepository roomRepository, LabMachineFileRepository labMachineFileRepository) {
        this.labRepository = labRepository;
        this.userService = userService;
        this.teamService = teamService;
        this.labTrackerService = labTrackerService;
        this.labActionService = labActionService;
        this.labFileUploadService = labFileUploadService;
        this.labComposeService = labComposeService;
        this.dockerHosts = dockerHosts;
        this.labFileChangeLogRepository = labFileChangeLogRepository;
        this.amaterasuConfig = amaterasuConfig;
        this.labActionGuard = labActionGuard;
        this.currentUser = currentUser;
        this.auditService = auditService;
        this.ctfEntityService = ctfEntityService;
        this.events = events;
        this.roomRepository = roomRepository;
        this.labMachineFileRepository = labMachineFileRepository;
    }

    static String composeFileSlug(String name) {
        String slug = name.toLowerCase().replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        return slug.isEmpty() ? "lab" : slug;
    }

    public List<Lab> findAllLabs() {
        return labRepository.findAll();
    }

    public List<Lab> findPublishedLabs() {
        return labRepository.findAll().stream().filter(LabService::isPublished).toList();
    }

    public static boolean isPublished(Lab lab) {
        return Boolean.TRUE.equals(lab.getPublished());
    }

    /**
     * Makes a draft visible to teams. Only a lab that passed its checks can be published: a compose
     * file that a Docker host accepted, or VM templates.
     */
    public Lab publish(String id) {
        Lab lab = findLabById(id);
        if (isPublished(lab)) {
            return lab;
        }
        if (!lab.isReady()) {
            throw new IllegalStateException(lab.getName() + " is not ready yet. Validate it on a server first; "
                    + "compose labs turn ready once a Docker host accepts the file.");
        }
        lab.setPublished(true);
        lab.setUpdatedAt(LocalDateTime.now());
        Lab saved = labRepository.save(lab);
        auditService.record("LAB_PUBLISHED", "LAB", saved.getId(), saved.getName(), null, null);
        return saved;
    }

    /**
     * Turns a lab back into a draft. Refused while any team has it deployed, so no team loses a running
     * copy; teams that stopped it keep it in their list but cannot start it until it is published again.
     */
    public Lab unpublish(String id) {
        Lab lab = findLabById(id);
        if (!isPublished(lab)) {
            return lab;
        }
        // Authors' test copies run drafts anyway
        long deployed = labTrackerService.findByLabStarted(lab).stream()
                .filter(tracker -> !tracker.isTestCopy() && hasDeployment(tracker)).count();
        if (deployed > 0) {
            throw new ResourceInUseException(lab.getName() + " is deployed by " + deployed
                    + (deployed == 1 ? " team" : " teams") + ". They need to stop it before it goes back to draft.");
        }
        lab.setPublished(false);
        lab.setUpdatedAt(LocalDateTime.now());
        Lab saved = labRepository.save(lab);
        auditService.record("LAB_UNPUBLISHED", "LAB", saved.getId(), saved.getName(), null, "Back to draft");
        return saved;
    }

    public Lab findLabById(String id) {
        return labRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Lab " + id + " not found"));
    }

    public List<Lab> findByLabType(LabType labType) {
        return labRepository.findByLabType(labType);
    }

    public Lab createLab(Lab lab) {
        // Format the current date-time for a cleaner string (e.g., "2025-01-25T01:51:23")
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));

        // Construct the dockerFile name with cleaned-up name and timestamp
        lab.setDockerFile(composeFileSlug(lab.getName()) + "_" + timestamp + ".yml");
        lab.setReady(false);

        // Save the lab with the updated dockerFile name
        return labRepository.save(lab);
    }

    public Lab createLab(LabRequest labRequest, RemoteServer remoteServer) {
        requireValidLab(labRequest);
        Lab created = doCreateLab(labRequest, remoteServer);
        if (labRequest.getSharedConsolesForPlayers() != null) {
            created.setSharedConsolesForPlayers(labRequest.getSharedConsolesForPlayers());
            created = labRepository.save(created);
        }
        if (labRequest.getSecurityOnionDataset() != null && !labRequest.getSecurityOnionDataset().isBlank()) {
            applyDataset(created, labRequest.getSecurityOnionDataset());
            created = labRepository.save(created);
        }
        if (labRequest.getCopySpec() != null) {
            applyCopySpec(created, labRequest.getCopySpec());
            created = labRepository.save(created);
        }
        auditService.record("LAB_CREATED", "LAB", created.getId(), created.getName(), null,
                created.getLabType() + (remoteServer != null ? " on " + remoteServer.getName() : ""));
        return created;
    }

    private static void requireValidLab(LabRequest labRequest) {
        if (labRequest.getLabType() == null) {
            throw new IllegalArgumentException("Choose Docker Compose or Proxmox VM");
        }
        if (labRequest.getName() == null || labRequest.getName().isBlank()) {
            throw new IllegalArgumentException("Lab name required");
        }
        if (labRequest.getCapacity() < 1) {
            throw new IllegalArgumentException("A lab needs room for at least one team copy");
        }
        applyDataset(new Lab(), labRequest.getSecurityOnionDataset());
        if ((labRequest.getLabType() == LabType.VIRTUAL_MACHINE || labRequest.getLabType() == LabType.MIXED)
                && (labRequest.getVms() == null || labRequest.getVms().isEmpty())) {
            throw new IllegalArgumentException("Pick at least one VM template");
        }
        if (Boolean.TRUE.equals(labRequest.getMachines()) && labRequest.getLabType() != LabType.DOCKER_COMPOSE) {
            throw new IllegalArgumentException("Base machines run on a Docker host only");
        }
        if ((labRequest.getLabType() == LabType.DOCKER_COMPOSE || labRequest.getLabType() == LabType.MIXED)
                && !Boolean.TRUE.equals(labRequest.getMachines())
                && (labRequest.getDockerFile() == null || labRequest.getDockerFile().isBlank())) {
            throw new IllegalArgumentException("The compose file is empty");
        }
        requireValidLifetime(labRequest.getCopyLifetime());
        applyCopySpec(new Lab(), labRequest.getCopySpec());
    }

    static final double MAX_COPY_MEMORY_GB = 1024;
    static final double MAX_COPY_CPU_CORES = 256;

    /** null keeps the spec; a null or 0 figure derives it from the copy's machines. */
    static void applyCopySpec(Lab lab, LabRequest.CopySpec spec) {
        if (spec == null) {
            return;
        }
        lab.setMemoryGb(specValue(spec.memoryGb(), 0.1, MAX_COPY_MEMORY_GB, "Memory per copy goes from 0.1 to 1024 GB"));
        lab.setCpuCores(specValue(spec.cpuCores(), 0.1, MAX_COPY_CPU_CORES, "CPU per copy goes from 0.1 to 256 cores"));
    }

    private static Double specValue(Double value, double min, double max, String problem) {
        if (value == null || value == 0) {
            return null;
        }
        if (value.isNaN() || value < min || value > max) {
            throw new IllegalArgumentException(problem + "; leave it empty to count what the machines are configured for");
        }
        return Math.round(value * 100) / 100d;
    }

    static final int MAX_LIFETIME_MINUTES = 7 * 24 * 60;
    static final int MAX_EXTENSIONS = 100;

    private static void requireValidLifetime(LabRequest.CopyLifetime lifetime) {
        if (lifetime == null) {
            return;
        }
        for (Integer minutes : new Integer[]{lifetime.lifetimeMinutes(), lifetime.idlePauseMinutes(), lifetime.extendMinutes()}) {
            if (minutes != null && (minutes < 0 || minutes > MAX_LIFETIME_MINUTES)) {
                throw new IllegalArgumentException("Copy time limits go from 1 minute to 7 days; leave one empty for none");
            }
        }
        if (lifetime.maxExtensions() != null && (lifetime.maxExtensions() < 0 || lifetime.maxExtensions() > MAX_EXTENSIONS)) {
            throw new IllegalArgumentException("A copy can be extended at most " + MAX_EXTENSIONS + " times");
        }
    }

    /** Copies started from now on use these; running ones keep their deadline unless the limit is removed. */
    private static void applyLifetime(Lab lab, LabRequest.CopyLifetime lifetime) {
        if (lifetime == null) {
            return;
        }
        lab.setCopyLifetimeMinutes(CopyLifetimes.positive(lifetime.lifetimeMinutes()));
        lab.setIdlePauseMinutes(CopyLifetimes.positive(lifetime.idlePauseMinutes()));
        lab.setExtendMinutes(CopyLifetimes.positive(lifetime.extendMinutes()));
        lab.setMaxExtensions(CopyLifetimes.positive(lifetime.maxExtensions()));
    }

    private static final java.util.regex.Pattern DATASET = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9-]{1,62}");

    /** null keeps the dataset, blank removes it; otherwise it must be a name the Security Onion agent accepts. */
    static void applyDataset(Lab lab, String dataset) {
        if (dataset == null) {
            return;
        }
        String name = dataset.trim();
        if (!name.isEmpty() && !DATASET.matcher(name).matches()) {
            throw new IllegalArgumentException("A Security Onion dataset name is 2-63 lowercase letters, digits and dashes");
        }
        lab.setSecurityOnionDataset(name.isEmpty() ? null : name);
    }

    /** Edits a lab's details. Compose files change through uploadLabFile. */
    public Lab editLab(String id, LabRequest changes) {
        Lab lab = findLabById(id);
        if (changes.getName() != null) {
            if (changes.getName().isBlank()) {
                throw new IllegalArgumentException("Lab name required");
            }
            lab.setName(changes.getName().trim());
        }
        if (changes.getDescription() != null) {
            lab.setDescription(changes.getDescription());
        }
        if (changes.getVersion() != null) {
            lab.setVersion(changes.getVersion());
        }
        if (changes.getCapacity() > 0) {
            lab.setCapacity(changes.getCapacity());
        }
        if ((lab.getLabType() == LabType.VIRTUAL_MACHINE || lab.getLabType() == LabType.MIXED) && changes.getVms() != null && !changes.getVms().isEmpty()) {
            lab.setVmIds(new ArrayList<>(changes.getVms()));
        }
        requireValidLifetime(changes.getCopyLifetime());
        applyLifetime(lab, changes.getCopyLifetime());
        applyDataset(lab, changes.getSecurityOnionDataset());
        applyCopySpec(lab, changes.getCopySpec());
        if (changes.getSharedConsolesForPlayers() != null) {
            lab.setSharedConsolesForPlayers(changes.getSharedConsolesForPlayers());
        }
        lab.setUpdatedAt(LocalDateTime.now());
        Lab saved = labRepository.save(lab);
        auditService.record("LAB_UPDATED", "LAB", saved.getId(), saved.getName(), null, null);
        return saved;
    }

    private Lab doCreateLab(LabRequest labRequest, RemoteServer remoteServer) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));

        Lab newLab = null;

        switch (labRequest.getLabType()) {
            case DOCKER_COMPOSE, MIXED -> {

                newLab = Lab.builder()
                        .name(labRequest.getName())
                        .description(labRequest.getDescription())
                        .labType(labRequest.getLabType())
                        .ready(false)
                        .dockerFile(composeFileSlug(labRequest.getName()) + "_" + timestamp + ".yml")
                        .version(labRequest.getVersion())
                        .capacity(labRequest.getCapacity())
                        .vmIds(labRequest.getLabType() == LabType.MIXED ? labRequest.getVms() : new ArrayList<>())
                        .build();
                newLab.setCreatedBy(labRequest.getCreatedBy());
                applyLifetime(newLab, labRequest.getCopyLifetime());
                boolean machines = Boolean.TRUE.equals(labRequest.getMachines());
                if (machines) {
                    newLab.setBlueprint(new LabBlueprint());
                }
                Lab savedLab = labRepository.save(newLab);
                if (!machines) {
                    uploadLabFile(savedLab.getId(), labRequest.getDockerFile(), remoteServer);
                }

                LabFileChangeLog labFileChangeLog = new LabFileChangeLog(savedLab);
                labFileChangeLog.setUpdatedAt(LocalDateTime.now().minusYears(10));
                labFileChangeLogRepository.save(labFileChangeLog);

                return savedLab;
            }
            case KUBERNETES -> throw new RuntimeException("Kube! Coming one day....");
            case VIRTUAL_MACHINE -> {
                newLab = Lab.builder()
                        .name(labRequest.getName())
                        .description(labRequest.getDescription())
                        .labType(labRequest.getLabType())
                        .ready(true)
                        .version(labRequest.getVersion())
                        .capacity(labRequest.getCapacity())
                        .vmIds(labRequest.getVms())
                        .status(LabStatus.ACTIVE)
                        .build();
                newLab.setCreatedBy(labRequest.getCreatedBy());
                applyLifetime(newLab, labRequest.getCopyLifetime());
                return labRepository.save(newLab);
            }
            case DOCKER_CONTAINER -> throw new RuntimeException("Docker Container! Coming one day....");
            default -> {
                throw new RuntimeException("Coming one day....");
            }
        }
    }

    public List<Lab> createManyLabs(List<Lab> labs) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));

        for (Lab lab : labs) {
            lab.setDockerFile(composeFileSlug(lab.getName()) + "_" + timestamp + ".yml");
            lab.setPublished(false);
        }
        return labRepository.saveAll(labs);
    }

    public Lab updateLab(Lab updatedLabData) {
        findLabById(updatedLabData.getId());
        updatedLabData.setUpdatedAt(LocalDateTime.now());
        return labRepository.save(updatedLabData);
    }

    public String uploadLabFile(String labId, String content, RemoteServer remoteServer) {
        Lab lab = findLabById(labId);

        if (lab.getBlueprint() != null) {
            throw new IllegalArgumentException(lab.getName() + " is built from base machines; Amaterasu writes its compose file when it is built");
        }
        switch (lab.getLabType()) {
            case DOCKER_COMPOSE, MIXED -> {
                labFileUploadService.uploadDockerComposeFile(lab, content);
                if (remoteServer == null || remoteServer.getServerType() != ServerType.DOCKER_HOST) {
                    return "Saved. It is checked on a Docker host within a minute.";
                }
                ComposeCheck check = checkCompose(labId, remoteServer);
                return check.valid() ? "Saved and accepted by " + remoteServer.getName() + "."
                        : "Saved, but " + remoteServer.getName() + " does not accept it: " + String.join("; ", check.errors());
            }
            case DOCKER_CONTAINER -> {
                throw new FileUploadException("coming one day...");
            }
            default -> throw new FileUploadException("Lab type not implemented...");
        }
    }

    /**
     * Lab actions (start, pause, stop, delete, move) run outside any transaction (the class is otherwise transactional
     * through BaseService): a transaction holds its database connection from begin to end, and the servers may take
     * minutes. Each read and save commits on its own; callers must not open a transaction around them either.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult startLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer) {
        return startLab(labId, userId, labTrackerId, remoteServer, true);
    }

    /** {@code checked} false: a start without a caller, such as a player's copy admitted from the waiting line. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult startLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer,
                                    boolean checked) {
        String trackerKey = labTrackerId == null || labTrackerId.isBlank() ? null : labTrackerId;
        boolean paused = trackerKey != null && labTrackerService.findLabTrackerById(trackerKey)
                .map(tracker -> tracker.getLabStatus() == LabStatus.PAUSED).orElse(false);
        if (!labActionGuard.tryAcquire(trackerKey, paused ? LabActionGuard.RESUMING : LabActionGuard.STARTING)) {
            return new LabActionResult(false, null, "Another action is already running for this lab");
        }
        announceBusy(trackerKey);
        try {
            return audited("LAB_STARTED", "Start", doStartLab(labId, userId, labTrackerId, remoteServer, checked), labTrackerId);
        } finally {
            labActionGuard.release(trackerKey);
            announceBusy(trackerKey);
        }
    }

    /** Tells open views a tracker's action started or ended; LabActionGuard holds which one. */
    private void announceBusy(String trackerId) {
        if (trackerId != null) {
            labTrackerService.findLabTrackerById(trackerId)
                    .ifPresent(tracker -> events.publishEvent(new LabTrackerBusyEvent(tracker)));
        }
    }

    private LabActionResult doStartLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer,
                                       boolean checked) {
        LOGGER.info("lab id {} user id {}, lab tracker id {}", labId, userId, labTrackerId);

        Lab lab = findLabById(labId);
        // A lab started from the catalog has no tracker yet
        Optional<LabTracker> existing = (labTrackerId == null || labTrackerId.isBlank()
                ? Optional.<LabTracker>empty() : labTrackerService.findLabTrackerById(labTrackerId))
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED);
        boolean test = existing.map(LabTracker::isTestCopy).orElse(false);
        // Authors try drafts in test copies; those only need the environment built
        if (test && !lab.isReady()) {
            return new LabActionResult(false, existing.get(), lab.getName() + " is not built yet. Build it before trying it.");
        }
        if (!test && !isPublished(lab)) {
            return new LabActionResult(false, null, lab.getName() + " is a draft. Its authors need to publish it before teams can start it.");
        }
        // Starts without a caller may come from the schedule, with no user behind them
        User user = checked ? this.userService.findUserById(userId) : userRepositoryLookup(userId);

        if (checked) {
            existing.ifPresent(currentUser::requireTrackerControl);
        }
        // Only admins start a new copy straight from the catalog
        if (existing.isEmpty() && (!checked || !currentUser.isAdmin())) {
            throw new AccessDeniedException("Only admins start a new copy of " + lab.getName());
        }
        // A shared copy belongs to its lab, the solo copy to players without a team and a player's copy to them
        boolean ownerless = existing.map(tracker -> tracker.isShared() || tracker.isSolo() || tracker.isPlayerCopy()
                || tracker.isTestCopy()).orElse(false);
        Team userTeam = ownerless ? null : existing.map(LabTracker::getLabOwner).orElse(user != null ? user.getTeam() : null);
        if (!ownerless && userTeam == null) {
            return new LabActionResult(false, null, "Pick a team to start this copy for");
        }
        LabTracker labTracker = existing.orElseGet(() -> LabTracker.builder()
                .labStarted(lab)
                .labOwner(userTeam)
                .build());

        // A lab that still has containers or VMs must be resumed where it lives
        if (labTracker.getRemoteServer() != null && hasDeployment(labTracker)
                && !labTracker.getRemoteServer().getId().equals(remoteServer.getId())) {
            return new LabActionResult(false, labTracker, "Lab is deployed on " + labTracker.getRemoteServer().getName()
                    + ". Resume it there or stop it before moving to " + remoteServer.getName() + ".");
        }
        RemoteServer server = hasDeployment(labTracker) ? LabTrackerService.serverFor(labTracker, remoteServer) : remoteServer;

        // Resuming a paused lab is not a new deployment, so it still works on a server taking no new labs
        if (!hasDeployment(labTracker) && RemoteServerService.takesNoNewLabs(server)) {
            return new LabActionResult(false, labTracker, noNewLabsMessage(server));
        }

        if (server.getRemoteServerStats() == null || server.getRemoteServerStats().getStatus() != LabStatus.ACTIVE) {
            return new LabActionResult(false, labTracker, server.getName() + " is not ACTIVE!");
        }

        // Player copies are limited by their lab's maxPlayerCopies instead, where paused ones do not count
        // Test copies only need room on a server
        if (!labTracker.isPlayerCopy() && !labTracker.isTestCopy() && !usesCapacity(labTracker)
                && lab.getCapacity() != null && lab.getCapacity() > 0) {
            long inUse = labTrackerService.findByLabStarted(lab).stream()
                    .filter(tracker -> !tracker.isPlayerCopy() && !tracker.isTestCopy() && usesCapacity(tracker)).count();
            if (inUse >= lab.getCapacity()) {
                return new LabActionResult(false, labTracker,
                        lab.getName() + " is at capacity (" + lab.getCapacity() + " running)");
            }
        }

        labTracker.setRemoteServer(server);
        boolean fresh = !hasDeployment(labTracker);
        // Committed before the server is called, so a restart mid-start leaves a copy that boot marks FAILED
        labTracker.setStartingSince(Instant.now());
        if (labTracker.getId() == null) {
            labTracker = labTrackerService.createLabTracker(labTracker);
        } else {
            labTrackerService.markStarting(labTracker.getId(), server, labTracker.getStartingSince());
        }

        LabTracker starting = labTracker;
        Instant startedAt = labTracker.getStartingSince();
        // A place on the server first, so starts from every path together never flood one node
        LabActionResult labActionResult = serverStarts.around(server.getId(),
                () -> remote(starting, () -> labActionService.startLab(starting, server)));
        if (labActionResult.getLabTracker() == null) {
            labActionResult.setLabTracker(labTracker);
        }

        LabTracker resultTracker = labActionResult.getLabTracker();
        resultTracker.setStartingSince(null);
        resultTracker.setUpdatedBy(user != null ? user.getId() : userId);
        resultTracker.setLabStatus(labActionResult.isSuccessful() ? LabStatus.ACTIVE : LabStatus.FAILED);

        if (resultTracker.getLabStatus() == LabStatus.ACTIVE && resultTracker.getServices() != null
                && resultTracker.getServices().stream().anyMatch(service -> !"running".equals(service.getState()))) {
            resultTracker.setLabStatus(LabStatus.DEGRADED);
        }
        if (labActionResult.isSuccessful()) {
            CopyLifetimes.started(resultTracker, fresh, Instant.now());
        } else {
            CopyLifetimes.stopped(resultTracker, null);
        }

        try {
            resultTracker = labTrackerService.updateLabTracker(resultTracker);
            labActionResult.setLabTracker(resultTracker);
        } catch (Exception e) {
            LOGGER.warn("Could not save the start of lab tracker {}: {}", resultTracker.getId(), e.getMessage());
            try {
                labTrackerService.markFailed(resultTracker.getId());
            } catch (RuntimeException again) {
                LOGGER.warn("Could not mark lab tracker {} failed: {}", resultTracker.getId(), again.getMessage());
            }
            labActionResult.setSuccessful(false);
            metrics.labStart(lab, server, LabStatus.FAILED, fresh, resultTracker.isTestCopy(), startedAt);
            return labActionResult;
        }
        metrics.labStart(lab, server, resultTracker.getLabStatus(), fresh, resultTracker.isTestCopy(), startedAt);

        if (labActionResult.isSuccessful()) {
            events.publishEvent(new CopyStartedEvent(resultTracker.getId()));
        }

        if (userTeam != null && !userTeam.getTeamActiveLabs().contains(resultTracker.getId())) {
            try {
                // Read again: the start took a while and the team may have changed meanwhile
                Team team = teamService.findTeamById(userTeam.getId());
                if (!team.getTeamActiveLabs().contains(resultTracker.getId())) {
                    team.getTeamActiveLabs().add(resultTracker.getId());
                    teamService.updateTeam(team);
                }
            } catch (Exception e) {
                labActionResult.setSuccessful(false);
                return labActionResult;
            }
        }
        return labActionResult;
    }

    /** Calls the servers; an exception counts as a failed result, so the copy's status is still saved. */
    private LabActionResult remote(LabTracker tracker, Supplier<LabActionResult> call) {
        try {
            LabActionResult result = call.get();
            return result != null ? result : new LabActionResult(false, tracker, "The server gave no result");
        } catch (RuntimeException e) {
            LOGGER.warn("Lab action on lab tracker {} failed: {}", tracker.getId(), e.getMessage());
            return new LabActionResult(false, tracker, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private User userRepositoryLookup(String userId) {
        try {
            return userId == null || AuditService.SYSTEM.equals(userId) ? null : userService.findUserById(userId);
        } catch (ResourceNotFoundException e) {
            return null;
        }
    }

    /** Brings the lab down but keeps its containers or VM disks. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult pauseLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer) {
        return pauseLab(labId, userId, labTrackerId, remoteServer, true);
    }

    /** {@code checked} false: a pause without a caller, such as Pause lab from the schedule. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult pauseLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer,
                                    boolean checked) {
        String trackerKey = labTrackerId == null || labTrackerId.isBlank() ? null : labTrackerId;
        if (!labActionGuard.tryAcquire(trackerKey, LabActionGuard.PAUSING)) {
            return new LabActionResult(false, null, "Another action is already running for this lab");
        }
        announceBusy(trackerKey);
        try {
            return audited("LAB_PAUSED", "Pause", doPauseLab(labId, userId, labTrackerId, remoteServer, checked), labTrackerId);
        } finally {
            labActionGuard.release(trackerKey);
            announceBusy(trackerKey);
        }
    }

    private LabActionResult doPauseLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer,
                                       boolean checked) {
        LOGGER.info("Pausing lab {} by user {} with lab tracker {}", labId, userId, labTrackerId);
        LabTracker labTracker = activeTracker(labTrackerId, checked);
        if (labTracker == null) {
            return new LabActionResult(false, null, "This lab could not be found.");
        }
        RemoteServer server = LabTrackerService.serverFor(labTracker, remoteServer);
        if (server == null) {
            return new LabActionResult(false, labTracker, "This lab is not deployed on a server, so there is nothing to pause");
        }
        LabActionResult result = remote(labTracker, () -> labActionService.pauseLab(labTracker, server));
        return saveResult(result, labTracker, userId, LabStatus.PAUSED);
    }

    /**
     * The janitor's pause: no caller and no transaction, so a failing server rolls nothing back. {@code reasonFor}
     * rechecks the stored copy once it is held and returns null when it no longer has to pause.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult autoPause(String labTrackerId, Function<LabTracker, String> reasonFor) {
        return autoPause(labTrackerId, reasonFor, true);
    }

    /** {@code reportFailure} false: a failure is not audited again, as when the last try failed the same way. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult autoPause(String labTrackerId, Function<LabTracker, String> reasonFor, boolean reportFailure) {
        if (!labActionGuard.tryAcquire(labTrackerId, LabActionGuard.PAUSING)) {
            return new LabActionResult(false, null, BUSY);
        }
        String reason = null;
        LabActionResult result = null;
        LabTracker labTracker = null;
        try {
            labTracker = labTrackerService.findLabTrackerById(labTrackerId)
                    .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED).orElse(null);
            reason = labTracker == null || labTracker.getRemoteServer() == null ? null : reasonFor.apply(labTracker);
            if (reason == null) {
                return new LabActionResult(false, labTracker, NOTHING_TO_PAUSE);
            }
            announceBusy(labTrackerId);
            LOGGER.info("Pausing lab tracker {}: {}", labTrackerId, reason);
            LabTracker held = labTracker;
            result = saveResult(remote(held, () -> labActionService.pauseLab(held, held.getRemoteServer())), labTracker,
                    AuditService.SYSTEM, LabStatus.PAUSED, reason);
            return result;
        } finally {
            labActionGuard.release(labTrackerId);
            if (reason != null) {
                announceBusy(labTrackerId);
                if (reportFailure || (result != null && result.isSuccessful())) {
                    auditAutoPause(result, labTracker, reason);
                }
            }
        }
    }

    private void auditAutoPause(LabActionResult result, LabTracker tracker, String reason) {
        String teamId = tracker.getLabOwner() != null ? tracker.getLabOwner().getId() : null;
        String server = tracker.getRemoteServer() != null ? tracker.getRemoteServer().getName() : null;
        if (result != null && result.isSuccessful()) {
            auditService.record("LAB_AUTO_PAUSED", "LAB_TRACKER", tracker.getId(), labName(tracker), teamId,
                    reason + (server != null ? " on " + server : ""));
        } else {
            String output = result == null || result.getOutput() == null || result.getOutput().isBlank() ? "no output" : result.getOutput();
            auditService.record("LAB_ACTION_FAILED", "LAB_TRACKER", tracker.getId(), labName(tracker), teamId,
                    "Automatic pause failed" + (server != null ? " on " + server : "") + " (" + reason + "): " + output);
        }
    }

    /**
     * Pushes a running copy's automatic pause back by its lab's extend step. Players extend their team's or the
     * solo copy they work in; a shared copy, and any other, only by the lab's facilitators and admins.
     */
    public LabTracker extend(String labTrackerId) {
        LabTracker labTracker = labTrackerService.findLabTrackerById(labTrackerId)
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED)
                .orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        if (!(labTracker.isShared() ? currentUser.canControl(labTracker) : currentUser.canAccess(labTracker))) {
            throw new AccessDeniedException("Only this copy's players and the lab's facilitators extend it");
        }
        if (!labActionGuard.tryAcquire(labTrackerId)) {
            throw new ResourceInUseException("Another action is already running for this lab");
        }
        try {
            // Read again under the guard: the janitor may have paused it meanwhile
            LabTracker tracker = labTrackerService.findLabTrackerById(labTrackerId).orElse(labTracker);
            String refused = CopyLifetimes.cannotExtend(tracker);
            if (refused != null) {
                throw new IllegalStateException(refused);
            }
            CopyLifetimes.extend(tracker, Instant.now());
            tracker.setUpdatedBy(currentUser.id());
            LabTracker saved = labTrackerService.updateLabTracker(tracker);
            Lab lab = saved.getLabStarted();
            auditService.record("LAB_EXTENDED", "LAB_TRACKER", saved.getId(), labName(saved),
                    saved.getLabOwner() != null ? saved.getLabOwner().getId() : null,
                    "By " + CopyLifetimes.duration(lab.getExtendMinutes()) + "; " + saved.getExtensionsUsed() + " of "
                            + lab.getMaxExtensions() + (lab.getMaxExtensions() == 1 ? " extend" : " extends"));
            return saved;
        } finally {
            labActionGuard.release(labTrackerId);
        }
    }

    /** Removes the lab's containers or VMs. The tracker stays with the team and the next start is a fresh copy. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult stopLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer) {
        return stopLab(labId, userId, labTrackerId, remoteServer, true);
    }

    /** {@code checked} false: a stop without a caller, such as Stop lab at closesAt or a copy nobody owns now. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult stopLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer,
                                   boolean checked) {
        String trackerKey = labTrackerId == null || labTrackerId.isBlank() ? null : labTrackerId;
        if (!labActionGuard.tryAcquire(trackerKey, LabActionGuard.STOPPING)) {
            return new LabActionResult(false, null, "Another action is already running for this lab");
        }
        announceBusy(trackerKey);
        try {
            return audited("LAB_STOPPED", "Stop", doStopLab(labId, userId, labTrackerId, remoteServer, checked), labTrackerId);
        } finally {
            labActionGuard.release(trackerKey);
            announceBusy(trackerKey);
        }
    }

    private LabActionResult doStopLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer,
                                      boolean checked) {
        LOGGER.info("Stopping lab {} by user {} with lab tracker {}", labId, userId, labTrackerId);
        LabTracker labTracker = activeTracker(labTrackerId, checked);
        if (labTracker == null) {
            return new LabActionResult(false, null, "This lab could not be found.");
        }
        RemoteServer server = LabTrackerService.serverFor(labTracker, remoteServer);
        // Nothing can be deployed without a server, so there is nothing to tear down
        LabActionResult result = server == null
                ? new LabActionResult(true, labTracker, "Nothing was deployed")
                : remote(labTracker, () -> labActionService.teardownLab(labTracker, server));
        return saveResult(result, labTracker, userId, LabStatus.STOPPED);
    }

    /** Tears the lab down and removes it from the team. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult deleteLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer) {
        String trackerKey = labTrackerId == null || labTrackerId.isBlank() ? null : labTrackerId;
        if (!labActionGuard.tryAcquire(trackerKey, LabActionGuard.REMOVING)) {
            return new LabActionResult(false, null, "Another action is already running for this lab");
        }
        announceBusy(trackerKey);
        try {
            return audited("LAB_DELETED", "Delete", doDeleteLab(labId, userId, labTrackerId, remoteServer), labTrackerId);
        } finally {
            labActionGuard.release(trackerKey);
            announceBusy(trackerKey);
        }
    }

    private LabActionResult doDeleteLab(String labId, String userId, String labTrackerId, RemoteServer remoteServer) {
        LOGGER.info("Deleting lab {} by user {} with lab tracker {}", labId, userId, labTrackerId);
        LabTracker labTracker = activeTracker(labTrackerId, true);
        if (labTracker == null) {
            return new LabActionResult(false, null, "This lab could not be found.");
        }
        Team team = labTracker.getLabOwner() != null ? labTracker.getLabOwner() : userService.findUserById(userId).getTeam();
        if (team == null) {
            return new LabActionResult(false, labTracker, "Lab has no team");
        }

        RemoteServer server = LabTrackerService.serverFor(labTracker, remoteServer);
        LabActionResult result = server == null
                ? new LabActionResult(true, labTracker, "Nothing was deployed")
                : remote(labTracker, () -> labActionService.teardownLab(labTracker, server));
        if (result.getLabTracker() == null) {
            result.setLabTracker(labTracker);
        }
        if (!result.isSuccessful()) {
            labTracker.setLabStatus(LabStatus.FAILED);
            labTrackerService.updateLabTracker(labTracker);
            LOGGER.warn("Lab deletion failed for lab {}: {}", labId, result.getOutput());
            return result;
        }

        markDeleted(labTracker, team, userId);
        return result;
    }

    /**
     * Removes a lab from the team. Anything still deployed is torn down first so nothing is left
     * running without a tracker.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabTracker deleteLabFromTeam(String labId, String userId, String labTrackerId) {
        LabTracker labTracker = labTrackerService.findLabTrackerById(labTrackerId)
                .orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        // Admins remove any team's copy, so the team is the copy's, not the caller's
        Team userTeam = labTracker.getLabOwner();
        if (userTeam == null) {
            throw new ResourceNotFoundException("Lab not found in a team!");
        }

        if (hasDeployment(labTracker) && labTracker.getRemoteServer() != null) {
            LabActionResult result = labActionService.teardownLab(labTracker, labTracker.getRemoteServer());
            if (!result.isSuccessful()) {
                throw new IllegalStateException("Could not tear down the lab before removing it: " + result.getOutput());
            }
        }

        LabTracker removed = markDeleted(labTracker, userTeam, userId);
        auditService.record("LAB_DELETED", "LAB_TRACKER", removed.getId(), labName(removed), userTeam.getId(),
                "Removed from the team");
        return removed;
    }

    /**
     * Moves a team's lab to another server. A lab that is not deployed only changes where it starts
     * next. A deployed one is torn down where it is and started fresh on the new server, so the
     * caller has to confirm with startFresh; its current containers or VMs and their data are lost.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult moveLab(String labTrackerId, RemoteServer target, boolean startFresh) {
        return moveLab(labTrackerId, target, startFresh, false);
    }

    /**
     * As above; with leaveBehind, a copy whose server is offline is not torn down there. Its VMs or
     * containers are forgotten, recorded in the audit log for an admin to delete once the server is back.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult moveLab(String labTrackerId, RemoteServer target, boolean startFresh, boolean leaveBehind) {
        LabTracker labTracker = labTrackerService.findLabTrackerById(labTrackerId)
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED)
                .orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        RemoteServer source = labTracker.getRemoteServer();
        String name = labName(labTracker);
        String teamId = labTracker.getLabOwner() != null ? labTracker.getLabOwner().getId() : null;

        if (source != null && source.getId().equals(target.getId())) {
            throw new IllegalArgumentException(name + " is already on " + target.getName());
        }
        LabType type = labTracker.getLabStarted() != null ? labTracker.getLabStarted().getLabType() : null;
        boolean onProxmox = type == LabType.VIRTUAL_MACHINE || type == LabType.MIXED;
        if (type == LabType.DOCKER_COMPOSE && target.getServerType() != ServerType.DOCKER_HOST
                || onProxmox && target.getServerType() != ServerType.PROXMOX) {
            throw new IllegalArgumentException(target.getName() + " cannot run this kind of lab. Pick a "
                    + (onProxmox ? "Proxmox node." : "Docker host."));
        }
        if (RemoteServerService.takesNoNewLabs(target)) {
            throw new IllegalStateException(noNewLabsMessage(target));
        }
        boolean deployed = hasDeployment(labTracker);
        if (deployed && !startFresh) {
            throw new ResourceInUseException(name + " is deployed on " + (source != null ? source.getName() : "its server")
                    + ". Moving it destroys that copy and starts a fresh one on " + target.getName() + ".");
        }
        if (!labActionGuard.tryAcquire(labTracker.getId())) {
            throw new ResourceInUseException("Another action is already running for this lab");
        }
        try {
            String from = source != null ? source.getName() : "no server";
            if (!deployed) {
                labTracker.setRemoteServer(target);
                LabTracker saved = labTrackerService.updateLabTracker(labTracker);
                auditService.record("LAB_MOVED", "LAB_TRACKER", saved.getId(), name, teamId,
                        "From " + from + " to " + target.getName() + "; starts there next time");
                return new LabActionResult(true, saved, name + " will start on " + target.getName());
            }

            if (target.getRemoteServerStats() == null || target.getRemoteServerStats().getStatus() != LabStatus.ACTIVE) {
                throw new IllegalStateException(target.getName() + " is not online. Check it, then try the move again.");
            }
            boolean leftBehind = leaveBehind && source != null && !EnvironmentAvailabilityService.online(source);
            LabActionResult teardown;
            if (source == null) {
                teardown = new LabActionResult(true, labTracker, "Nothing was deployed");
            } else if (leftBehind) {
                auditService.record("LAB_LEFT_BEHIND", "LAB_TRACKER", labTracker.getId(), name, teamId,
                        "Left on " + from + ", which was offline: " + leftovers(labTracker) + ". Delete them there once it is back.");
                labTracker.setVms(new ArrayList<>());
                labTracker.setBridges(new ArrayList<>());
                labTracker.setServices(new ArrayList<>());
                labTracker.setDockerBastion(null);
                labTracker.setAccessPassword(null);
                teardown = new LabActionResult(true, labTracker, "Left on " + from);
            } else {
                teardown = remote(labTracker, () -> labActionService.teardownLab(labTracker, source));
            }
            if (!teardown.isSuccessful()) {
                String reason = teardown.getOutput() == null || teardown.getOutput().isBlank() ? "no output" : teardown.getOutput();
                auditService.record("LAB_ACTION_FAILED", "LAB_TRACKER", labTracker.getId(), name, teamId,
                        "Move to " + target.getName() + " failed: the copy on " + from + " could not be removed: " + reason);
                return new LabActionResult(false, labTracker, "The copy on " + from
                        + " could not be removed, so nothing was moved: " + reason);
            }

            LabTracker moved = teardown.getLabTracker() != null ? teardown.getLabTracker() : labTracker;
            moved.setRemoteServer(target);
            moved.setLabStatus(LabStatus.STOPPED);
            moved.setUpdatedBy(currentUser.id());
            moved.setStartingSince(Instant.now());
            moved = labTrackerService.updateLabTracker(moved);

            LabTracker fresh = moved;
            LabActionResult started = serverStarts.around(target.getId(),
                    () -> remote(fresh, () -> labActionService.startLab(fresh, target)));
            LabTracker result = started.getLabTracker() != null ? started.getLabTracker() : moved;
            result.setStartingSince(null);
            result.setRemoteServer(target);
            result.setLabStatus(started.isSuccessful() ? LabStatus.ACTIVE : LabStatus.FAILED);
            if (started.isSuccessful() && result.getServices() != null
                    && result.getServices().stream().anyMatch(service -> !"running".equals(service.getState()))) {
                result.setLabStatus(LabStatus.DEGRADED);
            }
            if (started.isSuccessful()) {
                CopyLifetimes.started(result, true, Instant.now());
            } else {
                CopyLifetimes.stopped(result, null);
            }
            started.setLabTracker(labTrackerService.updateLabTracker(result));
            if (started.isSuccessful()) {
                events.publishEvent(new CopyStartedEvent(result.getId()));
                auditService.record("LAB_MOVED", "LAB_TRACKER", result.getId(), name, teamId,
                        "From " + from + " to " + target.getName() + "; " + (leftBehind ? "the old copy was left on " + from
                                : "the old copy was destroyed") + " and a fresh one started");
            } else {
                String reason = started.getOutput() == null || started.getOutput().isBlank() ? "no output" : started.getOutput();
                auditService.record("LAB_ACTION_FAILED", "LAB_TRACKER", result.getId(), name, teamId,
                        "Moved from " + from + " to " + target.getName() + ", but the fresh copy did not start: " + reason);
                started.setOutput("The copy on " + from + " was removed, but the fresh copy did not start on "
                        + target.getName() + ": " + reason);
            }
            return started;
        } finally {
            labActionGuard.release(labTracker.getId());
        }
    }

    /** "VMs 100, 101; bridge abr0", for the audit log. */
    private static String leftovers(LabTracker tracker) {
        List<String> parts = new ArrayList<>();
        if (tracker.getVms() != null && !tracker.getVms().isEmpty()) {
            parts.add((tracker.getVms().size() == 1 ? "VM " : "VMs ")
                    + String.join(", ", tracker.getVms().stream().map(vm -> String.valueOf(vm.getVmid())).toList()));
        }
        if (tracker.getBridges() != null && !tracker.getBridges().isEmpty()) {
            parts.add((tracker.getBridges().size() == 1 ? "bridge " : "bridges ") + String.join(", ", tracker.getBridges()));
        }
        if (tracker.getServices() != null && !tracker.getServices().isEmpty()) {
            parts.add("containers " + String.join(", ",
                    tracker.getServices().stream().map(service -> String.valueOf(service.getName())).toList()));
        }
        return parts.isEmpty() ? "nothing recorded" : String.join("; ", parts);
    }

    private static String noNewLabsMessage(RemoteServer server) {
        return server.getName() + " takes no new labs right now. Pick another server, or ask an admin to allow new labs on it.";
    }

    /** Records a lab action: the action on success, LAB_ACTION_FAILED with the reason otherwise. */
    private LabActionResult audited(String action, String verb, LabActionResult result, String requestedTrackerId) {
        LabTracker tracker = result.getLabTracker();
        String trackerId = tracker != null && tracker.getId() != null ? tracker.getId() : requestedTrackerId;
        if (trackerId == null || trackerId.isBlank()) {
            return result;
        }
        String teamId = tracker != null && tracker.getLabOwner() != null ? tracker.getLabOwner().getId() : null;
        String server = tracker != null && tracker.getRemoteServer() != null ? tracker.getRemoteServer().getName() : null;
        if (result.isSuccessful()) {
            auditService.record(action, "LAB_TRACKER", trackerId, labName(tracker), teamId,
                    server != null ? "On " + server : null);
        } else {
            String reason = result.getOutput() == null || result.getOutput().isBlank() ? "no output" : result.getOutput();
            auditService.record("LAB_ACTION_FAILED", "LAB_TRACKER", trackerId, labName(tracker), teamId,
                    verb + " failed" + (server != null ? " on " + server : "") + ": " + reason);
        }
        return result;
    }

    private static String labName(LabTracker tracker) {
        return tracker != null && tracker.getLabStarted() != null ? tracker.getLabStarted().getName() : null;
    }

    private LabTracker markDeleted(LabTracker labTracker, Team team, String userId) {
        labTracker.setLabStatus(LabStatus.DELETED);
        labTracker.setUpdatedBy(userId);
        team.getTeamActiveLabs().remove(labTracker.getId());
        if (!team.getTeamDeletedLabs().contains(labTracker.getId())) {
            team.getTeamDeletedLabs().add(labTracker.getId());
        }
        teamService.updateTeam(team);
        return labTrackerService.updateLabTracker(labTracker);
    }

    private LabTracker activeTracker(String labTrackerId, boolean checked) {
        LabTracker labTracker = labTrackerService.findLabTrackerById(labTrackerId)
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED)
                .orElse(null);
        if (labTracker != null && checked) {
            currentUser.requireTrackerControl(labTracker);
        }
        return labTracker;
    }

    private LabActionResult saveResult(LabActionResult result, LabTracker labTracker, String userId, LabStatus onSuccess) {
        return saveResult(result, labTracker, userId, onSuccess, null);
    }

    private LabActionResult saveResult(LabActionResult result, LabTracker labTracker, String userId, LabStatus onSuccess,
                                       String autoPauseReason) {
        if (result.getLabTracker() == null) {
            result.setLabTracker(labTracker);
        }
        LabTracker tracker = result.getLabTracker();
        tracker.setUpdatedBy(userId);
        if (!result.isSuccessful() && onSuccess == LabStatus.PAUSED && CopyLifetimes.RUNNING.contains(tracker.getLabStatus())) {
            return savePauseFailure(result, tracker, autoPauseReason);
        }
        tracker.setLabStatus(result.isSuccessful() ? onSuccess : LabStatus.FAILED);
        CopyLifetimes.stopped(tracker, result.isSuccessful() ? autoPauseReason : null);
        labTrackerService.updateLabTracker(tracker);
        return result;
    }

    /**
     * A pause that failed, saved as what it left: a copy whose machines all still run (or cannot be read) keeps running,
     * holding its slot and memory, and can be paused again; one whose machines are all down is paused after all; one
     * with only some down is paused with a note for its players, so Join or Resume brings it back whole.
     */
    private LabActionResult savePauseFailure(LabActionResult result, LabTracker tracker, String autoPauseReason) {
        LabActionService.Machines machines = tracker.getRemoteServer() == null ? null
                : labActionService.machines(tracker, tracker.getRemoteServer());
        switch (machines != null ? machines : LabActionService.Machines.UNKNOWN) {
            case DOWN -> {
                tracker.setLabStatus(LabStatus.PAUSED);
                CopyLifetimes.stopped(tracker, autoPauseReason);
                result.setSuccessful(true);
                result.setOutput(appended(result.getOutput(), "Every machine is down, so the copy is paused."));
            }
            case PARTLY -> {
                tracker.setLabStatus(LabStatus.PAUSED);
                CopyLifetimes.stopped(tracker, PAUSE_UNFINISHED);
                result.setOutput(appended(result.getOutput(), "Some machines are still running; the copy is marked"
                        + " paused so its players' Join or Resume brings it back."));
            }
            default -> {
                // Still running as it was; the failure is in the answer and the audit log
            }
        }
        LabTracker saved = labTrackerService.updateLabTracker(tracker);
        result.setLabTracker(saved);
        return result;
    }

    private static String appended(String output, String note) {
        return output == null || output.isBlank() ? note : output.trim() + "\n" + note;
    }

    /** True while the tracker still owns containers or VMs on its server. */
    private static boolean hasDeployment(LabTracker labTracker) {
        LabStatus status = labTracker.getLabStatus();
        return status != null && status != LabStatus.STOPPED && status != LabStatus.DELETED
                && status != LabStatus.NONE;
    }

    private static boolean usesCapacity(LabTracker labTracker) {
        LabStatus status = labTracker.getLabStatus();
        return status == LabStatus.ACTIVE || status == LabStatus.DEGRADED || status == LabStatus.PAUSED;
    }

    public boolean checkDockerComposeValidity(String labId, RemoteServer remoteServer) {
        return checkCompose(labId, remoteServer).valid();
    }

    /**
     * Checks a compose lab's stored file on a Docker host (docker compose config, and the agent's policy on
     * agent hosts) and records whether it is ready. Missing images are reported but are each host's fit.
     */
    public ComposeCheck checkCompose(String labId, RemoteServer remoteServer) {
        Lab lab = findLabById(labId);
        if (lab.getLabType() != LabType.DOCKER_COMPOSE && lab.getLabType() != LabType.MIXED) {
            throw new LabReadinessException("Only compose environments have a file to check");
        }
        if (remoteServer.getServerType() != ServerType.DOCKER_HOST) {
            throw new IllegalArgumentException(remoteServer.getName() + " is not a Docker host");
        }
        Optional<String> compose = labComposeService.compose(lab, remoteServer);
        ComposeCheck check;
        if (lab.getBlueprint() != null && !lab.getBlueprint().built()) {
            // The stored file names the last build's images; copies must not start from them
            check = ComposeCheck.failed(lab.getBlueprint().getBuiltVersion() == null
                    ? "Its machines have not been built yet. Build them in the environment."
                    : "Its machines changed since the last build. Build them again before players can start it.");
            compose = Optional.empty();
        } else if (compose.isEmpty()) {
            check = ComposeCheck.failed("No compose file is stored for " + lab.getName() + ". Save it again.");
        } else {
            try {
                check = dockerHosts.client(remoteServer).validate(lab, compose.get(), remoteServer);
            } catch (RuntimeException e) {
                check = ComposeCheck.failed("Could not check it on " + remoteServer.getName() + ": " + e.getMessage());
            }
        }
        if (compose.isPresent() && check.valid()) {
            check = withNotes(check, compose.get(), remoteServer);
        }
        if (lab.isReady() != check.valid()) {
            lab.setReady(check.valid());
            lab.setUpdatedAt(LocalDateTime.now());
            labRepository.save(lab);
        }
        return check;
    }

    /** The host's warnings plus what placement and the bastion make of the file. */
    private ComposeCheck withNotes(ComposeCheck check, String compose, RemoteServer server) {
        List<String> warnings = new ArrayList<>(check.warnings());
        ComposeFacts.memory(compose, dockerServiceDefaultMb * 1024 * 1024).unlimited().forEach(service ->
                warnings.add("service " + service + ": no memory limit; placement counts it as " + dockerServiceDefaultMb
                        + " MB. Set mem_limit or deploy.resources.limits.memory"));
        List<String> fixed = FixedSubnets.of(compose);
        if (!fixed.isEmpty()) {
            warnings.add("Fixes the subnet" + (fixed.size() == 1 ? " " : "s ") + String.join(", ", fixed)
                    + ": Docker runs only one copy using " + (fixed.size() == 1 ? "it" : "them") + " per host, so each"
                    + " copy needs a Docker host of its own. Leave the subnet out to let Docker pick one per copy");
        }
        if (ComposeFacts.bastionService(compose).isPresent() && !RemoteServer.usesAgent(server)) {
            warnings.add("The amaterasu.bastion service is only published by the Docker agent; over SSH, "
                    + server.getName() + " gives it no port and no login");
        }
        return new ComposeCheck(check.valid(), check.errors(), warnings, check.images(), check.missingImages());
    }

    /** A compose lab's stored file: "yml" and its parsed "json". */
    public Map<String, Object> getLabFile(Lab lab, RemoteServer remoteServer) {
        if (lab.getLabType() != LabType.DOCKER_COMPOSE && lab.getLabType() != LabType.MIXED) {
            throw new LabReadinessException("Lab type not implemented...");
        }
        String yml = labComposeService.require(lab, remoteServer);
        Map<String, Object> result = new java.util.HashMap<>();
        result.put("yml", yml);
        result.put("json", new org.yaml.snakeyaml.Yaml().load(yml));
        return result;
    }

    /** The compose file a copy runs with, from the host it is on. */
    public Map<String, Object> getLabConfiguration(LabTracker labTracker, RemoteServer remoteServer) {
        LabType type = labTracker.getLabStarted().getLabType();
        if (type != LabType.DOCKER_COMPOSE && type != LabType.MIXED) {
            throw new LabReadinessException("Lab type not implemented...");
        }
        RemoteServer server = type == LabType.MIXED ? labTracker.getPeerServer()
                : LabTrackerService.serverFor(labTracker, remoteServer);
        if (server == null) {
            throw new LabReadinessException("The copy's containers are not deployed");
        }
        try {
            return dockerHosts.client(server).copyCompose(labTracker, server);
        } catch (RuntimeException e) {
            throw new LabReadinessException(e.getMessage());
        }
    }

    /**
     * Removes a lab from the catalog. Refused while any team has it deployed; stopped copies are
     * removed from their teams along with it.
     */
    public boolean deleteLabItem(String labId) {
        Optional<Lab> lab = labRepository.findById(labId);
        if (lab.isEmpty()) {
            return false;
        }
        List<LabTracker> trackers = labTrackerService.findByLabStarted(lab.get());
        long deployed = trackers.stream().filter(LabService::hasDeployment).count();
        if (deployed > 0) {
            throw new ResourceInUseException(lab.get().getName() + " is deployed by " + deployed
                    + (deployed == 1 ? " team" : " teams") + ". They need to stop it before it can be deleted.");
        }

        for (LabTracker tracker : trackers) {
            Team owner = tracker.getLabOwner();
            if (owner == null) {
                continue;
            }
            boolean listed = owner.getTeamActiveLabs().remove(tracker.getId());
            listed = owner.getTeamDeletedLabs().remove(tracker.getId()) || listed;
            if (listed) {
                teamService.updateTeam(owner);
            }
        }
        labTrackerService.deleteAll(trackers);
        ctfEntityService.unlinkLab(labId);
        // Labs that ran it keep their scenario and questions, without an environment
        for (Room room : roomRepository.findAll()) {
            if (labId.equals(room.getEnvironmentId())) {
                room.setEnvironment(null);
                room.setEnvironmentMode(EnvironmentMode.NONE);
                roomRepository.save(room);
            }
        }
        labFileChangeLogRepository.deleteByLabId(labId);
        labMachineFileRepository.deleteByLabId(labId);
        labRepository.deleteById(labId);
        auditService.record("LAB_REMOVED", "LAB", labId, lab.get().getName(), null, null);
        return true;
    }

    public void clear(String teamId) {
        Team team = teamService.findTeamById(teamId);

        team.setTeamActiveLabs(new ArrayList<>());
        team.setTeamDeletedLabs(new ArrayList<>());

        teamService.updateTeam(team);
        labTrackerService.deleteAll(labTrackerService.findLabTrackerByTeamId(teamId));
    }
}
