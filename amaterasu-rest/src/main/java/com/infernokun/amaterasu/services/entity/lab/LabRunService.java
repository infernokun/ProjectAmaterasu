package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabRunView.Roster;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Staff start, pause and stop a whole lab. Start lab lets arriving players get their copies; Pause lab pauses every
 * copy (they keep their state and resume when players arrive after the next start); Stop lab stops every copy and
 * empties the waiting line. Staff may also prepare copies ahead for a roster (chosen teams, chosen players, or
 * everyone who can see the lab), a few at a time. With autoRun, a lab starts itself at opensAt (its saved roster
 * prepared prepareLeadMinutes earlier) and stops itself at closesAt; each time acts once, stored on the lab, so a
 * restart neither repeats nor misses it. Every action is audited, automatic ones as the system.
 */
@Service
public class LabRunService {
    private static final Logger LOGGER = LoggerFactory.getLogger(LabRunService.class);
    public static final String STARTED = "LAB_RUN_STARTED";
    public static final String PAUSED = "LAB_RUN_PAUSED";
    public static final String STOPPED = "LAB_RUN_STOPPED";
    public static final String PREPARED = "LAB_RUN_PREPARED";
    public static final String AUTO_STARTED = "LAB_RUN_AUTO_STARTED";
    public static final String AUTO_STOPPED = "LAB_RUN_AUTO_STOPPED";
    public static final String AUTO_PREPARED = "LAB_RUN_AUTO_PREPARED";
    private static final Set<LabStatus> UP = Set.of(LabStatus.ACTIVE, LabStatus.DEGRADED);

    private final RoomRepository roomRepository;
    private final TeamRepository teamRepository;
    private final UserRepository userRepository;
    private final TeamResolver teamResolver;
    private final CurrentUser currentUser;
    private final LabEnvironmentService environments;
    private final PlayerCopyLine line;
    private final EnvironmentAvailabilityService availability;
    private final LabRunJobs jobs;
    private final CopyLaunches launches;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;
    private final int vmBatch;
    private final int containerBatch;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public LabRunService(RoomRepository roomRepository, TeamRepository teamRepository, UserRepository userRepository,
                         TeamResolver teamResolver, CurrentUser currentUser, LabEnvironmentService environments,
                         PlayerCopyLine line, EnvironmentAvailabilityService availability, LabRunJobs jobs,
                         CopyLaunches launches, AuditService auditService, ApplicationEventPublisher events,
                         @Value("${amaterasu.lab-run.vm-batch:2}") int vmBatch,
                         @Value("${amaterasu.lab-run.container-batch:6}") int containerBatch) {
        this.roomRepository = roomRepository;
        this.teamRepository = teamRepository;
        this.userRepository = userRepository;
        this.teamResolver = teamResolver;
        this.currentUser = currentUser;
        this.environments = environments;
        this.line = line;
        this.availability = availability;
        this.jobs = jobs;
        this.launches = launches;
        this.auditService = auditService;
        this.events = events;
        this.vmBatch = Math.max(1, vmBatch);
        this.containerBatch = Math.max(1, containerBatch);
    }

    /** Who acts: a staff member from a request, or the schedule. */
    public record Actor(String id, String username) {
        static final Actor SYSTEM = new Actor(AuditService.SYSTEM, AuditService.SYSTEM);
    }

    private Actor caller() {
        return new Actor(currentUser.id(), currentUser.username());
    }

    private Object lock(String roomId) {
        return locks.computeIfAbsent(roomId, id -> new Object());
    }

    private Room fresh(String roomId) {
        return roomRepository.findById(roomId).orElseThrow(() -> new IllegalArgumentException("Lab " + roomId + " not found"));
    }

    private static Room requireEnvironment(Room room) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            throw new IllegalArgumentException(room.getName() + " has no environment to run");
        }
        return room;
    }

    // --- Staff actions -----------------------------------------------------------------------------------------------

    /** Start lab (or resume a paused one); with a roster, its copies are prepared too, and saved when asked. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult start(Room room, Roster roster, boolean saveRoster) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        Actor actor = caller();
        if (roster != null && saveRoster) {
            saveRoster(room, roster);
        }
        LabActionResult result = start(room.getId(), actor, STARTED);
        if (roster != null && !roster.isEmpty()) {
            LabActionResult prepared = prepare(fresh(room.getId()), roster, actor, PREPARED);
            result.setOutput(result.getOutput() + ". " + prepared.getOutput());
        }
        return result;
    }

    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult pause(Room room) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        return pause(room.getId(), caller());
    }

    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult stop(Room room) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        return stop(room.getId(), caller(), STOPPED);
    }

    /** Prepares copies for a roster now, a few at a time; with save, it also becomes the lab's roster. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult prepare(Room room, Roster roster, boolean save) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        if (roster == null || roster.isEmpty()) {
            throw new IllegalArgumentException("Pick everyone, or the teams and players to prepare copies for");
        }
        if (save) {
            saveRoster(room, roster);
        }
        return prepare(fresh(room.getId()), roster, caller(), PREPARED);
    }

    /** Saves the roster the schedule prepares before the lab opens; an empty one clears it. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult saveRoster(Room room, Roster roster) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        Roster saved = roster == null ? new Roster(false, List.of(), List.of()) : roster;
        synchronized (lock(room.getId())) {
            Room current = fresh(room.getId());
            current.setRosterEveryone(saved.everyone() ? Boolean.TRUE : null);
            current.setRosterTeamIds(saved.teamIds().isEmpty() ? null : String.join(",", saved.teamIds()));
            current.setRosterPlayerIds(saved.playerIds().isEmpty() ? null : String.join(",", saved.playerIds()));
            current.setRosterBy(saved.isEmpty() ? null : currentUser.id());
            roomRepository.save(current);
        }
        auditService.record("LAB_ROSTER_SAVED", "ROOM", room.getId(), room.getName(), null,
                saved.isEmpty() ? "Cleared" : describe(saved));
        events.publishEvent(new RoomActivityEvent(room.getId()));
        return new LabActionResult(true, null, saved.isEmpty() ? "Roster cleared" : "Roster saved");
    }

    // --- The actions themselves --------------------------------------------------------------------------------------

    LabActionResult start(String roomId, Actor actor, String action) {
        Room room;
        LabRunState before;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            before = room.runState();
            if (before == LabRunState.RUNNING) {
                return new LabActionResult(true, null, room.getName() + " is already running");
            }
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            room.setLabState(LabRunState.RUNNING);
            room.setLabStateAt(now);
            room.setLabStateBy(actor.username());
            room.setLabStartedAt(now);
            roomRepository.save(room);
        }
        auditService.recordAs(auditId(actor), actor.username(), action, "ROOM", roomId, room.getName(), null,
                before == LabRunState.PAUSED ? "Resumed" : "Started");
        events.publishEvent(new RoomActivityEvent(roomId));
        // The line moves again
        events.publishEvent(new LabEnvironmentService.PlayerSlotFreedEvent(room.getEnvironmentId()));
        return new LabActionResult(true, null, room.getName() + (before == LabRunState.PAUSED ? " resumed" : " started"));
    }

    LabActionResult pause(String roomId, Actor actor) {
        Room room;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            if (room.runState() != LabRunState.RUNNING) {
                return new LabActionResult(false, null, room.getName() + " is not running");
            }
            room.setLabState(LabRunState.PAUSED);
            room.setLabStateAt(Instant.now());
            room.setLabStateBy(actor.username());
            roomRepository.save(room);
        }
        jobs.forget(roomId);
        List<LabTracker> up = environments.trackers(room).stream().filter(tracker -> UP.contains(tracker.getLabStatus())).toList();
        Outcomes outcomes = Outcomes.of(up, batchSize(room), tracker -> environments.pauseCopy(tracker, actorId(actor)));
        auditService.recordAs(auditId(actor), actor.username(), PAUSED, "ROOM", roomId, room.getName(), null,
                outcomes.describe("paused"));
        events.publishEvent(new RoomActivityEvent(roomId));
        return new LabActionResult(true, null, room.getName() + " paused. " + outcomes.describe("paused"));
    }

    LabActionResult stop(String roomId, Actor actor, String action) {
        Room room;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            room.setLabState(LabRunState.STOPPED);
            room.setLabStateAt(Instant.now());
            room.setLabStateBy(actor.username());
            roomRepository.save(room);
        }
        jobs.forget(roomId);
        line.clear(roomId);
        List<LabTracker> deployed = environments.trackers(room).stream()
                .filter(tracker -> LabEnvironmentService.deployedOn(tracker) != null).toList();
        Outcomes outcomes = Outcomes.of(deployed, batchSize(room), tracker -> environments.stopCopy(tracker, actorId(actor)));
        auditService.recordAs(auditId(actor), actor.username(), action, "ROOM", roomId, room.getName(), null,
                outcomes.describe("stopped"));
        events.publishEvent(new RoomActivityEvent(roomId));
        return new LabActionResult(true, null, room.getName() + " stopped. " + outcomes.describe("stopped"));
    }

    private static String actorId(Actor actor) {
        return actor.id();
    }

    private static String auditId(Actor actor) {
        return AuditService.SYSTEM.equals(actor.id()) ? null : actor.id();
    }

    /** How a lab-wide pause or stop went, copy by copy. */
    private record Outcomes(int done, List<String> failed) {
        static Outcomes of(List<LabTracker> trackers, int batch, java.util.function.Function<LabTracker, LabActionResult> act) {
            List<String> failed = java.util.Collections.synchronizedList(new ArrayList<>());
            java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
            CopyLaunches.batch(trackers, batch, tracker -> {
                LabActionResult result;
                try {
                    result = act.apply(tracker);
                } catch (RuntimeException e) {
                    result = new LabActionResult(false, tracker, e.getMessage());
                }
                if (result.isSuccessful()) {
                    done.incrementAndGet();
                } else {
                    failed.add(tracker.getId() + ": " + (result.getOutput() == null ? "no reason given" : result.getOutput().trim()));
                }
            });
            return new Outcomes(done.get(), List.copyOf(failed));
        }

        String describe(String verb) {
            String text = done + (done == 1 ? " copy " : " copies ") + verb;
            return failed.isEmpty() ? text : text + "; " + failed.size() + " did not: " + String.join("; ", failed);
        }
    }

    /** Copies started at once: fewer for VM labs, which clone and boot. */
    public int batchSize(Room room) {
        Lab environment = room.getEnvironment();
        LabType type = environment != null ? environment.getLabType() : null;
        return type == LabType.VIRTUAL_MACHINE || type == LabType.MIXED ? vmBatch : containerBatch;
    }

    // --- Prepare -----------------------------------------------------------------------------------------------------

    /**
     * Brings up the roster's copies in batches of {@link #batchSize}. Team and player copies go through the running
     * limit: past it, or with no server able to take one, they wait in line. Progress is kept for staff to see.
     */
    LabActionResult prepare(Room room, Roster roster, Actor actor, String action) {
        List<Owner> owners = owners(room, roster);
        LabRunJobs.Job job = jobs.begin(room.getId(), owners.size(), actor.username());
        if (job == null) {
            return new LabActionResult(false, null, "Copies of " + room.getName() + " are already being prepared");
        }
        auditService.recordAs(auditId(actor), actor.username(), action, "ROOM", room.getId(), room.getName(), null,
                owners.size() + (owners.size() == 1 ? " copy for " : " copies for ") + describe(roster));
        String starter = AuditService.SYSTEM.equals(actor.id()) && room.getRosterBy() != null ? room.getRosterBy() : actor.id();
        int batch = batchSize(room);
        launches.submit(() -> {
            try {
                CopyLaunches.batch(owners, batch, owner -> prepareOne(room, owner, starter, job));
            } finally {
                job.done = true;
                events.publishEvent(new RoomActivityEvent(room.getId()));
            }
        });
        return new LabActionResult(true, null, "Preparing " + owners.size() + (owners.size() == 1 ? " copy" : " copies"));
    }

    private void prepareOne(Room room, Owner owner, String starter, LabRunJobs.Job job) {
        if (job.cancelled()) {
            return;
        }
        if (!owner.isShared() && availability.placement(room.getEnvironment()).isEmpty()) {
            line.enqueue(room, owner, owner.playerId());
            job.waiting.incrementAndGet();
            events.publishEvent(new RoomActivityEvent(room.getId()));
            return;
        }
        job.starting.incrementAndGet();
        events.publishEvent(new RoomActivityEvent(room.getId()));
        try {
            LabEnvironmentService.EnsureResult result = environments.ensure(room, owner, starter);
            switch (result.outcome()) {
                case READY, STARTED, BUSY -> job.ready.incrementAndGet();
                case WAITING -> job.waiting.incrementAndGet();
                case FAILED -> {
                    // Batches start together, so the last ones can find the room taken: they wait in line instead
                    if (!owner.isShared() && availability.placement(room.getEnvironment()).isEmpty()) {
                        line.enqueue(room, owner, owner.playerId());
                        job.waiting.incrementAndGet();
                    } else {
                        job.fail(result.message());
                    }
                }
            }
        } catch (RuntimeException e) {
            job.fail(owner.target() + ": " + e.getMessage());
        } finally {
            job.starting.decrementAndGet();
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
    }

    /** Whose copies a roster names, each once: the shared copy, or teams' and team-less players' own. */
    List<Owner> owners(Room room, Roster roster) {
        if (roster == null || roster.isEmpty()) {
            return List.of();
        }
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            return List.of(Owner.shared());
        }
        Map<String, Owner> owners = new LinkedHashMap<>();
        Consumer<Owner> add = owner -> owners.putIfAbsent(owner.target(), owner);
        List<User> players = environments.players(room);
        Map<String, Team> teamsByUser = teamResolver.teamsByUser(room);
        if (roster.everyone()) {
            Set<String> used = new java.util.HashSet<>();
            players.forEach(user -> {
                Team team = teamsByUser.get(user.getId());
                if (team != null && teamResolver.playsIn(room, team)) {
                    used.add(team.getId());
                }
            });
            teamResolver.teamsIn(room).stream().filter(team -> used.contains(team.getId())).map(Owner::team).forEach(add);
            players.stream().filter(user -> teamsByUser.get(user.getId()) == null).map(user -> Owner.player(user.getId())).forEach(add);
        }
        for (String teamId : roster.teamIds()) {
            teamRepository.findById(teamId).filter(team -> teamResolver.playsIn(room, team)).map(Owner::team).ifPresent(add);
        }
        Set<String> playerIds = players.stream().map(User::getId).collect(java.util.stream.Collectors.toSet());
        for (String userId : roster.playerIds()) {
            if (!playerIds.contains(userId)) {
                continue;
            }
            userRepository.findById(userId).flatMap(user -> environments.ownerFor(room, user)).ifPresent(add);
        }
        return new ArrayList<>(owners.values());
    }

    private String describe(Roster roster) {
        List<String> parts = new ArrayList<>();
        if (roster.everyone()) {
            parts.add("everyone");
        }
        if (!roster.teamIds().isEmpty()) {
            parts.add(roster.teamIds().stream().map(id -> teamRepository.findById(id).map(Team::getName).orElse(id))
                    .collect(java.util.stream.Collectors.joining(", ", "teams ", "")));
        }
        if (!roster.playerIds().isEmpty()) {
            parts.add(roster.playerIds().stream().map(id -> userRepository.findById(id).map(User::getUsername).orElse(id))
                    .collect(java.util.stream.Collectors.joining(", ", "players ", "")));
        }
        return String.join("; ", parts);
    }

    // --- Schedule ----------------------------------------------------------------------------------------------------

    @Scheduled(cron = "${amaterasu.lab-run.cron:15 * * * * *}")
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void tick() {
        runSchedule(Instant.now());
    }

    /**
     * Acts on each lab's clock as of {@code now}: stops it from closesAt, starts it from opensAt, and prepares its
     * saved roster from prepareLeadMinutes before opensAt. Each time is stored once acted on, so calling this again,
     * or after a restart, does nothing more; a new time acts again.
     */
    public void runSchedule(Instant now) {
        for (Room listed : roomRepository.findAll()) {
            if (listed.effectiveMode() == EnvironmentMode.NONE || !listed.runsOnSchedule()) {
                continue;
            }
            try {
                schedule(listed.getId(), now);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not run the schedule of {}: {}", listed.getName(), e.getMessage());
            }
        }
    }

    private void schedule(String roomId, Instant now) {
        boolean stop = false;
        boolean start = false;
        boolean prepare = false;
        Room room;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            Instant opens = room.getOpensAt();
            Instant closes = room.getClosesAt();
            if (closes != null && !now.isBefore(closes)) {
                if (!closes.equals(room.getAutoStoppedFor())) {
                    room.setAutoStoppedFor(closes);
                    stop = room.runState() != LabRunState.STOPPED;
                    roomRepository.save(room);
                }
            } else if (opens != null) {
                boolean changed = false;
                Roster roster = LabEnvironmentService.roster(room);
                if (!roster.isEmpty() && !now.isBefore(opens.minus(room.prepareLead(), ChronoUnit.MINUTES))
                        && !opens.equals(room.getPreparedFor())) {
                    room.setPreparedFor(opens);
                    prepare = true;
                    changed = true;
                }
                if (!now.isBefore(opens) && !opens.equals(room.getAutoStartedFor())) {
                    room.setAutoStartedFor(opens);
                    start = room.runState() != LabRunState.RUNNING;
                    changed = true;
                }
                if (changed) {
                    roomRepository.save(room);
                }
            }
        }
        if (stop) {
            LOGGER.info("Stopping {} at its closing time", room.getName());
            stop(roomId, Actor.SYSTEM, AUTO_STOPPED);
        }
        if (start) {
            LOGGER.info("Starting {} at its opening time", room.getName());
            start(roomId, Actor.SYSTEM, AUTO_STARTED);
        }
        if (prepare) {
            LOGGER.info("Preparing the roster of {} before it opens", room.getName());
            prepare(fresh(roomId), LabEnvironmentService.roster(room), Actor.SYSTEM, AUTO_PREPARED);
        }
    }
}
