package com.infernokun.amaterasu.services.cron;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabFileChangeLog;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabFileChangeLogRepository;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.alt.DockerHostClient.ComposeCheck;
import com.infernokun.amaterasu.services.alt.LabComposeService;
import com.infernokun.amaterasu.services.entity.lab.LabService;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Every minute: copies in compose files still only on an SSH host, and checks compose labs that are not
 * ready on one online Docker host (agent hosts first), so a saved file turns ready without a manual check.
 */
@Service
public class LabFileChangeLogService extends BaseService {
    private final LabFileChangeLogRepository labFileChangeLogRepository;
    private final RemoteServerService remoteServerService;
    private final LabService labService;
    private final LabComposeService labComposeService;

    public LabFileChangeLogService(LabFileChangeLogRepository labFileChangeLogRepository,
                                   RemoteServerService remoteServerService, LabService labService,
                                   LabComposeService labComposeService) {
        this.labFileChangeLogRepository = labFileChangeLogRepository;
        this.remoteServerService = remoteServerService;
        this.labService = labService;
        this.labComposeService = labComposeService;
    }

    @Scheduled(cron = "0 * * * * *")
    public void checkLabFileStats() {
        int found = labComposeService.backfillAll();
        if (found > 0) {
            LOGGER.info("Stored {} compose {} read from SSH hosts", found, found == 1 ? "file" : "files");
        }
        Optional<RemoteServer> host = checkingHost();
        if (host.isEmpty()) {
            return;
        }
        List<Lab> labs = new java.util.ArrayList<>(labService.findByLabType(LabType.DOCKER_COMPOSE));
        labs.addAll(labService.findByLabType(LabType.MIXED));
        for (Lab lab : labs) {
            if (lab.isReady() || lab.getStatus() == LabStatus.DELETED
                    || lab.getComposeContent() == null || lab.getComposeContent().isBlank()) {
                continue;
            }
            ComposeCheck check = labService.checkCompose(lab.getId(), host.get());
            if (check.valid()) {
                LabFileChangeLog log = findByLab(lab).orElseGet(() -> LabFileChangeLog.builder().lab(lab).build());
                log.setUpdatedAt(LocalDateTime.now());
                labFileChangeLogRepository.save(log);
                LOGGER.info("{} is ready: {} accepts its compose file", lab.getName(), host.get().getName());
            } else {
                LOGGER.debug("{} is not ready on {}: {}", lab.getName(), host.get().getName(), check.errors());
            }
        }
    }

    /** An online Docker host taking labs; agent hosts first, since they also apply the agent's policy. */
    private Optional<RemoteServer> checkingHost() {
        List<RemoteServer> hosts = remoteServerService.findByServerType(ServerType.DOCKER_HOST).stream()
                .filter(server -> server.getRemoteServerStats() != null
                        && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE)
                .sorted(Comparator.comparing(server -> RemoteServer.usesAgent(server) ? 0 : 1))
                .toList();
        return hosts.stream().findFirst();
    }

    public List<LabFileChangeLog> findAllLabFileChangeLogs() {
        return labFileChangeLogRepository.findAll();
    }

    public Optional<LabFileChangeLog> findByLab(Lab lab) {
        return labFileChangeLogRepository.findByLab(lab);
    }

    public LabFileChangeLog updateLabFileChangeLog(LabFileChangeLog labFileChangeLog) {
        return labFileChangeLogRepository.save(labFileChangeLog);
    }
}
