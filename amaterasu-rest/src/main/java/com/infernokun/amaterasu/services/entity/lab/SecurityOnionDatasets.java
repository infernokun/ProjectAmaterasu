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
import java.util.LinkedHashMap;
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
 * put right without anyone acting. The agent does the work in the background; this only asks and reads. With more
 * than one node, a dataset is loaded on one: the first that already holds it, else the first that has it staged.
 */
@Service
public class SecurityOnionDatasets {
    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityOnionDatasets.class);
    /** A failed load is tried again after this long, not on every pass. */
    static final Duration RETRY = Duration.ofMinutes(5);
    private static final Set<String> LOADABLE = Set.of("not_loaded", "partial");
    private static final Set<String> UNLOADABLE = Set.of("loaded", "partial");
    /** States of a dataset a node holds or is working on, so that node keeps it. */
    private static final Set<String> HELD = Set.of("loaded", "loading", "unloading", "partial", "failed");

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
            } else {
                reconcile(nodes, wanted, now);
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

    private void reconcile(List<RemoteServer> nodes, Map<String, Boolean> wanted, Instant now) {
        Map<RemoteServer, Map<String, Dataset>> seen = new LinkedHashMap<>();
        Map<RemoteServer, AgentException> down = new LinkedHashMap<>();
        for (RemoteServer node : nodes) {
            try {
                Map<String, Dataset> present = new HashMap<>();
                client.datasets(node).forEach(dataset -> present.put(dataset.name(), dataset));
                seen.put(node, present);
            } catch (AgentException e) {
                down.put(node, e);
            }
        }
        Set<String> names = new TreeSet<>(wanted.keySet());
        seen.values().forEach(present -> names.addAll(present.keySet()));
        for (String name : names) {
            boolean want = wanted.getOrDefault(name, false);
            RemoteServer owner = owner(name, seen);
            Status status = null;
            for (Map.Entry<RemoteServer, Map<String, Dataset>> entry : seen.entrySet()) {
                RemoteServer node = entry.getKey();
                Dataset dataset = entry.getValue().getOrDefault(name, Dataset.missing(name));
                // Only the owner loads; any node unloads what no lab wants
                if (node != owner && want) {
                    continue;
                }
                Status after = reconcile(node, name, dataset, want, now);
                if (node == owner) {
                    status = after;
                }
            }
            if (!wanted.containsKey(name)) {
                continue;
            }
            if (status == null && !down.isEmpty()) {
                Map.Entry<RemoteServer, AgentException> first = down.entrySet().iterator().next();
                status = new Status(name, first.getKey().getName(), "unreachable", null, null, first.getValue().full(), now);
            } else if (status == null) {
                RemoteServer first = seen.keySet().iterator().next();
                status = new Status(name, first.getName(), "missing", null, null, describe(Dataset.missing(name), want), now);
            }
            statuses.put(name, status);
        }
    }

    /** The node a dataset belongs on: the first holding it, else the first with it staged; null when none has it. */
    private static RemoteServer owner(String name, Map<RemoteServer, Map<String, Dataset>> seen) {
        RemoteServer staged = null;
        for (Map.Entry<RemoteServer, Map<String, Dataset>> entry : seen.entrySet()) {
            Dataset dataset = entry.getValue().get(name);
            if (dataset == null) {
                continue;
            }
            if (HELD.contains(dataset.state())) {
                return entry.getKey();
            }
            if (staged == null && "not_loaded".equals(dataset.state())) {
                staged = entry.getKey();
            }
        }
        return staged;
    }

    /** Loads or unloads one dataset on one node as wanted; the status to show for it there. */
    private Status reconcile(RemoteServer node, String name, Dataset dataset, boolean want, Instant now) {
        String key = node.getId() + "/" + name;
        String message = null;
        try {
            boolean failed = "failed".equals(dataset.state());
            if (failed) {
                failedSince.putIfAbsent(key, now);
            } else {
                failedSince.remove(key);
            }
            // The action that failed is tried again after a wait; the other one at once. Agents before 0.3.0 report
            // only failed loads, without fail-safe unloads
            String failedAction = dataset.jobAction() != null ? dataset.jobAction() : "load";
            boolean due = failed && failedSince.get(key).plus(RETRY).isBefore(now);
            if (want && (LOADABLE.contains(dataset.state()) || failed && (due || !"load".equals(failedAction)))) {
                dataset = client.load(node, name);
                failedSince.remove(key);
                record("SECURITY_ONION_LOAD", node, name);
            } else if (!want && (UNLOADABLE.contains(dataset.state()) || failed && (due || !"unload".equals(failedAction)))) {
                dataset = client.unload(node, name);
                failedSince.remove(key);
                record("SECURITY_ONION_UNLOAD", node, name);
            } else if (want && "loaded".equals(dataset.state())) {
                dataset = client.dataset(node, name);
            }
        } catch (AgentException e) {
            message = e.full();
            LOGGER.warn("Security Onion dataset {} on {}: {}", name, node.getName(), message);
        }
        return new Status(name, node.getName(), dataset.state(), dataset.records(), dataset.expectedRecords(),
                message != null ? message : describe(dataset, want), now);
    }

    private static boolean same(Status a, Status b) {
        return a != null && b != null && Objects.equals(a.state(), b.state()) && Objects.equals(a.records(), b.records())
                && Objects.equals(a.expectedRecords(), b.expectedRecords()) && Objects.equals(a.message(), b.message());
    }

    private static String describe(Dataset dataset, boolean want) {
        return switch (dataset.state()) {
            case "missing" -> "Not on the node: upload it (lab push-dataset) before starting the lab";
            case "failed" -> ("unload".equals(dataset.jobAction()) ? "Removing failed" : "Load failed")
                    + ", tried again within " + RETRY.toMinutes() + " minutes: " + dataset.jobMessage();
            case "loading" -> "Loading; Security Onion takes a minute or two";
            case "unloading" -> "Removing";
            case "loaded" -> dataset.shortOf() != null
                    ? "Loaded, but only " + dataset.expectedRecords() + " of the " + dataset.shortOf()
                    + " records the last full load had"
                    : dataset.jobMessage() != null ? "Loaded (" + dataset.jobMessage() + ")" : "Loaded";
            case "partial" -> "A load or removal stopped halfway; it is being cleaned up";
            default -> want ? "Waiting to load" : "Not loaded";
        };
    }

    private void record(String action, RemoteServer node, String dataset) {
        LOGGER.info("{} {} on {}", action, dataset, node.getName());
        auditService.recordAs(null, AuditService.SYSTEM, action, "SERVER", node.getId(), node.getName(), null, dataset);
    }
}
