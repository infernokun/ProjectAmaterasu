package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabRunJobMark;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.LabRunJobMarkRepository;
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

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Staff start, pause and stop a whole lab. Start lab begins a session players join, each bringing up the copy they
 * work in; a shared copy starts with the lab. Pause lab pauses every copy (and, when the lab says so, its questions);
 * Resume lets players back in, and each copy resumes when one of its players returns; copies the lab paused keep their
 * slots for amaterasu.lab-run.resume-grace-minutes first. Stop lab stops every copy, empties the waiting line and ends
 * the session, so everyone joins the next one afresh. Scores are never touched. Pause and Stop change the lab at once
 * and pause or stop its copies in the background ({@link LabRunJobs}); a copy busy with another action is waited for.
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
    private final LabRunJobs jobs;
    private final LabActionGuard labActionGuard;
    private final LabTrackerService labTrackerService;
    private final int vmBatch;
    private final int containerBatch;
    private final Duration resumeGrace;
    /** How long a lab-wide job waits for a copy busy with another action. */
    private final Duration busyWait;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final LabRunJobMarkRepository marks;

    public LabRunService(RoomRepository roomRepository, CurrentUser currentUser, LabEnvironmentService environments,
                         LabSessionService sessions, PlayerCopyLine line, CopyLaunches launches, AuditService auditService,
                         ApplicationEventPublisher events, LabRunJobs jobs, LabActionGuard labActionGuard,
                         LabTrackerService labTrackerService, LabRunJobMarkRepository marks,
                         @Value("${amaterasu.lab-run.vm-batch:2}") int vmBatch,
                         @Value("${amaterasu.lab-run.container-batch:6}") int containerBatch,
                         @Value("${amaterasu.lab-run.resume-grace-minutes:10}") int resumeGraceMinutes,
                         @Value("${amaterasu.lab-run.busy-wait-minutes:30}") int busyWaitMinutes) {
        this.roomRepository = roomRepository;
        this.currentUser = currentUser;
        this.environments = environments;
        this.sessions = sessions;
        this.line = line;
        this.launches = launches;
        this.auditService = auditService;
        this.events = events;
        this.jobs = jobs;
        this.labActionGuard = labActionGuard;
        this.labTrackerService = labTrackerService;
        this.marks = marks;
        this.vmBatch = Math.max(1, vmBatch);
        this.containerBatch = Math.max(1, containerBatch);
        this.resumeGrace = Duration.ofMinutes(Math.max(0, resumeGraceMinutes));
        this.busyWait = Duration.ofMinutes(Math.max(0, busyWaitMinutes));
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
        // Marked busy (STARTING or RESUMING) while the lab changes; cleared however this ends
        Object busy = null;
        try {
            synchronized (lock(roomId)) {
                room = fresh(roomId);
                before = room.runState();
                if (before == LabRunState.RUNNING) {
                    return new LabActionResult(true, null, room.getName() + " is already running");
                }
                if (jobs.current(roomId).orElse(null) == LabRunJobs.Kind.STOPPING) {
                    return new LabActionResult(false, null, room.getName() + " is still stopping its copies. Start it again once they are down.");
                }
                Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
                busy = jobs.begin(roomId, before == LabRunState.PAUSED ? LabRunJobs.Kind.RESUMING : LabRunJobs.Kind.STARTING, now);
                room.setLabState(LabRunState.RUNNING);
                room.setLabStateAt(now);
                room.setLabStateBy(actor.username());
                room.setLabStartedAt(now);
                roomRepository.save(room);
                if (before == LabRunState.PAUSED) {
                    sessions.resumed(room, now);
                    // Copies the lab paused keep their slots a while, so their players get back in before the line
                    line.resumed(room, now.plus(resumeGrace));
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
        } finally {
            jobs.end(roomId, busy);
        }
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
        Instant now;
        Object busy;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            if (room.runState() != LabRunState.RUNNING) {
                return new LabActionResult(false, null, room.getName() + " is not running");
            }
            now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            room.setLabState(LabRunState.PAUSED);
            room.setLabStateAt(now);
            room.setLabStateBy(actor.username());
            roomRepository.save(room);
            sessions.paused(room, now);
            busy = begin(room, LabRunJobs.Kind.PAUSING, now, actor);
        }
        try {
            events.publishEvent(new RoomActivityEvent(roomId));
            return pauseCopies(room, actor, now, busy, PAUSED);
        } catch (RuntimeException e) {
            jobs.end(roomId, busy);
            throw e;
        }
    }

    private LabActionResult pauseCopies(Room room, Actor actor, Instant now, Object busy, String action) {
        List<LabTracker> up = environments.trackers(room).stream().filter(tracker -> UP.contains(tracker.getLabStatus())).toList();
        line.claim(room, up);
        return everyCopy(room, actor, now, busy, LabRunJobs.Kind.PAUSING, up, tracker -> UP.contains(tracker.getLabStatus()),
                tracker -> environments.pauseCopy(tracker, actorId(actor)), action, "paused", "pause");
    }

    LabActionResult stop(String roomId, Actor actor, String action, LabSessionEnd reason) {
        Room room;
        Instant now;
        Object busy;
        synchronized (lock(roomId)) {
            room = fresh(roomId);
            if (room.runState() == LabRunState.STOPPED && jobs.current(roomId).orElse(null) == LabRunJobs.Kind.STOPPING) {
                return new LabActionResult(true, null, room.getName() + " is already stopping its copies");
            }
            now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            room.setLabState(LabRunState.STOPPED);
            room.setLabStateAt(now);
            room.setLabStateBy(actor.username());
            roomRepository.save(room);
            sessions.end(room, actor.username(), reason, now);
            // Marked before the lock is let go, so a Start cannot slip in before the copies are down
            busy = begin(room, LabRunJobs.Kind.STOPPING, now, actor);
        }
        try {
            events.publishEvent(new RoomActivityEvent(roomId));
            line.clear(roomId);
            line.dropClaims(room);
            return stopCopies(room, actor, now, busy, action);
        } catch (RuntimeException e) {
            jobs.end(roomId, busy);
            throw e;
        }
    }

    private LabActionResult stopCopies(Room room, Actor actor, Instant now, Object busy, String action) {
        List<LabTracker> deployed = environments.trackers(room).stream()
                .filter(tracker -> LabEnvironmentService.deployedOn(tracker) != null).toList();
        return everyCopy(room, actor, now, busy, LabRunJobs.Kind.STOPPING, deployed,
                tracker -> LabEnvironmentService.deployedOn(tracker) != null,
                tracker -> environments.stopCopy(tracker, actorId(actor)), action, "stopped", "stop");
    }

    /** Marks the lab busy with a lab-wide job, in memory and in the database, until the job ends. */
    private Object begin(Room room, LabRunJobs.Kind kind, Instant stateAt, Actor actor) {
        try {
            marks.save(LabRunJobMark.builder().roomId(room.getId()).kind(kind.name()).stateAt(stateAt)
                    .byUsername(actor.username()).build());
        } catch (RuntimeException e) {
            LOGGER.warn("Could not record the {} job of {}: {}", kind, room.getName(), e.getMessage());
        }
        return jobs.begin(room.getId(), kind, stateAt);
    }

    /**
     * Finishes lab-wide Pause and Stop jobs a restart cut off: the copies they had not reached yet are paused or stopped
     * now, unless the lab changed since. Run once at boot.
     */
    public int finishInterrupted() {
        int finished = 0;
        for (LabRunJobMark mark : marks.findAll()) {
            try {
                Room room = roomRepository.findById(mark.getRoomId()).orElse(null);
                boolean stopping = LabRunJobs.Kind.STOPPING.name().equals(mark.getKind());
                LabRunState wanted = stopping ? LabRunState.STOPPED : LabRunState.PAUSED;
                if (room == null || room.effectiveMode() == EnvironmentMode.NONE || room.runState() != wanted
                        || !Objects.equals(room.getLabStateAt(), mark.getStateAt())) {
                    marks.finished(mark.getRoomId(), mark.getStateAt());
                    continue;
                }
                LOGGER.info("Finishing the {} of {} that a restart cut off", stopping ? "stop" : "pause", room.getName());
                Actor actor = new Actor(AuditService.SYSTEM, mark.getByUsername() != null ? mark.getByUsername() : AuditService.SYSTEM);
                Object busy;
                synchronized (lock(room.getId())) {
                    busy = jobs.begin(room.getId(), stopping ? LabRunJobs.Kind.STOPPING : LabRunJobs.Kind.PAUSING, mark.getStateAt());
                }
                try {
                    if (stopping) {
                        stopCopies(room, actor, mark.getStateAt(), busy, STOPPED);
                    } else {
                        pauseCopies(room, actor, mark.getStateAt(), busy, PAUSED);
                    }
                } catch (RuntimeException e) {
                    jobs.end(room.getId(), busy);
                    throw e;
                }
                finished++;
            } catch (RuntimeException e) {
                LOGGER.warn("Could not finish the lab job of {}: {}", mark.getRoomId(), e.getMessage());
            }
        }
        return finished;
    }

    /**
     * Pauses or stops each copy as a job for the lab. A copy busy with another action is waited for and acted on once
     * free if it still needs it; copies still starting see the lab's state when their start ends and follow it. The job
     * stops where it is when the lab changes again. The answer says how it went when the job ran before returning.
     */
    private LabActionResult everyCopy(Room room, Actor actor, Instant stateAt, Object busy, LabRunJobs.Kind kind,
                                      List<LabTracker> copies, Predicate<LabTracker> needs,
                                      Function<LabTracker, LabActionResult> act, String action, String verb, String infinitive) {
        String roomId = room.getId();
        Outcomes[] finished = new Outcomes[1];
        jobs.run(roomId, busy, () -> {
            Outcomes outcomes = Outcomes.of(copies, batchSize(room), tracker -> {
                LabTracker current = whenFree(roomId, stateAt, tracker);
                if (current == null) {
                    return null;
                }
                return needs.test(current) ? act.apply(current) : new LabActionResult(true, current, "Nothing to " + infinitive);
            });
            finished[0] = outcomes;
            // Cut off by shutdown: the mark stays, and boot finishes the job
            if (!Thread.currentThread().isInterrupted()) {
                try {
                    marks.finished(roomId, stateAt);
                } catch (RuntimeException e) {
                    LOGGER.warn("Could not clear the job mark of {}: {}", room.getName(), e.getMessage());
                }
            }
            auditService.recordAs(auditId(actor), actor.username(), action, "ROOM", roomId, room.getName(), null,
                    outcomes.describe(verb));
            events.publishEvent(new RoomActivityEvent(roomId));
        });
        String done = room.getName() + " " + verb + ". ";
        if (finished[0] != null) {
            return new LabActionResult(true, null, done + finished[0].describe(verb));
        }
        return new LabActionResult(true, null, done + (copies.isEmpty() ? "No copy had to " + infinitive + "."
                : copies.size() + (copies.size() == 1 ? " copy is " : " copies are ") + (kind == LabRunJobs.Kind.PAUSING
                ? "pausing" : "stopping") + " in the background."));
    }

    /**
     * The copy as stored once no other action runs on it; null when the lab changed since {@code stateAt}, so the job
     * leaves it, or when it stayed busy longer than the job waits.
     */
    private LabTracker whenFree(String roomId, Instant stateAt, LabTracker tracker) {
        Instant giveUp = Instant.now().plus(busyWait);
        while (true) {
            if (!roomRepository.findById(roomId).map(room -> Objects.equals(room.getLabStateAt(), stateAt)).orElse(false)) {
                return null;
            }
            if (!labActionGuard.isBusy(tracker.getId())) {
                return labTrackerService.findLabTrackerById(tracker.getId()).orElse(null);
            }
            if (Instant.now().isAfter(giveUp)) {
                throw new IllegalStateException("Still busy with another action after " + busyWait.toMinutes() + " minutes");
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private static String actorId(Actor actor) {
        return actor.id();
    }

    private static String auditId(Actor actor) {
        return AuditService.SYSTEM.equals(actor.id()) ? null : actor.id();
    }

    /** How a lab-wide pause or stop went, copy by copy; {@code left}: copies left as they were when the lab changed. */
    private record Outcomes(int done, List<String> failed, int left) {
        /** {@code act} returns null for a copy it leaves. */
        static Outcomes of(List<LabTracker> trackers, int batch, Function<LabTracker, LabActionResult> act) {
            List<String> failed = java.util.Collections.synchronizedList(new ArrayList<>());
            java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger();
            CopyLaunches.batch(trackers, batch, tracker -> {
                LabActionResult result;
                try {
                    result = act.apply(tracker);
                } catch (RuntimeException e) {
                    result = new LabActionResult(false, tracker, e.getMessage());
                }
                if (result == null) {
                    left.incrementAndGet();
                } else if (result.isSuccessful()) {
                    done.incrementAndGet();
                } else {
                    failed.add(tracker.getId() + ": " + (result.getOutput() == null ? "no reason given" : result.getOutput().trim()));
                }
            });
            return new Outcomes(done.get(), List.copyOf(failed), left.get());
        }

        String describe(String verb) {
            String text = done + (done == 1 ? " copy " : " copies ") + verb;
            if (!failed.isEmpty()) {
                text += "; " + failed.size() + " did not: " + String.join("; ", failed);
            }
            return left == 0 ? text : text + "; " + left + (left == 1 ? " was" : " were") + " left as "
                    + (left == 1 ? "it was" : "they were") + " because the lab changed again";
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
            } else if (opens != null && !now.isBefore(opens) && !opens.equals(room.getAutoStartedFor())
                    // Copies still stopping: the next tick starts it
                    && jobs.current(roomId).orElse(null) != LabRunJobs.Kind.STOPPING) {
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
