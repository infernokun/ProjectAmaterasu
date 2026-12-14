package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.exceptions.LabReadinessException;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.services.BaseService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static com.infernokun.amaterasu.services.alt.RemoteCommandService.shellQuote;

/**
 * A lab's compose file, kept in the database and sent to whichever Docker host starts a copy. Labs uploaded
 * before that have it only on the SSH host they were uploaded to: the first time it is needed, and every
 * minute until found, it is read from the SSH Docker hosts (the given one first) and stored.
 */
@Service
public class LabComposeService extends BaseService {
    private final LabRepository labRepository;
    private final RemoteServerRepository remoteServerRepository;
    private final RemoteCommandService remoteCommandService;
    private final DockerService dockerService;
    /** Labs whose file no host had, so the minute cron does not ask every host every minute. */
    private final Map<String, Instant> missed = new ConcurrentHashMap<>();
    static final Duration RETRY_MISSED = Duration.ofMinutes(10);

    public LabComposeService(LabRepository labRepository, RemoteServerRepository remoteServerRepository,
                             RemoteCommandService remoteCommandService, DockerService dockerService) {
        this.labRepository = labRepository;
        this.remoteServerRepository = remoteServerRepository;
        this.remoteCommandService = remoteCommandService;
        this.dockerService = dockerService;
    }

    public Lab store(Lab lab, String content) {
        lab.setComposeContent(content);
        lab.setUpdatedAt(LocalDateTime.now());
        return labRepository.save(lab);
    }

    /** The stored file, else one read from an SSH host and stored. */
    public Optional<String> compose(Lab lab, RemoteServer preferred) {
        if (lab.getComposeContent() != null && !lab.getComposeContent().isBlank()) {
            return Optional.of(lab.getComposeContent());
        }
        // Built from machines: no host ever had a file of its own
        return lab.getBlueprint() != null ? Optional.empty() : backfill(lab, preferred);
    }

    public String require(Lab lab, RemoteServer preferred) {
        return compose(lab, preferred).orElseThrow(() -> new LabReadinessException("No compose file is stored for "
                + lab.getName() + ", and no SSH Docker host has the one uploaded before. Save the file again in its builder."));
    }

    /** Copies in every compose lab's file still only on a host. Returns how many were found. */
    public int backfillAll() {
        int found = 0;
        for (Lab lab : labRepository.findByLabType(LabType.DOCKER_COMPOSE)) {
            boolean missing = lab.getComposeContent() == null || lab.getComposeContent().isBlank();
            Instant lastMiss = missed.get(lab.getId());
            if (lab.getStatus() == LabStatus.DELETED || !missing || lab.getBlueprint() != null
                    || lastMiss != null && lastMiss.plus(RETRY_MISSED).isAfter(Instant.now())) {
                continue;
            }
            if (backfill(lab, null).isPresent()) {
                found++;
            } else {
                missed.put(lab.getId(), Instant.now());
            }
        }
        return found;
    }

    private Optional<String> backfill(Lab lab, RemoteServer preferred) {
        if (lab.getDockerFile() == null || lab.getDockerFile().isBlank()) {
            return Optional.empty();
        }
        for (RemoteServer server : sshHosts(preferred)) {
            try {
                RemoteCommandResponse file = remoteCommandService.handleRemoteCommand(
                        "cat " + shellQuote(dockerService.labFilePath(lab)), server);
                if (file.isSuccess() && !file.getOutput().isBlank()) {
                    store(lab, file.getOutput());
                    missed.remove(lab.getId());
                    LOGGER.info("Stored the compose file of {} from {}", lab.getName(), server.getName());
                    return Optional.of(file.getOutput());
                }
            } catch (RuntimeException e) {
                LOGGER.debug("No compose file for {} on {}: {}", lab.getName(), server.getName(), e.getMessage());
            }
        }
        return Optional.empty();
    }

    /** Online SSH Docker hosts, the preferred one first. */
    private List<RemoteServer> sshHosts(RemoteServer preferred) {
        List<RemoteServer> hosts = new ArrayList<>(remoteServerRepository.findByServerType(ServerType.DOCKER_HOST).stream()
                .filter(server -> !RemoteServer.usesAgent(server))
                .filter(server -> server.getRemoteServerStats() != null
                        && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE)
                .toList());
        if (preferred != null && !RemoteServer.usesAgent(preferred)
                && preferred.getServerType() == ServerType.DOCKER_HOST) {
            hosts.removeIf(server -> server.getId().equals(preferred.getId()));
            hosts.addFirst(preferred);
        }
        hosts.sort(Comparator.comparing(server -> preferred != null && server.getId().equals(preferred.getId()) ? 0 : 1));
        return hosts;
    }
}
