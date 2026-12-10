package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff start, pause and stop a whole lab. Start lab begins a session players join, each bringing up the copy they
 * work in; a shared copy starts with the lab. Pause lab pauses every copy (and, when the lab says so, its questions);
 * Resume lets players back in, and each copy resumes when one of its players returns. Stop lab stops every copy,
 * empties the waiting line and ends the session, so everyone joins the next one afresh. Scores are never touched.
 * With autoRun, a lab starts itself at opensAt and stops itself at closesAt; each time acts once, stored on the lab, so
 * a restart neither repeats nor misses it. Every action is audited, automatic ones as the system.
 */
@Service
public class LabRunService {
    private static final Logger LOGGER = LoggerFactory.getLogger(LabRunService.class);
    public static final String STARTED = "LAB_RUN_STARTED";
    public static final String PAUSED = "LAB_RUN_PAUSED";
    public static final String STOPPED = "LAB_RUN_STOPPED";
    public static final String AUTO_STARTED = "LAB_RUN_AUTO_STARTED";
    public static final String AUTO_STOPPED = "LAB_RUN_AUTO_STOPPED";
    private static final Set<LabStatus> UP = Set.of(LabStatus.ACTIVE, LabStatus.DEGRADED);

    private final RoomRepository roomRepository;
    private final CurrentUser currentUser;
    private final LabEnvironmentService environments;
    private final LabSessionService sessions;
    private final PlayerCopyLine line;
    private final CopyLaunches launches;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;
    private final int vmBatch;
    private final int containerBatch;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public LabRunService(RoomRepository roomRepository, CurrentUser currentUser, LabEnvironmentService environments,
                         LabSessionService sessions, PlayerCopyLine line, CopyLaunches launches, AuditService auditService,
                         ApplicationEventPublisher events,
                         @Value("${amaterasu.lab-run.vm-batch:2}") int vmBatch,
                         @Value("${amaterasu.lab-run.container-batch:6}") int containerBatch) {
        this.roomRepository = roomRepository;
        this.currentUser = currentUser;
        this.environments = environments;
        this.sessions = sessions;
        this.line = line;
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

    /** Start lab, or resume a paused one. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public LabActionResult start(Room room) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        return start(room.getId(), caller(), STARTED);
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
        return stop(room.getId(), caller(), STOPPED, LabSessionEnd.MANUAL);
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
            if (before == LabRunState.PAUSED) {
                sessions.resumed(room, now);
            } else {
                sessions.begin(room, actor.username(), now);
            }
        }
        boolean resumed = before == LabRunState.PAUSED;
        auditService.recordAs(auditId(actor), actor.username(), action, "ROOM", roomId, room.getName(), null,
                resumed ? "Resumed" : "Started");
        events.publishEvent(new RoomActivityEvent(roomId));
        // The line moves again
        events.publishEvent(new LabEnvironmentService.PlayerSlotFreedEvent(room.getEnvironmentId()));
        if (!resumed && room.effectiveMode() == EnvironmentMode.SHARED) {
            Room started = room;
            launches.submit(() -> startShared(started, actor));
        }
        return new LabActionResult(true, null, room.getName() + (resumed
                ? " resumed. Each copy resumes when one of its players comes back." : " started"));
    }

    /** The shared copy comes up with the lab, so players who join find it running. */
    private void startShared(Room room, Actor actor) {
        try {
            LabEnvironmentService.EnsureResult result = environments.ensure(room, Owner.shared(), actor.id());
            if (result.outcome() == LabEnvironmentService.Ensured.FAILED) {
                LOGGER.warn("The shared copy of {} did not start: {}", room.getName(), result.message());
            }
        } catch (RuntimeException e) {
            LOGGER.warn("The shared copy of {} did not start: {}", room.getName(), e.getMessage());
        } finally {
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
    }

    LabActionResult pause(String roomId, Actor actor) {
        Room room;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            if (room.runState() != LabRunState.RUNNING) {
                return new LabActionResult(false, null, room.getName() + " is not running");
            }
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            room.setLabState(LabRunState.PAUSED);
            room.setLabStateAt(now);
            room.setLabStateBy(actor.username());
            roomRepository.save(room);
            sessions.paused(room, now);
        }
        List<LabTracker> up = environments.trackers(room).stream().filter(tracker -> UP.contains(tracker.getLabStatus())).toList();
        Outcomes outcomes = Outcomes.of(up, batchSize(room), tracker -> environments.pauseCopy(tracker, actorId(actor)));
        auditService.recordAs(auditId(actor), actor.username(), PAUSED, "ROOM", roomId, room.getName(), null,
                outcomes.describe("paused"));
        events.publishEvent(new RoomActivityEvent(roomId));
        return new LabActionResult(true, null, room.getName() + " paused. " + outcomes.describe("paused"));
    }

    LabActionResult stop(String roomId, Actor actor, String action, LabSessionEnd reason) {
        Room room;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            room.setLabState(LabRunState.STOPPED);
            room.setLabStateAt(now);
            room.setLabStateBy(actor.username());
            roomRepository.save(room);
            sessions.end(room, actor.username(), reason, now);
        }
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

    // --- Schedule ----------------------------------------------------------------------------------------------------

    @Scheduled(cron = "${amaterasu.lab-run.cron:15 * * * * *}")
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void tick() {
        runSchedule(Instant.now());
    }

    /**
     * Acts on each lab's clock as of {@code now}: stops it from closesAt and starts it from opensAt, each ending or
     * beginning a session. Each time is stored once acted on, so calling this again, or after a restart, does nothing
     * more; a new time acts again.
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
            } else if (opens != null && !now.isBefore(opens) && !opens.equals(room.getAutoStartedFor())) {
                room.setAutoStartedFor(opens);
                start = room.runState() != LabRunState.RUNNING;
                roomRepository.save(room);
            }
        }
        if (stop) {
            LOGGER.info("Stopping {} at its closing time", room.getName());
            stop(roomId, Actor.SYSTEM, AUTO_STOPPED, LabSessionEnd.SCHEDULE);
        }
        if (start) {
            LOGGER.info("Starting {} at its opening time", room.getName());
            start(roomId, Actor.SYSTEM, AUTO_STARTED);
        }
    }
}
