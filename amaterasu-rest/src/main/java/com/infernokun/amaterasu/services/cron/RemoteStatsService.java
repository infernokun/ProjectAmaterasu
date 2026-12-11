package com.infernokun.amaterasu.services.cron;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.repositories.lab.RemoteServerStatsRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import com.infernokun.amaterasu.services.alt.RemoteCommandService;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerStatsService;
import jakarta.annotation.PostConstruct;
import jakarta.transaction.Transactional;
import org.hibernate.StaleObjectStateException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Service
public class RemoteStatsService extends BaseService {
    private static final String SCRIPT_FILENAME = "get_server_stats.sh";

    private final RemoteServerService remoteServerService;
    private final RemoteServerStatsService remoteServerStatsService;
    private final RemoteCommandService remoteCommandService;
    private final RemoteServerStatsRepository remoteServerStatsRepository;
    private final ObjectMapper objectMapper;
    private final AmaterasuConfig amaterasuConfig;
    private final ProxmoxService proxmoxService;
    private final AgentDockerClient agentDockerClient;
    private final SecurityOnionClient securityOnionClient;
    private String scriptContentBase64;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** Checks in a row a server did not answer. */
    private final Map<String, Integer> misses = new ConcurrentHashMap<>();
    /** An online server turns OFFLINE only after this many checks in a row without an answer; one slow answer is not enough. */
    @Value("${amaterasu.stats.offline-after-misses:2}")
    private int offlineAfterMisses = 2;

    public RemoteStatsService(
            RemoteServerService remoteServerService, RemoteServerStatsService remoteServerStatsService,
            RemoteCommandService remoteCommandService,
            RemoteServerStatsRepository remoteServerStatsRepository,
            ObjectMapper objectMapper,
            AmaterasuConfig amaterasuConfig, ProxmoxService proxmoxService, AgentDockerClient agentDockerClient,
            SecurityOnionClient securityOnionClient) {
        this.remoteServerService = remoteServerService;
        this.remoteServerStatsService = remoteServerStatsService;
        this.remoteCommandService = remoteCommandService;
        this.remoteServerStatsRepository = remoteServerStatsRepository;
        this.objectMapper = objectMapper;
        this.amaterasuConfig = amaterasuConfig;
        this.proxmoxService = proxmoxService;
        this.agentDockerClient = agentDockerClient;
        this.securityOnionClient = securityOnionClient;
    }

    @PostConstruct
    public void initialize() throws IOException {
        try (InputStream file = getClass().getClassLoader().getResourceAsStream("scripts/get_server_stats.sh")) {
            if (file == null) throw new FileNotFoundException("Script file not found in resources");
            scriptContentBase64 = Base64.getEncoder().encodeToString(file.readAllBytes());
        }
    }

    // No surrounding transaction: each save commits at once, so the per-server lock below covers it, and no connection
    // is held while servers answer
    @Scheduled(cron = "0 * * * * *")
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void getRemoteServerStats() {
        remoteServerService.findAllServers()
                .forEach(this::safeProcessStats);
    }

    /** Collects stats for one server now instead of waiting for the next minute. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void refresh(RemoteServer server) {
        safeProcessStats(server);
    }

    private void safeProcessStats(RemoteServer server) {
        // Check now and the minute cron can run for the same server at once
        synchronized (locks.computeIfAbsent(server.getId(), id -> new Object())) {
            processStats(server);
        }
    }

    private void processStats(RemoteServer server) {
        try {
            switch(server.getServerType()) {
                case DOCKER_HOST -> {
                    if (RemoteServer.usesAgent(server)) {
                        applyFreshStats(server, agentDockerClient.nodeStats(server));
                    } else {
                        processDockerServerStats(server);
                    }
                }
                case PROXMOX -> applyFreshStats(server, proxmoxService.nodeStats(server));
                case SECURITY_ONION -> applyFreshStats(server, securityOnionClient.nodeStats(server));
                default -> LOGGER.error("Unsupported server type: {}", server.getServerType());
            }
        } catch (Exception e) {
            LOGGER.error("Failed to process stats for server {}: {}", server.getId(), e.getMessage(), e);
        }
    }

    /** Stores a check made before looking for the stats row, so a new server's first row holds a real answer. */
    private void applyFreshStats(RemoteServer server, RemoteServerStats fresh) {
        if (fresh != null && fresh.getStatus() == LabStatus.OFFLINE ? stillOnline(server) : answered(server)) {
            return;
        }
        saveStats(server, fresh, stats -> updateFreshStats(stats, fresh, server));
    }

    private boolean answered(RemoteServer server) {
        misses.remove(server.getId());
        return false;
    }

    /**
     * A server that was online and missed fewer checks in a row than amaterasu.stats.offline-after-misses stays online,
     * with a warning; its numbers and their time are left as they were, so nothing takes them for a fresh read.
     */
    private boolean stillOnline(RemoteServer server) {
        int missed = misses.merge(server.getId(), 1, Integer::sum);
        RemoteServerStats stored = server.getRemoteServerStats();
        if (missed >= offlineAfterMisses || stored == null || stored.getStatus() != LabStatus.ACTIVE) {
            return false;
        }
        LOGGER.warn("Server {} did not answer its stats check ({} in a row); still online until it misses {}",
                server.getName(), missed, offlineAfterMisses);
        try {
            remoteServerStatsRepository.findByRemoteServerId(server.getId()).ifPresent(stats -> {
                stats.setWarning("Did not answer at " + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                        + "; shown offline if the next check fails too");
                remoteServerStatsRepository.save(stats);
            });
        } catch (RuntimeException e) {
            LOGGER.debug("Could not note the missed check on {}: {}", server.getName(), e.getMessage());
        }
        return true;
    }

    private void updateFreshStats(RemoteServerStats stats, RemoteServerStats fresh, RemoteServer server) {
        stats.setUpdatedAt(LocalDateTime.now());
        stats.setStatus(fresh.getStatus());
        stats.setWarning(fresh.getWarning());
        stats.setHostname(fresh.getHostname());
        stats.setOsName(fresh.getOsName());
        if (fresh.getOsVersion() != null) {
            stats.setOsVersion(fresh.getOsVersion());
        }
        if (fresh.getAgentVersion() != null || fresh.getTlsFingerprint() != null) {
            stats.setAgentVersion(fresh.getAgentVersion());
            stats.setDockerVersion(fresh.getDockerVersion());
            stats.setComposeVersion(fresh.getComposeVersion());
            stats.setTlsFingerprint(fresh.getTlsFingerprint());
        }
        if (fresh.getTotalRam() > 0) {
            stats.setCpu(fresh.getCpu());
            stats.setCpuUsagePercent(fresh.getCpuUsagePercent());
            stats.setTotalRam(fresh.getTotalRam());
            stats.setUsedRam(fresh.getUsedRam());
            stats.setAvailableRam(fresh.getAvailableRam());
            stats.setTotalDiskSpace(fresh.getTotalDiskSpace());
            stats.setUsedDiskSpace(fresh.getUsedDiskSpace());
            stats.setAvailableDiskSpace(fresh.getAvailableDiskSpace());
            stats.setUptime(fresh.getUptime());
        }
        LOGGER.debug("Updating stats for server {}: status={}", server.getId(), stats.getStatus());
        remoteServerStatsService.updateStats(stats);
    }

    private void processDockerServerStats(RemoteServer dockerServer) {
        String remoteDir = amaterasuConfig.getUploadDir();
        String scriptRemotePath = remoteDir + "/scripts/" + SCRIPT_FILENAME;

        try {
            // Ensure the script exists before execution
            Optional<Boolean> scriptExists = ensureRemoteScriptAvailable(dockerServer, scriptRemotePath);
            if (scriptExists.isEmpty()) {
                LOGGER.error("Could not determine if the script exists on server {}, skipping stats processing.",
                        dockerServer.getId());
                updateServerStats(dockerServer, null);
                return;
            }

            if (!scriptExists.get()) {
                uploadScriptToServer(dockerServer, scriptRemotePath, remoteDir);
            }

            Optional<RemoteServerStats> stats = executeStatsScriptAndParse(dockerServer, scriptRemotePath);
            updateServerStats(dockerServer, stats.orElse(null));
        } catch (Exception e) {
            LOGGER.error("Some error has occurred {}: {}", dockerServer.getId(), e.getMessage());
            updateServerStats(dockerServer, null);
        }
    }

    private Optional<RemoteServerStats> executeStatsScriptAndParse(RemoteServer server, String scriptPath) {
        RemoteCommandResponse response = remoteCommandService.handleRemoteCommand(scriptPath, server);

        if (!response.isSuccess()) {
            LOGGER.warn("Failed to execute stats script on server {}: {}", server.getId(), response.getError());
            return Optional.empty();
        }

        try {
            String jsonOutput = response.getOutput();
            return Optional.of(objectMapper.readValue(jsonOutput, RemoteServerStats.class));
        } catch (JsonProcessingException e) {
            LOGGER.error("Failed to parse stats JSON from server {}: {}", server.getId(), e.getMessage(), e);
            return Optional.empty();
        }
    }

    private void updateServerStats(RemoteServer remoteServer, RemoteServerStats statsFromJson) {
        if (statsFromJson == null ? stillOnline(remoteServer) : answered(remoteServer)) {
            return;
        }
        saveStats(remoteServer, statsFromJson, stats -> updateStats(stats, statsFromJson, remoteServer));
    }

    /**
     * Updates the server's stats row, or creates it when there is none. The lock above only covers
     * this instance; the unique key on remote_server_id catches any other writer, and then the row it
     * made is updated instead.
     */
    private void saveStats(RemoteServer server, RemoteServerStats fresh, Consumer<RemoteServerStats> update) {
        Optional<RemoteServerStats> existing = remoteServerStatsRepository.findByRemoteServerId(server.getId());
        if (existing.isPresent()) {
            update.accept(existing.get());
            return;
        }
        try {
            createNewStats(server, fresh);
        } catch (DataIntegrityViolationException e) {
            RemoteServerStats made = remoteServerStatsRepository.findByRemoteServerId(server.getId())
                    .orElseThrow(() -> e);
            LOGGER.info("Stats for server {} were created elsewhere meanwhile; updating that row", server.getId());
            if (fresh != null) {
                // The failed insert gave it an id and version
                fresh.setId(null);
                fresh.setVersioning(null);
            }
            update.accept(made);
        }
    }

    private Optional<Boolean> ensureRemoteScriptAvailable(RemoteServer server, String scriptPath) {
        String cmd = String.format("[ -f \"%s\" ] && echo \"true\" || echo \"false\"", scriptPath);
        RemoteCommandResponse response = remoteCommandService.handleRemoteCommand(cmd, server);

        if (!response.isSuccess()) {
            LOGGER.warn("Failed to check if script exists on server {}: {}", server.getId(), response.getError());
            return Optional.empty(); // command failed
        }

        String result = response.getBoth().trim();
        return Optional.of("true".equals(result)); // script exists or not
    }


    private void uploadScriptToServer(RemoteServer server, String scriptPath, String remoteDir) {
        String uploadCmd = String.format(
                "mkdir -p %s && echo %s | base64 -d > %s && chmod +x %s",
                remoteDir + "/scripts", scriptContentBase64, scriptPath, scriptPath
        );
        remoteCommandService.handleRemoteCommand(uploadCmd, server);
        LOGGER.info("Uploaded script to server {} at {}", server.getId(), scriptPath);
    }

    private void updateStats(RemoteServerStats existingStats, RemoteServerStats statsFromJson, RemoteServer remoteServer) {
        if (statsFromJson == null) {
            LOGGER.error("Server {} set to OFFLINE!", remoteServer.getName());
            existingStats.setStatus(LabStatus.OFFLINE);
            remoteServerStatsService.updateStats(existingStats);
            return;
        }

        int maxRetries = 3;
        for (int retry = 0; retry < maxRetries; retry++) {
            try {
                // Ensure the ID of statsFromJson matches existingStats
                statsFromJson.setId(existingStats.getId());
                statsFromJson.setRemoteServer(remoteServer);
                statsFromJson.setStatus(LabStatus.ACTIVE);

                // Use objectMapper to update the existingStats object
                objectMapper.readerForUpdating(existingStats).readValue(objectMapper.writeValueAsString(statsFromJson));

                remoteServerStatsService.updateStats(existingStats);
                return; // Exit the retry loop if successful

            } catch (JsonProcessingException e) {
                LOGGER.error("Error updating stats: {}", e.getMessage(), e);
                throw new RuntimeException(e);
            } catch (ObjectOptimisticLockingFailureException | StaleObjectStateException e) {
                LOGGER.warn("Optimistic locking failure for server: {}, retry {}", existingStats.getId(), retry + 1);
                if (retry == maxRetries - 1) {
                    LOGGER.error("Failed to update stats after multiple retries for server: {}", existingStats.getId());
                    throw e; // Re-throw the exception if retries are exhausted
                }
                try {
                    Thread.sleep(100 * (retry + 1)); // Exponential backoff
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }


    private void createNewStats(RemoteServer remoteServer, RemoteServerStats statsFromJson) {
        RemoteServerStats stats = statsFromJson != null ? statsFromJson : new RemoteServerStats();
        stats.setRemoteServer(remoteServer);
        if (statsFromJson == null) {
            stats.setStatus(LabStatus.OFFLINE);
        } else if (stats.getStatus() == null) {
            stats.setStatus(LabStatus.ACTIVE);
        }

        RemoteServerStats savedStats = remoteServerStatsService.createStats(stats);
        remoteServer.setRemoteServerStats(savedStats);
        LOGGER.info("Created stats for server {}: hostname {}", remoteServer.getId(), savedStats.getHostname());
    }
}