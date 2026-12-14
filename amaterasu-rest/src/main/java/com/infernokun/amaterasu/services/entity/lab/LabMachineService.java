package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.exceptions.ResourceInUseException;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.LabBlueprint;
import com.infernokun.amaterasu.models.LabBlueprint.Machine;
import com.infernokun.amaterasu.models.LabBlueprint.MachineFile;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabMachineFile;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.dto.BlueprintView;
import com.infernokun.amaterasu.models.entities.lab.dto.BuildOutcome;
import com.infernokun.amaterasu.models.entities.lab.dto.MachineFileView;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabMachineFileRepository;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuildResult;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuilderBase;
import com.infernokun.amaterasu.services.alt.DockerHostClient.ComposeCheck;
import com.infernokun.amaterasu.services.alt.LabComposeService;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.utils.MachineBlueprints;
import jakarta.transaction.Transactional;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Docker environments built from base machines: their blueprint, the files uploaded for them, and builds. A build
 * makes one image per machine on every online agent Docker host taking new labs, then writes the compose file from
 * those images and checks it as a pasted one would be.
 */
@Service
public class LabMachineService extends BaseService {
    /** Bytes read from the database at a time while a build context is written. */
    static final int CHUNK = 4 * 1024 * 1024;
    private static final int MAX_NAME = 200;

    private final LabRepository labRepository;
    private final LabMachineFileRepository fileRepository;
    private final LabService labService;
    private final LabComposeService labComposeService;
    private final RemoteServerService remoteServerService;
    private final AgentDockerClient agent;
    private final AuditService auditService;
    private final Set<String> building = ConcurrentHashMap.newKeySet();
    /** While another build runs on a host, the agent answers conflict: wait this long between tries, this long in all. */
    private Duration conflictPause = Duration.ofSeconds(5);
    private Duration conflictPatience = Duration.ofMinutes(2);

    public LabMachineService(LabRepository labRepository, LabMachineFileRepository fileRepository, LabService labService,
                             LabComposeService labComposeService, RemoteServerService remoteServerService,
                             AgentDockerClient agent, AuditService auditService) {
        this.labRepository = labRepository;
        this.fileRepository = fileRepository;
        this.labService = labService;
        this.labComposeService = labComposeService;
        this.remoteServerService = remoteServerService;
        this.agent = agent;
        this.auditService = auditService;
    }

    void setConflictWait(Duration pause, Duration patience) {
        this.conflictPause = pause;
        this.conflictPatience = patience;
    }

    // --- bases ----------------------------------------------------------------------------------------

    /** The bases on one Docker host with the agent. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public List<BuilderBase> bases(String remoteServerId) {
        RemoteServer server = remoteServerService.findServerById(remoteServerId);
        if (!RemoteServer.usesAgent(server)) {
            throw new IllegalArgumentException(server.getName() + " does not run the Amaterasu agent, which base machines need");
        }
        try {
            return agent.bases(server);
        } catch (AgentException e) {
            throw new IllegalStateException("Could not read the bases on " + server.getName() + ": " + e.full());
        }
    }

    // --- blueprint ------------------------------------------------------------------------------------

    private Lab requireMachines(String labId) {
        Lab lab = labService.findLabById(labId);
        if (lab.getBlueprint() == null) {
            throw new IllegalArgumentException(lab.getName() + " runs a pasted compose file, not base machines");
        }
        return lab;
    }

    public BlueprintView blueprint(String labId) {
        return view(requireMachines(labId));
    }

    private BlueprintView view(Lab lab) {
        LabBlueprint blueprint = lab.getBlueprint();
        List<MachineFileView> files = fileRepository.listByLab(lab.getId());
        return new BlueprintView(blueprint.getMachines(), blueprint.getVersion(), blueprint.getBuiltVersion(),
                blueprint.getBuiltAt(), blueprint.getBuiltServerIds(), blueprint.getImages(), blueprint.getBuildLog(), files,
                files.stream().mapToLong(MachineFileView::size).sum(), !blueprint.built(), lab.isReady(),
                blueprint.getBuiltVersion() != null ? lab.getComposeContent() : null);
    }

    private Set<String> fileIds(String labId) {
        return fileRepository.listByLab(labId).stream().map(MachineFileView::id).collect(Collectors.toSet());
    }

    /**
     * Saves the machines. A change after a build makes a new version, which has to be built before copies start
     * again. Uploaded files no machine uses any more are removed.
     */
    public BlueprintView save(String labId, List<Machine> machines) {
        Lab lab = requireMachines(labId);
        List<Machine> cleaned = machines == null || machines.isEmpty() ? List.of()
                : MachineBlueprints.clean(machines, fileIds(labId));
        LabBlueprint blueprint = lab.getBlueprint();
        if (!LabBlueprint.sameMachines(blueprint.getMachines(), cleaned)) {
            lab.setBlueprint(blueprint.toBuilder().machines(new ArrayList<>(cleaned))
                    .version(blueprint.built() ? blueprint.getVersion() + 1 : blueprint.getVersion()).build());
            lab.setReady(false);
            lab.setUpdatedAt(LocalDateTime.now());
            lab = labRepository.save(lab);
            auditService.record("LAB_MACHINES_CHANGED", "LAB", lab.getId(), lab.getName(), null,
                    cleaned.size() + (cleaned.size() == 1 ? " machine" : " machines") + ", version " + lab.getBlueprint().getVersion());
        }
        Set<String> used = cleaned.stream().flatMap(machine -> machine.files().stream()).map(MachineFile::id)
                .collect(Collectors.toSet());
        List<String> unused = fileIds(labId).stream().filter(id -> !used.contains(id)).toList();
        if (!unused.isEmpty()) {
            fileRepository.deleteByIds(unused);
        }
        return view(lab);
    }

    // --- files ----------------------------------------------------------------------------------------

    public MachineFileView upload(String labId, MultipartFile file) {
        Lab lab = requireMachines(labId);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose a file to upload");
        }
        if (file.getSize() > LabMachineFile.MAX_BYTES) {
            throw new IllegalArgumentException("Files can be up to " + LabMachineFile.MAX_BYTES / (1024 * 1024) + " MB");
        }
        if (fileRepository.totalSize(labId) + file.getSize() > LabMachineFile.MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("An environment's files can be up to "
                    + LabMachineFile.MAX_TOTAL_BYTES / (1024 * 1024) + " MB in all. Remove some first");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new IllegalStateException("The upload could not be read", e);
        }
        LabMachineFile saved = fileRepository.save(LabMachineFile.builder()
                .lab(lab)
                .name(fileName(file.getOriginalFilename()))
                .contentType(file.getContentType() == null || file.getContentType().isBlank()
                        ? "application/octet-stream" : file.getContentType())
                .size(bytes.length)
                .sha256(sha256(bytes))
                .data(bytes)
                .build());
        return new MachineFileView(saved.getId(), saved.getName(), saved.getContentType(), saved.getSize(), saved.getSha256());
    }

    /** The last part of the uploaded name, as the default file name in a machine. */
    static String fileName(String raw) {
        String name = raw == null ? "" : raw.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.length() > MAX_NAME
                || name.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("Give the file a name of up to " + MAX_NAME + " characters");
        }
        return name;
    }

    /** Removes an uploaded file, and it from every machine that used it. */
    public BlueprintView deleteFile(String labId, String fileId) {
        Lab lab = requireMachines(labId);
        LabMachineFile file = fileRepository.findById(fileId)
                .filter(found -> found.getLab().getId().equals(labId))
                .orElseThrow(() -> new ResourceNotFoundException("File not found in this environment"));
        fileRepository.delete(file);
        List<Machine> kept = lab.getBlueprint().getMachines().stream()
                .map(machine -> new Machine(machine.name(), machine.base(), machine.role(), machine.accounts(), machine.setup(),
                        machine.files().stream().filter(placed -> !fileId.equals(placed.id())).toList()))
                .toList();
        if (!LabBlueprint.sameMachines(kept, lab.getBlueprint().getMachines())) {
            LabBlueprint blueprint = lab.getBlueprint();
            lab.setBlueprint(blueprint.toBuilder().machines(new ArrayList<>(kept))
                    .version(blueprint.built() ? blueprint.getVersion() + 1 : blueprint.getVersion()).build());
            lab.setReady(false);
            lab.setUpdatedAt(LocalDateTime.now());
            lab = labRepository.save(lab);
        }
        return view(lab);
    }

    /** With the environment it belongs to. */
    public void deleteAll(String labId) {
        fileRepository.deleteByLabId(labId);
    }

    // --- build ----------------------------------------------------------------------------------------

    /** Online Docker hosts with the agent that take new labs: where copies can be placed and so need the images. */
    List<RemoteServer> buildServers() {
        return remoteServerService.findByServerType(ServerType.DOCKER_HOST).stream()
                .filter(RemoteServer::usesAgent)
                .filter(EnvironmentAvailabilityService::online)
                .filter(server -> !RemoteServerService.takesNoNewLabs(server))
                .sorted((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(String.valueOf(a.getName()), String.valueOf(b.getName())))
                .toList();
    }

    /**
     * Builds every machine on every build host, then writes and checks the compose file. Runs outside a transaction:
     * builds take minutes. One build per environment at a time.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public BuildOutcome build(String labId) {
        if (!building.add(labId)) {
            throw new ResourceInUseException("This environment is already being built");
        }
        try {
            return doBuild(labId);
        } finally {
            building.remove(labId);
        }
    }

    private BuildOutcome doBuild(String labId) {
        Lab lab = requireMachines(labId);
        LabBlueprint blueprint = lab.getBlueprint();
        if (blueprint.getMachines().isEmpty()) {
            throw new IllegalArgumentException("Add a machine first");
        }
        Map<String, MachineFileView> files = fileRepository.listByLab(labId).stream()
                .collect(Collectors.toMap(MachineFileView::id, Function.identity()));
        List<Machine> machines = MachineBlueprints.clean(blueprint.getMachines(), files.keySet());
        List<RemoteServer> servers = buildServers();
        if (servers.isEmpty()) {
            throw new IllegalStateException("No Docker host with the Amaterasu agent is online and taking new labs");
        }

        // What each base is comes from the host, not the browser
        RemoteServer first = servers.getFirst();
        Map<String, BuilderBase> bases;
        try {
            bases = agent.bases(first).stream().collect(Collectors.toMap(BuilderBase::image, Function.identity(), (a, b) -> a));
        } catch (AgentException e) {
            return failed(lab, null, first, "Could not read the bases on " + first.getName() + ": " + e.getMessage(), e.details());
        }
        List<Machine> described = new ArrayList<>();
        for (Machine machine : machines) {
            BuilderBase base = bases.get(machine.base());
            if (base == null) {
                return failed(lab, machine.name(), first, first.getName() + " has no base " + machine.base(), List.of());
            }
            described.add(machine.as(base.role(), base.accounts()));
        }
        MachineBlueprints.clean(described, files.keySet());

        int version = blueprint.getVersion();
        Map<String, String> tags = new LinkedHashMap<>();
        Map<String, List<String>> logs = new LinkedHashMap<>();
        for (Machine machine : described) {
            String tag = MachineBlueprints.tag(labId, machine.name(), version);
            Path context = null;
            RemoteServer current = first;
            try {
                context = writeContext(machine, files);
                List<String> log = new ArrayList<>();
                for (RemoteServer server : servers) {
                    current = server;
                    BuildResult result = buildWithRetry(server, machine.base(), tag, context);
                    if (servers.size() > 1) {
                        log.add("== " + server.getName() + " ==");
                    }
                    log.addAll(result.log());
                }
                tags.put(machine.name(), tag);
                logs.put(machine.name(), log);
            } catch (AgentException e) {
                return failed(lab, machine.name(), current, e.getMessage(), e.details());
            } catch (IOException e) {
                throw new IllegalStateException("Could not write the files of " + machine.name() + ": " + e.getMessage(), e);
            } finally {
                if (context != null) {
                    try {
                        Files.deleteIfExists(context);
                    } catch (IOException ignored) {
                        // A temp file; the OS cleans it up
                    }
                }
            }
        }

        Lab fresh = labService.findLabById(labId);
        LabBlueprint now = fresh.getBlueprint();
        if (now == null || now.getVersion() != version || !LabBlueprint.sameMachines(now.getMachines(), blueprint.getMachines())) {
            return new BuildOutcome(false, null, null, "The machines changed while they were being built. Build again.",
                    List.of(), view(fresh));
        }
        Map<String, String> previous = now.getImages() == null ? Map.of() : now.getImages();
        Set<String> previousServers = new LinkedHashSet<>(now.getBuiltServerIds() == null ? List.of() : now.getBuiltServerIds());
        fresh.setBlueprint(now.toBuilder()
                .machines(new ArrayList<>(described))
                .builtVersion(version)
                .builtAt(Instant.now().toString())
                .builtServerIds(new ArrayList<>(servers.stream().map(RemoteServer::getId).toList()))
                .images(tags)
                .buildLog(logs)
                .build());
        fresh.setReady(false);
        labComposeService.store(fresh, MachineBlueprints.compose(described, tags));
        ComposeCheck check = labService.checkCompose(labId, first);
        auditService.record("LAB_BUILT", "LAB", labId, fresh.getName(), null, "Version " + version + " on "
                + servers.stream().map(RemoteServer::getName).collect(Collectors.joining(", ")));

        removeOld(previous, tags, previousServers, servers);
        String message = check.valid() ? "Built version " + version
                : "Built version " + version + ", but " + first.getName() + " does not accept the compose file: "
                + String.join("; ", check.errors());
        return new BuildOutcome(true, null, null, message, List.of(), view(labService.findLabById(labId)));
    }

    private BuildOutcome failed(Lab lab, String machine, RemoteServer server, String message, List<String> log) {
        auditService.record("LAB_BUILD_FAILED", "LAB", lab.getId(), lab.getName(), null,
                (machine != null ? machine + " on " : "") + server.getName() + ": " + message);
        return new BuildOutcome(false, machine, server.getName(), message, log, view(labService.findLabById(lab.getId())));
    }

    private BuildResult buildWithRetry(RemoteServer server, String base, String tag, Path context) {
        Instant giveUp = Instant.now().plus(conflictPatience);
        while (true) {
            try {
                return agent.buildImage(server, base, tag, new FileSystemResource(context));
            } catch (AgentException e) {
                if (!"conflict".equals(e.code()) || !Instant.now().isBefore(giveUp)) {
                    throw e;
                }
                LOGGER.info("{} is building another image; trying {} again in {}s", server.getName(), tag,
                        conflictPause.toSeconds());
                try {
                    Thread.sleep(conflictPause.toMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private Path writeContext(Machine machine, Map<String, MachineFileView> files) throws IOException {
        Path context = Files.createTempFile("amaterasu-build-", ".tar");
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(context))) {
            MachineBlueprints.writeContext(machine, new MachineBlueprints.FileSource() {
                @Override
                public long size(String fileId) {
                    return files.get(fileId).size();
                }

                @Override
                public void copy(String fileId, OutputStream sink) throws IOException {
                    long size = size(fileId);
                    for (long start = 0; start < size; start += CHUNK) {
                        byte[] chunk = fileRepository.chunk(fileId, start + 1, (int) Math.min(CHUNK, size - start));
                        if (chunk == null || chunk.length == 0) {
                            break;
                        }
                        sink.write(chunk);
                    }
                }
            }, out);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(context);
            throw e;
        }
        return context;
    }

    /** Removes the last build's images that this one replaced; a copy still using one keeps it. */
    private void removeOld(Map<String, String> previous, Map<String, String> current, Set<String> previousServers,
                           List<RemoteServer> servers) {
        List<String> stale = previous.values().stream().filter(tag -> !current.containsValue(tag)).distinct().toList();
        if (stale.isEmpty()) {
            return;
        }
        Map<String, RemoteServer> hosts = new LinkedHashMap<>();
        servers.forEach(server -> hosts.put(server.getId(), server));
        for (String id : previousServers) {
            if (!hosts.containsKey(id)) {
                try {
                    RemoteServer server = remoteServerService.findServerById(id);
                    if (RemoteServer.usesAgent(server) && EnvironmentAvailabilityService.online(server)) {
                        hosts.put(id, server);
                    }
                } catch (RuntimeException ignored) {
                    // The server was removed
                }
            }
        }
        for (RemoteServer server : hosts.values()) {
            for (String tag : stale) {
                try {
                    agent.removeImage(server, tag);
                } catch (AgentException e) {
                    // not_found: already gone; conflict: a copy still uses it
                    LOGGER.info("Left {} on {}: {}", tag, server.getName(), e.full());
                } catch (RuntimeException e) {
                    LOGGER.warn("Could not remove {} on {}: {}", tag, server.getName(), e.getMessage());
                }
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
