package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Slots and the waiting line of labs with a copy per team or player. A slot is such a copy that is running, or one
 * admitted to start and not finished starting yet; paused copies hold none, and a team's copy is one slot however many
 * members it has. Admission happens under one lock per environment, so two starts, or two slots freeing at once,
 * never put more copies up than the lab's limit and never make an owner two copies. The line is stored, first come
 * first served, one place per copy and lab. A shared copy is admitted the same way, without limit or line, so two
 * arrivals never start it twice.
 * <p>
 * A player's arrival or a place in line also needs room: memory is held on a server for the copy before it is
 * admitted, and without room the copy waits in line like one without a slot. A place in line stays stored until the
 * copy's start begins. Copies the lab paused keep a claim on their slot until a while after the lab resumes, so
 * players who were working get back in before the line takes their slots.
 */
@Component
@RequiredArgsConstructor
public class PlayerCopyLine {
    private final PlayerCopyWaitRepository waits;
    private final LabTrackerService labTrackerService;
    private final LabActionGuard labActionGuard;
    private final EnvironmentAvailabilityService availability;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** Admitted copies still starting, by tracker id, with their environment's id (or SHARED_SLOT and it). */
    private final Map<String, String> admitted = new ConcurrentHashMap<>();
    /** The copy target of each admitted tracker, whose place in line stays until its start begins. */
    private final Map<String, String> admittedTargets = new ConcurrentHashMap<>();
    /** Slots kept for copies a lab paused, by tracker id, with that lab: until it resumes (null) and a while after. */
    private final Map<String, Claim> claims = new ConcurrentHashMap<>();
    private static final String SHARED_SLOT = "shared:";

    private record Claim(String roomId, Instant until) {
        boolean holds(Instant now) {
            return until == null || until.isAfter(now);
        }
    }

    public enum Outcome {
        /** A slot is the caller's: start the copy, then release it. */
        ADMITTED,
        /** No slot; the copy is in line at {@code position}. */
        WAITING,
        /** No slot and the caller does not queue. */
        FULL,
        /** Already starting or busy with another action. */
        BUSY,
        /** Already running, so it already holds a slot. */
        RUNNING
    }

    /** Whose copy: the lab's shared one, a team's, or a player's own. */
    public record Owner(String target, Team team, String playerId) {
        public static Owner shared() {
            return new Owner(LabEnvironmentService.SHARED, null, null);
        }

        public static Owner team(Team team) {
            return new Owner(LabEnvironmentService.TEAM + team.getId(), team, null);
        }

        public static Owner player(String userId) {
            return new Owner(LabEnvironmentService.PLAYER + userId, null, userId);
        }

        public boolean isShared() {
            return team == null && playerId == null;
        }
    }

    /**
     * {@code placement}: for a copy admitted on arrival or from the line, the server and memory held for it; for one
     * waiting, why no server has room (null when it waits for a slot).
     */
    public record Ticket(Outcome outcome, LabTracker tracker, int position, Integer limit, int running, Placement placement) {
        public Ticket(Outcome outcome, LabTracker tracker, int position, Integer limit, int running) {
            this(outcome, tracker, position, limit, running, null);
        }

        /** Waiting for room on a server rather than for a slot. */
        public boolean noRoom() {
            return outcome == Outcome.WAITING && placement != null && placement.server() == null;
        }
    }

    private Object lock(Lab environment) {
        return locks.computeIfAbsent(environment.getId(), id -> new Object());
    }

    /** Whether this thread is admitting for the environment now; nothing must drain inside that. */
    public boolean admitting(String environmentId) {
        Object lock = environmentId == null ? null : locks.get(environmentId);
        return lock != null && Thread.holdsLock(lock);
    }

    /** The owner's copy, if it exists. */
    public Optional<LabTracker> find(Room room, Owner owner) {
        Lab environment = room.getEnvironment();
        if (owner.isShared()) {
            return labTrackerService.findSharedCopy(room.getId(), environment);
        }
        return owner.team() != null ? labTrackerService.findTeamCopy(environment, owner.team())
                : labTrackerService.findPlayerCopy(environment, owner.playerId());
    }

    /**
     * Gives the owner's copy a slot, making the copy on first use. With {@code join}, a copy without a slot takes a
     * place in line for {@code queuedBy}, or keeps its place; copies ahead in line are served first.
     */
    public Ticket admit(Room room, Owner owner, String queuedBy, boolean join) {
        Lab environment = room.getEnvironment();
        Integer limit = owner.isShared() ? null : room.playerCopyLimit();
        if (join) {
            // Server reads happen here, not under the lock, so a slow server never holds up the lab's other arrivals
            availability.warm(environment);
        }
        synchronized (lock(environment)) {
            LabTracker tracker = find(room, owner).orElse(null);
            int running = owner.isShared() ? 0 : running(environment);
            if (tracker != null && (admitted.containsKey(tracker.getId()) || labActionGuard.isBusy(tracker.getId()))) {
                return new Ticket(Outcome.BUSY, tracker, 0, limit, running);
            }
            if (tracker != null && EnvironmentStatuses.isUp(tracker)) {
                if (!owner.isShared()) {
                    waits.leaveTarget(room.getId(), owner.target());
                }
                return new Ticket(Outcome.RUNNING, tracker, 0, limit, running);
            }
            if (owner.isShared()) {
                return new Ticket(Outcome.ADMITTED, take(room, tracker, owner, null), 0, null, 0);
            }
            List<PlayerCopyWait> line = line(room);
            int ahead = indexOf(line, owner.target());
            if (ahead < 0) {
                ahead = line.size();
            }
            boolean claimed = tracker != null && claimed(tracker.getId());
            if (claimed || (limit == null ? ahead == 0 : limit - running > ahead)) {
                // Arrivals hold room first; staff starts are placed when they run
                Placement placement = join ? reserve(environment, tracker) : null;
                if (placement != null && placement.server() == null) {
                    if (indexOf(line, owner.target()) < 0) {
                        enqueue(room, owner, queuedBy);
                    }
                    return new Ticket(Outcome.WAITING, tracker, ahead + 1, limit, running, placement);
                }
                tracker = take(room, tracker, owner, placement);
                try {
                    waits.leaveTarget(room.getId(), owner.target());
                } catch (RuntimeException e) {
                    abandon(tracker.getId(), placement);
                    throw e;
                }
                return new Ticket(Outcome.ADMITTED, tracker, 0, limit, running, placement);
            }
            if (!join) {
                return new Ticket(Outcome.FULL, tracker, 0, limit, running);
            }
            if (indexOf(line, owner.target()) < 0) {
                enqueue(room, owner, queuedBy);
            }
            return new Ticket(Outcome.WAITING, tracker, ahead + 1, limit, running);
        }
    }

    /**
     * Holds memory for the copy: a new one wherever placement puts it, a paused or failed one on the server it is on (resuming
     * powers its VMs or containers on again). Null when nothing is to be held: a copy deployed and not paused, or one
     * on a server that is offline, which the start deals with.
     */
    private Placement reserve(Lab environment, LabTracker tracker) {
        RemoteServer on = LabEnvironmentService.deployedOn(tracker);
        if (on == null) {
            return availability.admit(environment);
        }
        if (!LabEnvironmentService.needsRoomToResume(tracker) || !EnvironmentAvailabilityService.online(on)) {
            return null;
        }
        return availability.admitOn(environment, on, tracker);
    }

    /** Puts the copy in line, behind everyone there, unless it already has a place. */
    public void enqueue(Room room, Owner owner, String queuedBy) {
        if (indexOf(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId()), owner.target()) >= 0) {
            return;
        }
        String userId = queuedBy != null ? queuedBy : owner.playerId();
        // One place per player: an older place for another copy of theirs goes
        waits.leave(room.getId(), userId);
        try {
            waits.save(PlayerCopyWait.builder().roomId(room.getId()).userId(userId).target(owner.target())
                    .joinedAt(Instant.now()).build());
        } catch (DataIntegrityViolationException alreadyThere) {
            // Another instance put it in line first
        }
    }

    /**
     * The next copy in line while a slot is free, admitted; null when there is no slot or nothing waits. Entries
     * {@code eligible} turns down (a player removed, banned, disabled or now on a team; a team with nobody left) lose
     * their place; copies already running leave the line.
     */
    public Admitted admitNext(Room room, Predicate<PlayerCopyWait> eligible, java.util.function.Function<PlayerCopyWait, Owner> owners) {
        Lab environment = room.getEnvironment();
        Integer limit = room.playerCopyLimit();
        availability.warm(environment);
        synchronized (lock(environment)) {
            int running = running(environment);
            // At the limit only a copy holding a claim may go: its own slot is counted already
            boolean atLimit = limit != null && running >= limit;
            // Where room was refused this round: "new" for new copies, else the server a paused one resumes on
            Set<String> full = new HashSet<>();
            for (PlayerCopyWait wait : waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())) {
                Owner owner = eligible.test(wait) ? owners.apply(wait) : null;
                if (owner == null) {
                    waits.delete(wait);
                    continue;
                }
                LabTracker tracker = find(room, owner).orElse(null);
                if (tracker != null && (admitted.containsKey(tracker.getId()) || labActionGuard.isBusy(tracker.getId()))) {
                    continue;
                }
                if (tracker != null && EnvironmentStatuses.isUp(tracker)) {
                    waits.delete(wait);
                    continue;
                }
                boolean claimed = tracker != null && claimed(tracker.getId());
                if (atLimit && !claimed) {
                    continue;
                }
                RemoteServer on = LabEnvironmentService.deployedOn(tracker);
                String where = on != null ? on.getId() : "new";
                if (full.contains(where)) {
                    continue;
                }
                Placement placement = reserve(environment, tracker);
                if (placement != null && placement.server() == null) {
                    full.add(where);
                    continue;
                }
                // The place in line stays until the start begins, so a restart before that keeps it
                return new Admitted(new Ticket(Outcome.ADMITTED, take(room, tracker, owner, placement), 0, limit,
                        claimed ? running : running + 1, placement), owner, wait.getUserId());
            }
            return null;
        }
    }

    /** A copy admitted from the line, with its owner and the player whose arrival queued it. */
    public record Admitted(Ticket ticket, Owner owner, String queuedBy) {
    }

    /** An admitted copy that will not start after all: its slot and any memory held for it go back. */
    public void abandon(Ticket ticket) {
        if (ticket != null && ticket.tracker() != null) {
            abandon(ticket.tracker().getId(), ticket.placement());
        }
    }

    private void abandon(String trackerId, Placement placement) {
        release(trackerId);
        availability.release(placement, false, null);
    }

    /** The admitted copy's start begins: its place in line, kept until now, goes, and its hold starts timing out. */
    public void startBegins(Room room, String target, Placement placement) {
        availability.begins(placement);
        waits.leaveTarget(room.getId(), target);
    }

    /**
     * The lab paused these copies: each keeps a claim on its slot until the lab resumes. Copies still holding a claim
     * from the lab's last pause keep theirs the same way.
     */
    public void claim(Room room, Collection<LabTracker> paused) {
        Instant now = Instant.now();
        claims.replaceAll((trackerId, claim) -> room.getId().equals(claim.roomId()) && claim.holds(now)
                ? new Claim(claim.roomId(), null) : claim);
        paused.forEach(tracker -> claims.put(tracker.getId(), new Claim(room.getId(), null)));
    }

    /** The lab resumed: copies it paused keep their claims until {@code until}, for their players to come back. */
    public void resumed(Room room, Instant until) {
        claims.replaceAll((trackerId, claim) -> room.getId().equals(claim.roomId()) && claim.until() == null
                ? new Claim(claim.roomId(), until) : claim);
    }

    /** The lab stopped: no copy it paused keeps a claim. */
    public void dropClaims(Room room) {
        claims.values().removeIf(claim -> room.getId().equals(claim.roomId()));
    }

    private boolean claimed(String trackerId) {
        Claim claim = claims.get(trackerId);
        if (claim == null) {
            return false;
        }
        if (!claim.holds(Instant.now())) {
            claims.remove(trackerId, claim);
            return false;
        }
        return true;
    }

    /** Keeps a running copy's slot while it is taken down and started again, as in a rebuild. */
    public void hold(LabTracker tracker) {
        synchronized (lock(tracker.getLabStarted())) {
            admitted.put(tracker.getId(), tracker.getLabStarted().getId());
        }
    }

    /** The start finished, or failed: the copy holds a slot only while it runs. */
    public void release(String trackerId) {
        if (trackerId != null) {
            admitted.remove(trackerId);
            admittedTargets.remove(trackerId);
        }
    }

    /**
     * Team and player copies of the environment holding a slot: running, admitted and starting, or paused by the lab
     * and still claimed.
     */
    public int running(Lab environment) {
        Set<String> ids = new HashSet<>();
        labTrackerService.findOwnedCopies(environment).stream()
                .filter(tracker -> EnvironmentStatuses.isUp(tracker)
                        || tracker.getLabStatus() == LabStatus.PAUSED && claimed(tracker.getId()))
                .forEach(tracker -> ids.add(tracker.getId()));
        admitted.forEach((trackerId, environmentId) -> {
            if (environmentId.equals(environment.getId())) {
                ids.add(trackerId);
            }
        });
        return ids.size();
    }

    public boolean starting(String trackerId) {
        return trackerId != null && admitted.containsKey(trackerId);
    }

    /** The copy's place in line, from 1; empty when not waiting. */
    public Optional<Integer> position(Room room, String target) {
        int index = indexOf(line(room), target);
        return index < 0 ? Optional.empty() : Optional.of(index + 1);
    }

    /** The line, without copies already admitted whose start has not begun. */
    public List<PlayerCopyWait> line(Room room) {
        List<PlayerCopyWait> line = waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId());
        if (admittedTargets.isEmpty()) {
            return line;
        }
        Set<String> starting = Set.copyOf(admittedTargets.values());
        return line.stream().filter(wait -> !starting.contains(targetOf(wait))).toList();
    }

    public boolean waiting(Room room) {
        return waits.existsByRoomId(room.getId());
    }

    /** Takes the copy out of line; false when it was not in it. */
    public boolean leave(Room room, String target) {
        return waits.leaveTarget(room.getId(), target) > 0;
    }

    public void clear(String roomId) {
        waits.clear(roomId);
    }

    /** Gives the copy its slot, making it first if needed; {@code placement} goes back if that fails. */
    private LabTracker take(Room room, LabTracker tracker, Owner owner, Placement placement) {
        Lab environment = room.getEnvironment();
        if (tracker == null) {
            try {
                tracker = labTrackerService.createLabTracker(LabTracker.builder()
                        .labStarted(environment)
                        .labOwner(owner.team())
                        .roomId(owner.isShared() ? room.getId() : null)
                        .ownerUserId(owner.playerId())
                        .labStatus(LabStatus.NONE)
                        .build());
            } catch (RuntimeException e) {
                availability.release(placement, false, null);
                throw e;
            }
        }
        admitted.put(tracker.getId(), owner.isShared() ? SHARED_SLOT + environment.getId() : environment.getId());
        admittedTargets.put(tracker.getId(), owner.target());
        claims.remove(tracker.getId());
        return tracker;
    }

    static int indexOf(List<PlayerCopyWait> line, String target) {
        for (int i = 0; i < line.size(); i++) {
            if (target.equals(targetOf(line.get(i)))) {
                return i;
            }
        }
        return -1;
    }

    /** Entries from before team copies queued name only their player. */
    public static String targetOf(PlayerCopyWait wait) {
        return wait.getTarget() != null ? wait.getTarget() : LabEnvironmentService.PLAYER + wait.getUserId();
    }
}
