package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient.Dataset;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import jakarta.annotation.PreDestroy;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps each Security Onion node's datasets in line with the labs: a dataset is loaded while any lab whose
 * environment names it is running or paused, and unloaded when none is (stopped, its environment changed, or the
 * lab deleted). Runs on every lab change and every 20 seconds, so a node that was down, or a load that failed, is
 * put right without anyone acting. The agent does the work in the background; this only asks and reads.
 */
@Service
public class SecurityOnionDatasets {
    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityOnionDatasets.class);
    /** A failed load is tried again after this long, not on every pass. */
    static final Duration RETRY = Duration.ofMinutes(5);
    private static final Set<String> LOADABLE = Set.of("not_loaded", "partial");
    private static final Set<String> UNLOADABLE = Set.of("loaded", "partial");

    /** What staff see for a lab's dataset. */
    public record Status(String dataset, String server, String state, Long records, Long expectedRecords,
                         String message, Instant checkedAt) {
    }

    private final RoomRepository roomRepository;
    private final RemoteServerRepository remoteServerRepository;
    private final SecurityOnionClient client;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;
    private final Map<String, Status> statuses = new ConcurrentHashMap<>();
    private final Map<String, Instant> failedSince = new ConcurrentHashMap<>();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "security-onion-datasets");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean queued = new AtomicBoolean();

    public SecurityOnionDatasets(RoomRepository roomRepository, RemoteServerRepository remoteServerRepository,
                                 SecurityOnionClient client, AuditService auditService,
                                 ApplicationEventPublisher events) {
        this.roomRepository = roomRepository;
        this.remoteServerRepository = remoteServerRepository;
        this.client = client;
        this.auditService = auditService;
        this.events = events;
    }

    @PreDestroy
    void close() {
        runner.shutdownNow();
    }

    /** The dataset of a lab's environment as last seen; null when it has none. */
    public Status status(Room room) {
        String dataset = dataset(room);
        if (dataset == null) {
            return null;
        }
        Status status = statuses.get(dataset);
        return status != null ? status : new Status(dataset, null, "unknown", null, null, "Not checked yet", null);
    }

    /** Lab starts, pauses and stops publish this; one pass runs soon after, however many arrive. */
    @EventListener
    public void onRoomActivity(RoomActivityEvent event) {
        soon();
    }

    public void soon() {
        if (queued.compareAndSet(false, true)) {
            runner.submit(() -> {
                queued.set(false);
                reconcile();
            });
        }
    }

    @Scheduled(fixedDelayString = "${amaterasu.security-onion.reconcile-ms:20000}", initialDelay = 15000)
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void scheduled() {
        soon();
    }

    static String dataset(Room room) {
        Lab environment = room.getEnvironment();
        String dataset = environment != null ? environment.getSecurityOnionDataset() : null;
        return dataset == null || dataset.isBlank() ? null : dataset;
    }

    /** Dataset to whether some lab wants it loaded now; rooms collects each dataset's labs. */
    Map<String, Boolean> wanted(Map<String, List<String>> rooms) {
        Map<String, Boolean> wanted = new TreeMap<>();
        for (Room room : roomRepository.findAll()) {
            String dataset = dataset(room);
            if (dataset != null) {
                wanted.merge(dataset, room.runState() != LabRunState.STOPPED, Boolean::logicalOr);
                rooms.computeIfAbsent(dataset, key -> new java.util.ArrayList<>()).add(room.getId());
            }
        }
        return wanted;
    }

    /** One pass over every Security Onion node. Package-private for tests, which call it directly. */
    synchronized void reconcile() {
        try {
            Map<String, Status> before = new HashMap<>(statuses);
            Map<String, List<String>> rooms = new HashMap<>();
            Map<String, Boolean> wanted = wanted(rooms);
            List<RemoteServer> nodes = remoteServerRepository.findByServerType(ServerType.SECURITY_ONION);
            Instant now = Instant.now();
            if (nodes.isEmpty()) {
                wanted.keySet().forEach(dataset -> statuses.put(dataset, new Status(dataset, null, "no_server", null, null,
                        "No Security Onion server: add one in Admin, Servers", now)));
            }
            for (RemoteServer node : nodes) {
                reconcile(node, wanted, now);
            }
            statuses.keySet().retainAll(wanted.keySet());
            // Staff pages reload on room activity: tell them when what they show changed, and only then
            Set<String> changed = new HashSet<>();
            statuses.forEach((dataset, status) -> {
                if (!same(before.get(dataset), status)) {
                    changed.add(dataset);
                }
            });
            changed.forEach(dataset -> rooms.getOrDefault(dataset, List.of())
                    .forEach(roomId -> events.publishEvent(new RoomActivityEvent(roomId))));
        } catch (RuntimeException e) {
            LOGGER.warn("Security Onion datasets: {}", e.getMessage(), e);
        }
    }

    private void reconcile(RemoteServer node, Map<String, Boolean> wanted, Instant now) {
        Map<String, Dataset> present = new HashMap<>();
        try {
            client.datasets(node).forEach(dataset -> present.put(dataset.name(), dataset));
        } catch (AgentException e) {
            wanted.keySet().forEach(dataset -> statuses.put(dataset, new Status(dataset, node.getName(), "unreachable",
                    null, null, e.full(), now)));
            return;
        }
        Set<String> names = new TreeSet<>(wanted.keySet());
        names.addAll(present.keySet());
        for (String name : names) {
            boolean want = wanted.getOrDefault(name, false);
            Dataset dataset = present.getOrDefault(name, Dataset.missing(name));
            String key = node.getId() + "/" + name;
            String message = null;
            try {
                if ("failed".equals(dataset.state())) {
                    failedSince.putIfAbsent(key, now);
                } else {
                    failedSince.remove(key);
                }
                boolean retry = "failed".equals(dataset.state()) && failedSince.get(key).plus(RETRY).isBefore(now);
                if (want && (LOADABLE.contains(dataset.state()) || retry)) {
                    dataset = client.load(node, name);
                    failedSince.remove(key);
                    record("SECURITY_ONION_LOAD", node, name);
                } else if (!want && UNLOADABLE.contains(dataset.state())) {
                    dataset = client.unload(node, name);
                    record("SECURITY_ONION_UNLOAD", node, name);
                } else if (want && "loaded".equals(dataset.state())) {
                    dataset = client.dataset(node, name);
                }
            } catch (AgentException e) {
                message = e.full();
                LOGGER.warn("Security Onion dataset {} on {}: {}", name, node.getName(), message);
            }
            if (wanted.containsKey(name)) {
                statuses.put(name, new Status(name, node.getName(), dataset.state(), dataset.records(),
                        dataset.expectedRecords(), message != null ? message : describe(dataset, want), now));
            }
        }
    }

    private static boolean same(Status a, Status b) {
        return a != null && b != null && Objects.equals(a.state(), b.state()) && Objects.equals(a.records(), b.records())
                && Objects.equals(a.expectedRecords(), b.expectedRecords()) && Objects.equals(a.message(), b.message());
    }

    private static String describe(Dataset dataset, boolean want) {
        return switch (dataset.state()) {
            case "missing" -> "Not on the node: upload it (lab push-dataset) before starting the lab";
            case "failed" -> "Load failed, tried again within " + RETRY.toMinutes() + " minutes: " + dataset.jobMessage();
            case "loading" -> "Loading; Security Onion takes a minute or two";
            case "unloading" -> "Removing";
            case "loaded" -> dataset.jobMessage() != null ? "Loaded (" + dataset.jobMessage() + ")" : "Loaded";
            case "partial" -> "A load stopped halfway; it is being cleaned up";
            default -> want ? "Waiting to load" : "Not loaded";
        };
    }

    private void record(String action, RemoteServer node, String dataset) {
        LOGGER.info("{} {} on {}", action, dataset, node.getName());
        auditService.recordAs(null, AuditService.SYSTEM, action, "SERVER", node.getId(), node.getName(), null, dataset);
    }
}
