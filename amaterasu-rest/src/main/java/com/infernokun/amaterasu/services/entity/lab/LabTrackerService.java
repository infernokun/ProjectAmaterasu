package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.exceptions.LabReadinessException;
import com.infernokun.amaterasu.exceptions.RemoteCommandException;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.alt.VolumeChangeRequest;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.alt.DockerHostClient;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.entity.TeamService;
import com.infernokun.amaterasu.websocket.LabTrackerChangedEvent;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class LabTrackerService extends BaseService {
    private final TeamService teamService;
    private final LabTrackerRepository labTrackerRepository;
    private final DockerHosts dockerHosts;
    private final ApplicationEventPublisher events;
    @PersistenceContext
    private EntityManager entityManager;

    public LabTrackerService(TeamService teamService, LabTrackerRepository labTrackerRepository,
                             DockerHosts dockerHosts, ApplicationEventPublisher events) {
        this.teamService = teamService;
        this.labTrackerRepository = labTrackerRepository;
        this.dockerHosts = dockerHosts;
        this.events = events;
    }

    private LabTracker saveAndPublish(LabTracker labTracker) {
        LabTracker saved = labTrackerRepository.save(labTracker);
        events.publishEvent(LabTrackerChangedEvent.updated(saved));
        return saved;
    }

    public List<LabTracker> findAllLabTrackers() {
        return labTrackerRepository.findAll();
    }

    public Optional<LabTracker> findLabTrackerById(String id) {
        return labTrackerRepository.findById(id);
    }

    public List<LabTracker> findLabTrackerByTeamId(String teamId) {
        Team labOwner = teamService.findTeamById(teamId);
        return labTrackerRepository.findLabTrackersByLabOwner(labOwner);
    }

    public List<LabTracker> findByLabStarted(Lab lab) {
        return labTrackerRepository.findByLabStarted(lab);
    }

    /** The lab's shared copy, if it has one that was not removed. */
    public Optional<LabTracker> findSharedCopy(String roomId, Lab environment) {
        return labTrackerRepository.findByRoomId(roomId).stream()
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED)
                .filter(tracker -> tracker.getLabStarted() != null && tracker.getLabStarted().getId().equals(environment.getId()))
                .max(java.util.Comparator.comparing(LabTracker::getUpdatedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    /** A team's own copy of a lab definition, if it has one that was not removed. */
    public Optional<LabTracker> findTeamCopy(Lab environment, Team team) {
        return labTrackerRepository.findAllByLabStartedAndLabOwnerAndLabStatusNot(environment, team, LabStatus.DELETED).stream()
                .filter(tracker -> !tracker.isShared() && !tracker.isSolo() && !tracker.isPlayerCopy())
                .max(java.util.Comparator.comparing(LabTracker::getUpdatedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    /** The copy of a per-team environment that players without a team share, if it was not removed. */
    public Optional<LabTracker> findSoloCopy(Lab environment) {
        return labTrackerRepository.findByLabStarted(environment).stream()
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED && tracker.isSolo())
                .max(java.util.Comparator.comparing(LabTracker::getUpdatedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    /** A player's own copy of a per-player environment, if it was not removed. */
    public Optional<LabTracker> findPlayerCopy(Lab environment, String userId) {
        return findPlayerCopies(environment).stream()
                .filter(tracker -> tracker.getOwnerUserId().equals(userId))
                .max(java.util.Comparator.comparing(LabTracker::getUpdatedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    /** Every player's copy of the environment that was not removed. */
    public List<LabTracker> findPlayerCopies(Lab environment) {
        return labTrackerRepository.findByLabStarted(environment).stream()
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED && tracker.isPlayerCopy())
                .toList();
    }

    /** Every team's copy of the environment that was not removed. */
    public List<LabTracker> findTeamCopies(Lab environment) {
        return labTrackerRepository.findByLabStarted(environment).stream()
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED && tracker.isTeamCopy())
                .toList();
    }

    /** Copies a team or a player owns, which the lab's running limit counts. */
    public List<LabTracker> findOwnedCopies(Lab environment) {
        return labTrackerRepository.findByLabStarted(environment).stream()
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED && (tracker.isTeamCopy() || tracker.isPlayerCopy()))
                .toList();
    }

    /** Every test copy authors made of the lab that was not removed. */
    public List<LabTracker> findTestCopies(String roomId) {
        return labTrackerRepository.findByTestRoomId(roomId).stream()
                .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED && tracker.isTestCopy())
                .toList();
    }

    /** An author's own test copy of the lab, if it was not removed. */
    public Optional<LabTracker> findTestCopy(String roomId, String userId) {
        return findTestCopies(roomId).stream()
                .filter(tracker -> tracker.getTesterUserId().equals(userId))
                .max(java.util.Comparator.comparing(LabTracker::getUpdatedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    /** Every test copy of every lab, removed ones included. */
    public List<LabTracker> findAllTestCopies() {
        return labTrackerRepository.findByTesterUserIdIsNotNull();
    }

    public List<LabTracker> findLabTrackerByLabStatus(LabStatus labStatus) {
        return labTrackerRepository.findByLabStatus(labStatus);
    }

    public Optional<LabTracker> findLabTrackerByLabStartedAndLabOwnerAndStatusNotDeleted(Lab labStarted, Team labOwner) {
        return this.labTrackerRepository.findLabTrackerByLabStartedAndLabOwnerAndLabStatusNot(labStarted, labOwner, LabStatus.DELETED);
    }

    public LabTracker createLabTracker(LabTracker labTracker) {
        return saveAndPublish(labTracker);
    }

    public List<LabTracker> createManyLabTrackers(List<LabTracker> labTrackers) {
        List<LabTracker> saved = labTrackerRepository.saveAll(labTrackers);
        saved.forEach(labTracker -> events.publishEvent(LabTrackerChangedEvent.updated(labTracker)));
        return saved;
    }

    public LabTracker deleteLabTracker(String id) {
        LabTracker deletedLabTracker = findLabTrackerById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Lab tracker with ID " + id + " not found!"));
        labTrackerRepository.deleteById(id);
        events.publishEvent(LabTrackerChangedEvent.removed(deletedLabTracker));
        return deletedLabTracker;
    }

    @Transactional
    public boolean updateVmsIfStatus(LabTracker labTracker, List<ProxmoxVM> vms, LabStatus status, LabStatus expected) {
        boolean updated = labTrackerRepository.updateVmsIfStatus(labTracker.getId(), vms, status, expected) > 0;
        if (updated) {
            // A copy: changing the managed entity would be flushed over the conditional update
            events.publishEvent(LabTrackerChangedEvent.updated(copyWith(labTracker, vms, status)));
        }
        return updated;
    }

    private static LabTracker copyWith(LabTracker labTracker, List<ProxmoxVM> vms, LabStatus status) {
        LabTracker copy = LabTracker.builder()
                .labStarted(labTracker.getLabStarted())
                .labStatus(status)
                .labOwner(labTracker.getLabOwner())
                .services(labTracker.getServices())
                .vms(vms)
                .bridges(labTracker.getBridges())
                .remoteServer(labTracker.getRemoteServer())
                .roomId(labTracker.getRoomId())
                .solo(labTracker.getSolo())
                .ownerUserId(labTracker.getOwnerUserId())
                .testRoomId(labTracker.getTestRoomId())
                .testerUserId(labTracker.getTesterUserId())
                .expiresAt(labTracker.getExpiresAt())
                .lastActivityAt(labTracker.getLastActivityAt())
                .extensionsUsed(labTracker.getExtensionsUsed())
                .autoPauseReason(labTracker.getAutoPauseReason())
                .build();
        copy.setId(labTracker.getId());
        copy.setCreatedBy(labTracker.getCreatedBy());
        copy.setUpdatedBy(labTracker.getUpdatedBy());
        copy.setCreatedAt(labTracker.getCreatedAt());
        copy.setUpdatedAt(labTracker.getUpdatedAt());
        copy.setVersioning(labTracker.getVersioning());
        return copy;
    }

    /**
     * Records that a start or resume of the copy begins on {@code server}. Committed at once and without bumping the
     * version, so the tracker the start holds still saves when it ends.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markStarting(String trackerId, RemoteServer server, Instant since) {
        entityManager.createQuery("update LabTracker t set t.remoteServer = :server, t.startingSince = :since where t.id = :id")
                .setParameter("server", server).setParameter("since", since).setParameter("id", trackerId)
                .executeUpdate();
    }

    /**
     * What a start has made so far (VMs, bridges, shared networks, the Docker host), committed at once and without
     * bumping the version, so a restart mid-start leaves a record of what Stop has to remove. The caller keeps using
     * the same tracker and saves it as usual when the start ends.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void saveProgress(LabTracker tracker) {
        // Copies of the lists: the deploy keeps changing the tracker's own while this is written
        entityManager.createQuery("update LabTracker t set t.vms = :vms, t.bridges = :bridges, t.segments = :segments,"
                        + " t.peerServer = :peer where t.id = :id")
                .setParameter("vms", copy(tracker.getVms())).setParameter("bridges", copy(tracker.getBridges()))
                .setParameter("segments", copy(tracker.getSegments())).setParameter("peer", tracker.getPeerServer())
                .setParameter("id", tracker.getId())
                .executeUpdate();
    }

    private static <T> List<T> copy(List<T> list) {
        return list == null ? new ArrayList<>() : new ArrayList<>(list);
    }

    /** A start whose result could not be saved: FAILED where it ran, so Stop still removes whatever it made. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(String trackerId) {
        entityManager.createQuery("update LabTracker t set t.labStatus = :status, t.startingSince = null where t.id = :id")
                .setParameter("status", LabStatus.FAILED).setParameter("id", trackerId)
                .executeUpdate();
        labTrackerRepository.findById(trackerId).ifPresent(tracker -> events.publishEvent(LabTrackerChangedEvent.updated(tracker)));
    }

    public LabTracker updateLabTracker(LabTracker labTracker) {
        labTracker.setUpdatedAt(LocalDateTime.now());
        return saveAndPublish(labTracker);
    }

    public String getLabLogs(LabTracker labTracker, RemoteServer remoteServer, String service) {
        switch (labTracker.getLabStarted().getLabType()) {
            case DOCKER_COMPOSE, MIXED -> {
                try {
                    RemoteServer server = dockerServerFor(labTracker, remoteServer);
                    if (server == null) {
                        throw new LabReadinessException("The copy's containers are not deployed");
                    }
                    return dockerHosts.client(server).logs(labTracker, server, service);
                } catch (RemoteCommandException e) {
                    throw new LabReadinessException(e.getMessage());
                }
            }
            case DOCKER_CONTAINER -> throw new LabReadinessException("coming one day...");
            default -> throw new LabReadinessException("Lab type not implemented...");
        }
    }

    /**
     * Writes uploaded files into the tracker's volume directory and restarts the services that use
     * them. Files and volume changes are paired by their position in the request.
     */
    public List<RemoteCommandResponse> addVolumeFiles(LabTracker labTracker, RemoteServer remoteServer,
                                                      List<VolumeChangeRequest> volumeChanges,
                                                      List<MultipartFile> files) {
        if (volumeChanges.size() != files.size()) {
            throw new IllegalArgumentException("Expected " + volumeChanges.size() + " files but got " + files.size());
        }
        RemoteServer server = dockerServerFor(labTracker, remoteServer);
        if (server == null) {
            throw new IllegalArgumentException("The copy's containers are not deployed");
        }
        DockerHostClient client = dockerHosts.client(server);

        List<DockerHostClient.VolumeFile> writes = new ArrayList<>();
        Set<String> touchedServices = new LinkedHashSet<>();

        for (int i = 0; i < volumeChanges.size(); i++) {
            VolumeChangeRequest volumeChange = volumeChanges.get(i);
            Path target = Path.of(volumeChange.getTargetPath()).normalize();
            if (volumeChange.isDirectory()) {
                String fileName = Path.of(volumeChange.getFileName()).getFileName().toString();
                target = target.resolve(fileName).normalize();
            }
            if (!client.inVolumes(labTracker, target.toString())) {
                throw new IllegalArgumentException("Upload path is outside this lab's volumes: " + volumeChange.getTargetPath());
            }

            try {
                writes.add(new DockerHostClient.VolumeFile(target.toString(), files.get(i).getBytes()));
            } catch (IOException e) {
                throw new IllegalStateException("Could not read uploaded file " + volumeChange.getFileName(), e);
            }
            if (volumeChange.getServiceName() != null) {
                touchedServices.add(volumeChange.getServiceName());
            }
        }
        return client.writeFiles(labTracker, server, writes, touchedServices);
    }

    public LabTracker refreshLabTracker(LabTracker labTracker) {
        LabType type = labTracker.getLabStarted().getLabType();
        RemoteServer server = dockerServerFor(labTracker, null);
        if (type != LabType.DOCKER_COMPOSE && type != LabType.MIXED || server == null
                || labTracker.getLabStatus() == LabStatus.STOPPED || labTracker.getLabStatus() == LabStatus.DELETED) {
            return labTracker;
        }

        Optional<List<DockerServiceInfo>> services = dockerHosts.client(server).inspect(labTracker, server);
        if (services.isEmpty()) {
            return labTracker;
        }
        labTracker.setServices(services.get());
        // A mixed copy's status also covers its VMs, which ProxmoxLabStatsService watches
        if (type == LabType.MIXED) {
            return saveAndPublish(labTracker);
        }

        long notRunning = services.get().stream().filter(service -> !"running".equals(service.getState())).count();
        if (labTracker.getLabStatus() == LabStatus.PAUSED && notRunning == services.get().size()) {
            return saveAndPublish(labTracker);
        }

        if (services.get().isEmpty() || notRunning == services.get().size()) {
            labTracker.setLabStatus(LabStatus.FAILED);
        } else if (notRunning > 0) {
            labTracker.setLabStatus(LabStatus.DEGRADED);
        } else {
            labTracker.setLabStatus(LabStatus.ACTIVE);
        }

        return saveAndPublish(labTracker);
    }

    /** The server a tracker was deployed on wins over whatever server the client sent. */
    public static RemoteServer serverFor(LabTracker labTracker, RemoteServer requested) {
        return labTracker.getRemoteServer() != null ? labTracker.getRemoteServer() : requested;
    }

    /** Where the copy's containers run: a mixed copy's Docker host, else its server. */
    public static RemoteServer dockerServerFor(LabTracker labTracker, RemoteServer requested) {
        return labTracker.getLabStarted() != null && labTracker.getLabStarted().getLabType() == LabType.MIXED
                ? labTracker.getPeerServer() : serverFor(labTracker, requested);
    }

    public void deleteAll(List<LabTracker> labTrackers) {
        this.labTrackerRepository.deleteAll(labTrackers);
        labTrackers.forEach(labTracker -> events.publishEvent(LabTrackerChangedEvent.removed(labTracker)));
    }
}
