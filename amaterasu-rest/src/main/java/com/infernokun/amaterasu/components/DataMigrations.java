package com.infernokun.amaterasu.components;

import com.infernokun.amaterasu.models.PointsHistoryEntry;
import com.infernokun.amaterasu.models.TeamStamp;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.repositories.ctf.CTFEntityRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomUserRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.lab.LabSessionService;
import com.infernokun.amaterasu.utils.AmaterasuConstants;
import com.infernokun.amaterasu.utils.ScenarioText;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.metamodel.mapping.BasicValuedModelPart;
import org.hibernate.type.SqlTypes;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Fills columns added after data already existed. Hibernate adds the columns empty; each step
 * here only touches rows where they are still empty, so running it again changes nothing.
 */
@Slf4j
@Component
@Order(0)
@RequiredArgsConstructor
public class DataMigrations implements ApplicationRunner {
    private static final Set<LabStatus> UP = Set.of(LabStatus.ACTIVE, LabStatus.DEGRADED, LabStatus.PAUSED);
    private final EntityManager entityManager;
    private final CTFEntityRepository ctfEntityRepository;
    private final RoomRepository roomRepository;
    private final LabRepository labRepository;
    private final LabTrackerRepository labTrackerRepository;
    private final JdbcTemplate jdbc;
    private final LabSessionService labSessions;
    private final TeamResolver teamResolver;
    private final RoomUserRepository roomUserRepository;
    private final UserRepository userRepository;
    private final PlatformTransactionManager transactionManager;

    @Override
    public void run(ApplicationArguments args) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        // Plain SQL on columns the entities no longer map, so it runs on its own first
        transaction.executeWithoutResult(status -> siteWideTeams());
        transaction.executeWithoutResult(status -> widenTextColumns());
        transaction.executeWithoutResult(status -> refreshEnumChecks());
        transaction.executeWithoutResult(status -> {
            publishExistingLabs();
            publishExistingRooms();
            siteTeamsForExistingLabs();
            orderExistingChallenges();
            mergeRoomsAndLabs();
            runStateForExistingLabs();
            targetsForWaitingPlayers();
            sessionsForRunningLabs();
            teamsOnExistingScores();
        });
    }

    /**
     * Scores from before each one carried the team it counted for: points history, solves and hints count for the
     * team the player is on now, as the boards counted them until then.
     */
    public void teamsOnExistingScores() {
        int seats = 0;
        int answers = 0;
        for (Room room : roomRepository.findAll()) {
            Map<String, Team> teams = teamResolver.teamsByUser(room);
            for (RoomUser seat : roomUserRepository.findByRoomId(room.getId())) {
                Team team = seat.getUser() != null ? teams.get(seat.getUser().getId()) : null;
                TeamStamp stamp = new TeamStamp(team != null ? team.getId() : null, room.effectiveTeamMode());
                List<PointsHistoryEntry> history = seat.getPointsHistory();
                if (history != null && history.stream().anyMatch(entry -> entry != null && entry.getTeamMode() == null)) {
                    List<PointsHistoryEntry> stamped = new ArrayList<>();
                    for (PointsHistoryEntry entry : history) {
                        if (entry != null && entry.getTeamMode() == null) {
                            entry = new PointsHistoryEntry(entry.getTimestamp(), entry.getTotalPoints(), entry.getPointsChange(),
                                    entry.getReason(), entry.getAwardedBy(), entry.getKind()).stamped(stamp);
                        }
                        stamped.add(entry);
                    }
                    seat.setPointsHistory(stamped);
                    roomUserRepository.save(seat);
                    seats++;
                }
                // Bulk updates, so the answers' last attempt times stay as they were
                answers += entityManager.createQuery("UPDATE CTFEntityAnswer a SET a.teamId = :team, a.teamMode = :mode"
                                + " WHERE a.roomUser.id = :seat AND a.correct = true AND a.teamMode IS NULL")
                        .setParameter("team", stamp.teamId()).setParameter("mode", stamp.mode()).setParameter("seat", seat.getId())
                        .executeUpdate();
                entityManager.createQuery("UPDATE CTFEntityHintUsage h SET h.teamId = :team, h.teamMode = :mode"
                                + " WHERE h.teamMode IS NULL AND h.ctfEntityAnswer.id IN"
                                + " (SELECT a.id FROM CTFEntityAnswer a WHERE a.roomUser.id = :seat)")
                        .setParameter("team", stamp.teamId()).setParameter("mode", stamp.mode()).setParameter("seat", seat.getId())
                        .executeUpdate();
            }
        }
        if (seats > 0 || answers > 0) {
            log.info("Stamped the current team on the scores of {} players and {} solves", seats, answers);
        }
    }

    /** Labs from before drafts existed were already visible to teams, so they stay published. */
    void publishExistingLabs() {
        int updated = entityManager.createQuery("UPDATE Lab l SET l.published = true WHERE l.published IS NULL")
                .executeUpdate();
        if (updated > 0) {
            log.info("Marked {} existing labs as published", updated);
        }
    }

    /** Labs (rooms) from before drafts existed were already open to players. */
    void publishExistingRooms() {
        int updated = entityManager.createQuery("UPDATE Room r SET r.published = true WHERE r.published IS NULL")
                .executeUpdate();
        if (updated > 0) {
            log.info("Marked {} existing labs as published", updated);
        }
    }

    /**
     * Labs from before staff started them: running when a copy is up, else stopped. Opening and closing times already
     * past count as acted on, so the schedule does not start or stop them now.
     */
    public void runStateForExistingLabs() {
        java.time.Instant now = java.time.Instant.now();
        int filled = 0;
        for (Room room : roomRepository.findAll()) {
            if (room.getLabState() != null) {
                continue;
            }
            boolean up = room.getEnvironment() != null && copiesOf(room).stream()
                    .anyMatch(tracker -> tracker.getLabStatus() == LabStatus.ACTIVE || tracker.getLabStatus() == LabStatus.DEGRADED);
            room.setLabState(up ? LabRunState.RUNNING : LabRunState.STOPPED);
            if (up) {
                room.setLabStartedAt(now);
                room.setLabStateAt(now);
            }
            if (room.getAutoRun() == null) {
                room.setAutoRun(true);
            }
            if (room.getOpensAt() != null && !now.isBefore(room.getOpensAt())) {
                room.setAutoStartedFor(room.getOpensAt());
            }
            if (room.getClosesAt() != null && !now.isBefore(room.getClosesAt())) {
                room.setAutoStoppedFor(room.getClosesAt());
            }
            roomRepository.save(room);
            filled++;
        }
        if (filled > 0) {
            log.info("Set the run state of {} existing labs", filled);
        }
    }

    private List<LabTracker> copiesOf(Room room) {
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            return labTrackerRepository.findByRoomId(room.getId());
        }
        return room.effectiveMode().ownsCopies()
                ? labTrackerRepository.findByLabStarted(room.getEnvironment()).stream().filter(tracker -> !tracker.isShared() && !tracker.isTestCopy()).toList()
                : List.of();
    }

    /**
     * Labs running or paused from before sessions get an open one, joined by the players of the copies that are up
     * (a team's members, a player's own; everyone seated for a shared copy), so nobody has to join again mid-event.
     */
    public void sessionsForRunningLabs() {
        java.time.Instant now = java.time.Instant.now();
        int opened = 0;
        for (Room room : roomRepository.findAll()) {
            if (room.effectiveMode() == EnvironmentMode.NONE || room.runState() == LabRunState.STOPPED
                    || labSessions.current(room.getId()).isPresent()) {
                continue;
            }
            java.time.Instant since = room.getLabStartedAt() != null ? room.getLabStartedAt() : now;
            labSessions.begin(room, room.getLabStateBy() != null ? room.getLabStateBy() : AuditService.SYSTEM, since);
            if (room.runState() == LabRunState.PAUSED) {
                labSessions.paused(room, room.getLabStateAt() != null ? room.getLabStateAt() : now);
            }
            Set<String> userIds = new LinkedHashSet<>();
            for (LabTracker tracker : copiesOf(room)) {
                if (!UP.contains(tracker.getLabStatus())) {
                    continue;
                }
                if (tracker.isShared()) {
                    roomUserRepository.findByRoomId(room.getId()).stream()
                            .filter(seat -> seat.getUser() != null && (seat.getRoomUserStatus() == null || !seat.getRoomUserStatus().isOut()))
                            .forEach(seat -> userIds.add(seat.getUser().getId()));
                } else if (tracker.getOwnerUserId() != null) {
                    userIds.add(tracker.getOwnerUserId());
                } else if (tracker.getLabOwner() != null && teamResolver.playsIn(room, tracker.getLabOwner())) {
                    teamResolver.members(room, tracker.getLabOwner()).forEach(member -> userIds.add(member.getId()));
                }
            }
            for (String userId : userIds) {
                userRepository.findById(userId).ifPresent(user -> labSessions.record(room, user,
                        room.effectiveMode().ownsCopies() ? teamResolver.teamOf(room, user) : null));
            }
            opened++;
        }
        if (opened > 0) {
            log.info("Opened a session for {} running labs", opened);
        }
    }

    /** Places in line from before team copies queued were all for the player's own copy. */
    void targetsForWaitingPlayers() {
        int updated = entityManager.createQuery(
                        "UPDATE PlayerCopyWait w SET w.target = CONCAT('player:', w.userId) WHERE w.target IS NULL")
                .executeUpdate();
        if (updated > 0) {
            log.info("Named the copy of {} places in line", updated);
        }
    }

    /** Labs from before per-lab teams keep using the site teams. */
    public void siteTeamsForExistingLabs() {
        int updated = entityManager.createQuery("UPDATE Room r SET r.teamMode = :site WHERE r.teamMode IS NULL")
                .setParameter("site", TeamMode.SITE)
                .executeUpdate();
        if (updated > 0) {
            log.info("Existing labs keep the site teams: {} set to team mode SITE", updated);
        }
    }

    /**
     * Challenges without a position get one after the room's positioned challenges, in the order
     * rooms used to show them: by category, then points.
     */
    void orderExistingChallenges() {
        List<CTFEntity> unordered = ctfEntityRepository.findAll().stream()
                .filter(challenge -> challenge.getSortOrder() == null && challenge.getRoom() != null)
                .toList();
        if (unordered.isEmpty()) {
            return;
        }
        Map<String, List<CTFEntity>> byRoom = unordered.stream()
                .collect(Collectors.groupingBy(challenge -> challenge.getRoom().getId()));
        byRoom.forEach((roomId, challenges) -> {
            int next = ctfEntityRepository.findByRoomId(roomId).stream()
                    .map(CTFEntity::getSortOrder).filter(Objects::nonNull)
                    .max(Integer::compare).map(max -> max + 1).orElse(0);
            List<CTFEntity> sorted = challenges.stream().sorted(Comparator
                    .comparing((CTFEntity challenge) -> challenge.getCategory() == null ? "" : challenge.getCategory())
                    .thenComparing(challenge -> challenge.getPoints() == null ? 0 : challenge.getPoints())
                    .thenComparing(challenge -> challenge.getQuestion() == null ? "" : challenge.getQuestion()))
                    .toList();
            for (CTFEntity challenge : sorted) {
                challenge.setSortOrder(next++);
            }
            ctfEntityRepository.saveAll(sorted);
        });
        log.info("Gave {} existing challenges a position in their room", unordered.size());
    }

    /**
     * Rooms and labs became one concept. On the first start after that, each room is paired with the
     * lab definition most of its challenges used (each team keeps its own copy, as before) or with
     * none, and gets a scenario from what it had. Every published lab definition no room uses gets a
     * lab of its own, so it can still be started. Later starts change nothing.
     */
    public void mergeRoomsAndLabs() {
        List<Room> rooms = roomRepository.findAll();
        List<Room> unpaired = rooms.stream().filter(room -> room.getEnvironmentMode() == null).toList();
        boolean firstRun = rooms.isEmpty() || !unpaired.isEmpty();
        if (!firstRun) {
            return;
        }
        Map<String, Lab> labs = labRepository.findAll().stream()
                .collect(Collectors.toMap(Lab::getId, lab -> lab, (a, b) -> a, LinkedHashMap::new));
        for (Room room : unpaired) {
            List<CTFEntity> challenges = ctfEntityRepository.findByRoomId(room.getId());
            Optional<Lab> environment = mostUsedLab(challenges, labs);
            room.setEnvironment(environment.orElse(null));
            room.setEnvironmentMode(environment.isPresent() ? EnvironmentMode.PER_TEAM : EnvironmentMode.NONE);
            if (room.getScenario() == null || room.getScenario().isBlank()) {
                room.setScenario(ScenarioText.forExisting(room.getName(), environment.orElse(null), challenges.size()));
            }
            roomRepository.save(room);
            log.info("Room {} is now a lab with {}", room.getName(),
                    environment.map(lab -> "environment " + lab.getName() + " (one copy per team)").orElse("no environment"));
        }

        Set<String> used = roomRepository.findAll().stream().map(Room::getEnvironmentId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<String> names = new HashSet<>();
        roomRepository.findAll().forEach(room -> names.add(room.getName() == null ? "" : room.getName().toLowerCase()));
        for (Lab lab : labs.values()) {
            if (used.contains(lab.getId()) || !Boolean.TRUE.equals(lab.getPublished())) {
                continue;
            }
            String name = freeName(lab.getName(), names);
            names.add(name.toLowerCase());
            Room room = Room.builder()
                    .name(name)
                    .surroundTag(AmaterasuConstants.DEFAULT_SURROUND_TAG)
                    .scenario(ScenarioText.forExisting(name, lab, 0))
                    .environment(lab)
                    .environmentMode(EnvironmentMode.PER_TEAM)
                    .build();
            roomRepository.save(room);
            log.info("Lab definition {} had no room, so it got the lab {}", lab.getName(), name);
        }
    }

    /** The lab definition most of the challenges use; ties go to the one used first. */
    static Optional<Lab> mostUsedLab(List<CTFEntity> challenges, Map<String, Lab> labs) {
        Map<String, Integer> uses = new LinkedHashMap<>();
        challenges.stream()
                .sorted(Comparator.comparing(CTFEntity::getSortOrder, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(CTFEntity::getLabId)
                .filter(id -> id != null && labs.containsKey(id))
                .forEach(id -> uses.merge(id, 1, Integer::sum));
        return uses.entrySet().stream()
                .max(Comparator.comparingInt(Map.Entry<String, Integer>::getValue)
                        .thenComparing(entry -> -indexOf(uses, entry.getKey())))
                .map(entry -> labs.get(entry.getKey()));
    }

    private static int indexOf(Map<String, Integer> uses, String key) {
        int i = 0;
        for (String id : uses.keySet()) {
            if (id.equals(key)) {
                return i;
            }
            i++;
        }
        return i;
    }

    private static String freeName(String name, Set<String> taken) {
        String base = name == null || name.isBlank() ? "Lab" : name.trim();
        String candidate = base;
        for (int n = 2; taken.contains(candidate.toLowerCase()); n++) {
            candidate = base + " (" + n + ")";
        }
        return candidate;
    }

    /**
     * Teams became site-wide and admin-managed, and nobody joins a lab. Each team that lived inside a
     * lab becomes a site team, merged into the one with the same name if there is one; its copies go
     * with it. A user who was on several keeps the one they joined most recently. Copies with no team
     * and no lab become the solo copy. Runs while room_user still has its lab team column, which it
     * drops at the end.
     */
    public void siteWideTeams() {
        if (!columnExists("room_user", "lab_team_id") || !columnExists("team", "room_id")) {
            return;
        }
        record TeamRow(String id, String name, String roomId) {
        }
        List<TeamRow> teams = jdbc.query("SELECT id, name, room_id FROM team ORDER BY created_at NULLS FIRST, id",
                (rs, i) -> new TeamRow(rs.getString("id"), rs.getString("name"), rs.getString("room_id")));
        Map<String, String> byName = new HashMap<>();
        Map<String, String> names = new HashMap<>();
        teams.forEach(team -> names.put(team.id(), team.name()));
        teams.stream().filter(team -> team.roomId() == null)
                .forEach(team -> byName.putIfAbsent(key(team.name()), team.id()));
        Map<String, String> target = new LinkedHashMap<>();
        for (TeamRow team : teams) {
            if (team.roomId() == null) {
                continue;
            }
            String site = byName.putIfAbsent(key(team.name()), team.id());
            target.put(team.id(), site != null ? site : team.id());
        }

        record Membership(String userId, String teamId, LocalDateTime at) {
        }
        List<Membership> memberships = new ArrayList<>(jdbc.query(
                "SELECT id, team_id, updated_at, created_at FROM users WHERE team_id IS NOT NULL",
                (rs, i) -> new Membership(rs.getString("id"), rs.getString("team_id"),
                        time(rs.getTimestamp("updated_at"), rs.getTimestamp("created_at")))));
        memberships.addAll(jdbc.query(
                "SELECT user_id, lab_team_id, updated_at, created_at FROM room_user WHERE lab_team_id IS NOT NULL",
                (rs, i) -> new Membership(rs.getString("user_id"),
                        target.getOrDefault(rs.getString("lab_team_id"), rs.getString("lab_team_id")),
                        time(rs.getTimestamp("updated_at"), rs.getTimestamp("created_at")))));
        Map<String, List<Membership>> byUser = memberships.stream()
                .collect(Collectors.groupingBy(Membership::userId, LinkedHashMap::new, Collectors.toList()));
        byUser.forEach((userId, list) -> {
            Membership latest = list.stream().max(Comparator.comparing(Membership::at)).orElseThrow();
            jdbc.update("UPDATE users SET team_id = ? WHERE id = ?", latest.teamId(), userId);
            Set<String> on = list.stream().map(Membership::teamId).collect(Collectors.toCollection(java.util.TreeSet::new));
            String username = jdbc.queryForObject("SELECT username FROM users WHERE id = ?", String.class, userId);
            if (on.size() > 1) {
                log.info("Teams: {} was on {}; kept {}, the most recent", username,
                        on.stream().map(names::get).toList(), names.get(latest.teamId()));
            } else {
                log.info("Teams: {} is on {}", username, names.get(latest.teamId()));
            }
        });

        jdbc.update("UPDATE room_user SET lab_team_id = NULL");
        target.forEach((labTeam, site) -> {
            if (labTeam.equals(site)) {
                log.info("Teams: {} is now a site team", names.get(labTeam));
                return;
            }
            int moved = jdbc.update("UPDATE lab_tracker SET team_id = ? WHERE team_id = ?", site, labTeam);
            jdbc.update("UPDATE users SET team_id = ? WHERE team_id = ?", site, labTeam);
            jdbc.update("DELETE FROM team WHERE id = ?", labTeam);
            log.info("Teams: {} ({}) merged into the site team of that name, with {} copies", names.get(labTeam), labTeam, moved);
        });
        int solo = jdbc.update("UPDATE lab_tracker SET solo = TRUE WHERE team_id IS NULL AND room_id IS NULL"
                + " AND solo IS NULL AND lab_status <> 'DELETED'");
        if (solo > 0) {
            log.info("Teams: {} copies without a team or lab became solo copies", solo);
        }
        jdbc.execute("ALTER TABLE room_user DROP COLUMN lab_team_id");
        jdbc.execute("ALTER TABLE team DROP COLUMN room_id");
        jdbc.execute("ALTER TABLE room DROP COLUMN IF EXISTS team_mode");
        jdbc.execute("ALTER TABLE room DROP COLUMN IF EXISTS max_team_size");
    }

    /** Text authors write was varchar(255), so anything longer failed to save; ddl-auto never widens a column. */
    static final List<List<String>> TEXT_COLUMNS = List.of(List.of("lab", "description"), List.of("team", "description"),
            List.of("ctf_entity", "question"), List.of("ctf_entity", "description"),
            List.of("ctf_entity", "solution_explanation"), List.of("hints", "hint"), List.of("flags", "flag"));

    /**
     * Schema update creates a check constraint listing an enum's values when it creates the column, and never
     * refreshes it, so a value added later (a new lab type, a new question type) fails to insert. Rewrites each
     * such constraint that is missing a current value.
     */
    void refreshEnumChecks() {
        if (!isPostgres()) {
            return;
        }
        Map<String, List<String>> columns = new TreeMap<>();
        entityManager.getEntityManagerFactory().unwrap(SessionFactoryImplementor.class).getMappingMetamodel()
                .forEachEntityDescriptor(entity -> entity.forEachAttributeMapping(attribute -> {
                    if (attribute instanceof BasicValuedModelPart basic
                            && basic.getJavaType().getJavaTypeClass().isEnum()
                            && SqlTypes.isCharacterType(basic.getJdbcMapping().getJdbcType().getDdlTypeCode())) {
                        List<String> values = new ArrayList<>();
                        for (Object constant : basic.getJavaType().getJavaTypeClass().getEnumConstants()) {
                            values.add(((Enum<?>) constant).name());
                        }
                        columns.put(basic.getContainingTableExpression() + "." + basic.getSelectionExpression(), values);
                    }
                }));
        columns.forEach((key, values) -> {
            String table = key.substring(0, key.indexOf('.'));
            String column = key.substring(key.indexOf('.') + 1);
            String name = table + "_" + column + "_check";
            List<String> definitions = jdbc.queryForList("SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c"
                    + " JOIN pg_class t ON t.oid = c.conrelid WHERE c.contype = 'c' AND t.relname = ? AND c.conname = ?",
                    String.class, table, name);
            if (definitions.isEmpty() || values.stream().allMatch(value -> definitions.get(0).contains("'" + value + "'"))) {
                return;
            }
            String allowed = values.stream().map(value -> "'" + value + "'").collect(Collectors.joining(", "));
            jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT " + name);
            jdbc.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + name + " CHECK (" + column + " IN (" + allowed + "))");
            log.info("Refreshed {} to allow {}", name, values);
        });
    }

    private boolean isPostgres() {
        Boolean postgres = jdbc.execute((java.sql.Connection connection) ->
                connection.getMetaData().getDatabaseProductName().toLowerCase().contains("postgres"));
        return Boolean.TRUE.equals(postgres);
    }

    void widenTextColumns() {
        for (List<String> column : TEXT_COLUMNS) {
            List<String> types = jdbc.queryForList("SELECT data_type FROM information_schema.columns"
                    + " WHERE LOWER(table_name) = ? AND LOWER(column_name) = ?", String.class, column.get(0), column.get(1));
            if (types.stream().anyMatch(type -> type != null && type.equalsIgnoreCase("character varying"))) {
                jdbc.execute("ALTER TABLE " + column.get(0) + " ALTER COLUMN " + column.get(1) + " TYPE TEXT");
                log.info("Widened {}.{} to TEXT", column.get(0), column.get(1));
            }
        }
    }

    private boolean columnExists(String table, String column) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns"
                + " WHERE LOWER(table_name) = ? AND LOWER(column_name) = ?", Integer.class, table, column);
        return count != null && count > 0;
    }

    private static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static LocalDateTime time(java.sql.Timestamp updated, java.sql.Timestamp created) {
        java.sql.Timestamp at = updated != null ? updated : created;
        return at != null ? at.toLocalDateTime() : LocalDateTime.MIN;
    }
}
