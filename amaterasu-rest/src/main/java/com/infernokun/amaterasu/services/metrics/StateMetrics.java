package com.infernokun.amaterasu.services.metrics;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomStandings;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.services.entity.ctf.RoomPlayService;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentStatuses;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static com.infernokun.amaterasu.services.metrics.AmaterasuMetrics.orEmpty;

/**
 * Gauges of the event's state (servers, labs, copies, sessions, accounts, team points), read from the database in a
 * few grouped queries every {@code amaterasu.metrics.refresh-ms} and served from memory on each scrape. A series whose
 * lab, copy or server is gone disappears on the next refresh.
 */
@Component
@RequiredArgsConstructor
public class StateMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger(StateMetrics.class);

    public static final String STARTING = "STARTING";
    public static final String RUNNING = "RUNNING";
    public static final String DEGRADED = "DEGRADED";
    public static final String PAUSING = "PAUSING";
    public static final String PAUSED = "PAUSED";
    public static final String STOPPING = "STOPPING";
    public static final String FAILED = "FAILED";
    public static final String STOPPED = "STOPPED";

    private static final Set<LabStatus> DEGRADED_STATUSES = Set.of(LabStatus.DEGRADED, LabStatus.ACTIVE_FAILED,
            LabStatus.FAILED_ACTIVE);

    private final EntityManager entityManager;
    private final RemoteServerRepository remoteServerRepository;
    private final RoomRepository roomRepository;
    private final RoomPlayService roomPlayService;
    private final LabActionGuard labActionGuard;
    private final PlayerActivity activity;
    private final MeterRegistry registry;
    private final PlatformTransactionManager transactionManager;

    private final Map<String, MultiGauge> gauges = new ConcurrentHashMap<>();
    /** The values behind each gauge's rows, held here so they outlive the refresh that made them. */
    private final Map<String, Map<Tags, Number>> values = new ConcurrentHashMap<>();

    record LabRow(String id, String name, boolean published, LabRunState state, EnvironmentMode mode,
                  String environmentId, String environmentName) {
    }

    @Scheduled(fixedDelayString = "${amaterasu.metrics.refresh-ms:15000}", initialDelay = 5000)
    public void refresh() {
        read("servers", this::servers);
        List<LabRow> labs = read("labs", this::labs);
        if (labs != null) {
            read("copies", () -> copies(labs));
            Set<String> openRooms = read("sessions", () -> sessions(labs));
            if (openRooms != null) {
                read("team points", () -> teamPoints(openRooms));
            }
        }
        read("accounts", this::accounts);
        Map<Tags, Number> active = byRole();
        activity.activeByRole().forEach((role, count) -> active.merge(Tags.of("role", role), count, StateMetrics::sum));
        publish("amaterasu.players.active", "Accounts that sent an API request in the last 5 minutes, by role", active);
    }

    /** Each part reads in its own transaction, so one failing leaves the others' gauges as they were. */
    private <T> T read(String part, Supplier<T> reader) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setReadOnly(true);
        try {
            return transaction.execute(status -> reader.get());
        } catch (RuntimeException e) {
            LOGGER.warn("Metrics: could not read {}: {}", part, e.getMessage());
            return null;
        }
    }

    private void read(String part, Runnable reader) {
        read(part, () -> {
            reader.run();
            return Boolean.TRUE;
        });
    }

    private void servers() {
        Map<Tags, Number> up = new LinkedHashMap<>();
        for (RemoteServer server : remoteServerRepository.findAll()) {
            up.put(Tags.of("server", orEmpty(server.getName()), "type", serverType(server.getServerType())),
                    EnvironmentAvailabilityService.online(server) ? 1 : 0);
        }
        publish("amaterasu.server.up", "1 when the server's last check found it usable, else 0", up);
    }

    static String serverType(ServerType type) {
        if (type == null) {
            return "unknown";
        }
        return switch (type) {
            case PROXMOX -> "proxmox";
            case DOCKER_HOST -> "docker";
            case SECURITY_ONION -> "security_onion";
            case UNKNOWN -> "unknown";
        };
    }

    private List<LabRow> labs() {
        List<Object[]> rows = entityManager.createQuery("select r.id, r.name, r.published, r.labState, r.environmentMode,"
                + " e.id, e.name from Room r left join r.environment e", Object[].class).getResultList();
        List<LabRow> labs = new ArrayList<>();
        for (Object[] row : rows) {
            String environmentId = (String) row[5];
            EnvironmentMode mode = environmentId == null || row[4] == null ? EnvironmentMode.NONE : (EnvironmentMode) row[4];
            labs.add(new LabRow((String) row[0], orEmpty((String) row[1]), !Boolean.FALSE.equals(row[2]),
                    row[3] == null ? LabRunState.STOPPED : (LabRunState) row[3], mode, environmentId,
                    orEmpty((String) row[6])));
        }

        Map<Tags, Number> counts = new LinkedHashMap<>();
        for (boolean published : new boolean[]{true, false}) {
            for (LabRunState state : LabRunState.values()) {
                counts.put(labTags(published, state), 0);
            }
        }
        Map<Tags, Number> info = new LinkedHashMap<>();
        for (LabRow lab : labs) {
            counts.merge(labTags(lab.published(), lab.state()), 1, StateMetrics::sum);
            info.put(Tags.of("lab", lab.name(), "environment", lab.environmentName(),
                    "published", Boolean.toString(lab.published()), "run_state", lab.state().name()), 1);
        }
        publish("amaterasu.labs", "Labs by whether they are published and their run state", counts);
        publish("amaterasu.lab.info", "1 per lab, with its environment, published flag and run state", info);
        return labs;
    }

    private static Tags labTags(boolean published, LabRunState state) {
        return Tags.of("published", Boolean.toString(published), "run_state", state.name());
    }

    private void copies(List<LabRow> labs) {
        Map<String, String> labNames = new HashMap<>();
        Map<String, List<String>> ownedByEnvironment = new HashMap<>();
        for (LabRow lab : labs) {
            labNames.put(lab.id(), lab.name());
            if (lab.mode().ownsCopies()) {
                ownedByEnvironment.computeIfAbsent(lab.environmentId(), key -> new ArrayList<>()).add(lab.name());
            }
        }
        List<Object[]> rows = entityManager.createQuery("select t.id, l.id, l.name, s.name, t.labStatus, t.startingSince,"
                        + " t.roomId, t.testRoomId, t.testerUserId, o.name, t.solo, t.ownerUserId, t.vms"
                        + " from LabTracker t left join t.labStarted l left join t.remoteServer s left join t.labOwner o"
                        + " where t.labStatus is null or t.labStatus <> :deleted", Object[].class)
                .setParameter("deleted", LabStatus.DELETED).getResultList();

        Map<Tags, Number> counts = new LinkedHashMap<>();
        Map<Tags, Number> info = new LinkedHashMap<>();
        Map<Tags, Number> vmInfo = new LinkedHashMap<>();
        for (Object[] row : rows) {
            String id = (String) row[0];
            String environmentId = (String) row[1];
            String environment = orEmpty((String) row[2]);
            String server = orEmpty((String) row[3]);
            String roomId = (String) row[6];
            String testRoomId = (String) row[7];
            boolean test = row[8] != null;
            String team = orEmpty((String) row[9]);
            @SuppressWarnings("unchecked")
            List<ProxmoxVM> vms = row[12] instanceof List<?> list ? (List<ProxmoxVM>) list : List.of();
            String state = copyState((LabStatus) row[4], (Instant) row[5], labActionGuard.actionFor(id), vms);

            String lab;
            if (roomId != null || testRoomId != null) {
                lab = orEmpty(labNames.get(roomId != null ? roomId : testRoomId));
            } else {
                List<String> using = ownedByEnvironment.getOrDefault(environmentId, List.of());
                lab = using.size() == 1 ? using.getFirst() : "";
            }
            String kind = test ? "test" : roomId != null ? "shared" : Boolean.TRUE.equals(row[10]) ? "solo"
                    : row[11] != null ? "player" : "team";
            String testLabel = Boolean.toString(test);

            counts.merge(Tags.of("lab", lab, "environment", environment, "server", server, "state", state, "test", testLabel),
                    1, StateMetrics::sum);
            if (STOPPED.equals(state)) {
                continue;
            }
            info.put(Tags.of("copy", id, "lab", lab, "environment", environment, "server", server, "state", state,
                    "team", "team".equals(kind) ? team : "", "kind", kind, "test", testLabel), 1);
            for (ProxmoxVM vm : vms) {
                if (vm != null && vm.getVmid() > 0) {
                    vmInfo.put(Tags.of("copy", id, "lab", lab, "server", server, "vmid", Integer.toString(vm.getVmid())), 1);
                }
            }
        }
        publish("amaterasu.lab.copies", "Environment copies by lab, environment, server and state", counts);
        publish("amaterasu.lab.copy.info", "1 per deployed copy; copy is its Compose project name", info);
        publish("amaterasu.lab.copy.vm.info", "1 per VM of a deployed copy, by Proxmox VMID", vmInfo);
    }

    /**
     * A copy's state as staff see it: an action under way first, then the stored status. A Proxmox copy whose guest
     * agent has not answered yet is still STARTING.
     */
    static String copyState(LabStatus status, Instant startingSince, String pending, List<ProxmoxVM> vms) {
        if (LabActionGuard.STARTING.equals(pending) || LabActionGuard.RESUMING.equals(pending) || startingSince != null) {
            return STARTING;
        }
        if (LabActionGuard.PAUSING.equals(pending)) {
            return PAUSING;
        }
        if (LabActionGuard.STOPPING.equals(pending) || LabActionGuard.REMOVING.equals(pending)) {
            return STOPPING;
        }
        if (status == null) {
            return STOPPED;
        }
        if (status == LabStatus.ACTIVE || DEGRADED_STATUSES.contains(status)) {
            if (EnvironmentStatuses.startingUp(vms)) {
                return STARTING;
            }
            return status == LabStatus.ACTIVE ? RUNNING : DEGRADED;
        }
        return switch (status) {
            case PAUSED -> PAUSED;
            case FAILED -> FAILED;
            default -> STOPPED;
        };
    }

    /** Open sessions and who joined them; returns the labs that have one. */
    private Set<String> sessions(List<LabRow> labs) {
        List<Object[]> open = entityManager.createQuery(
                "select s.id, s.roomId from LabSession s where s.endedAt is null", Object[].class).getResultList();
        Map<String, String> roomOfSession = new HashMap<>();
        open.forEach(row -> roomOfSession.put((String) row[0], (String) row[1]));

        Map<String, long[]> joined = new HashMap<>();
        if (!roomOfSession.isEmpty()) {
            entityManager.createQuery("select p.sessionId, count(p), count(distinct p.teamId) from LabSessionPlayer p"
                            + " where p.sessionId in :ids group by p.sessionId", Object[].class)
                    .setParameter("ids", roomOfSession.keySet()).getResultList()
                    .forEach(row -> joined.merge(roomOfSession.get((String) row[0]),
                            new long[]{((Number) row[1]).longValue(), ((Number) row[2]).longValue()},
                            (a, b) -> new long[]{a[0] + b[0], a[1] + b[1]}));
        }

        Map<Tags, Number> players = new LinkedHashMap<>();
        Map<Tags, Number> teams = new LinkedHashMap<>();
        for (LabRow lab : labs) {
            long[] counts = joined.getOrDefault(lab.id(), new long[]{0, 0});
            players.merge(Tags.of("lab", lab.name()), counts[0], StateMetrics::sum);
            teams.merge(Tags.of("lab", lab.name()), counts[1], StateMetrics::sum);
        }
        publish("amaterasu.lab.players", "Players in the lab's open session", players);
        publish("amaterasu.lab.teams", "Teams with a player in the lab's open session", teams);
        publish("amaterasu.sessions.active", "Lab sessions open now (running or paused)",
                Map.of(Tags.empty(), roomOfSession.size()));
        return new HashSet<>(roomOfSession.values());
    }

    private void teamPoints(Set<String> roomIds) {
        Map<Tags, Number> points = new LinkedHashMap<>();
        if (!roomIds.isEmpty()) {
            for (Room room : roomRepository.findAllByIdIn(List.copyOf(roomIds))) {
                for (RoomStandings.TeamRow row : roomPlayService.teamPoints(room)) {
                    points.merge(Tags.of("lab", orEmpty(room.getName()), "team", orEmpty(row.name())), row.points(),
                            StateMetrics::sum);
                }
            }
        }
        publish("amaterasu.team.points", "Each team's points in labs with an open session", points);
    }

    private void accounts() {
        Map<Tags, Number> users = byRole();
        entityManager.createQuery("select u.role, count(u) from User u group by u.role", Object[].class).getResultList()
                .forEach(row -> users.merge(Tags.of("role", row[0] != null ? ((Role) row[0]).name() : ""),
                        ((Number) row[1]).longValue(), StateMetrics::sum));
        publish("amaterasu.users", "Accounts by role", users);
        Long teams = entityManager.createQuery("select count(t) from Team t", Long.class).getSingleResult();
        publish("amaterasu.teams", "Teams, site and lab teams together", Map.of(Tags.empty(), teams));
    }

    private static Map<Tags, Number> byRole() {
        Map<Tags, Number> counts = new LinkedHashMap<>();
        for (Role role : Role.values()) {
            counts.put(Tags.of("role", role.name()), 0);
        }
        return counts;
    }

    private static Number sum(Number a, Number b) {
        return a.longValue() + b.longValue();
    }

    private void publish(String name, String description, Map<Tags, Number> rows) {
        MultiGauge gauge = gauges.computeIfAbsent(name, key -> MultiGauge.builder(key).description(description).register(registry));
        Map<Tags, Number> held = Map.copyOf(rows);
        values.put(name, held);
        gauge.register(held.entrySet().stream().map(row -> MultiGauge.Row.of(row.getKey(), row.getValue())).toList(), true);
    }
}
