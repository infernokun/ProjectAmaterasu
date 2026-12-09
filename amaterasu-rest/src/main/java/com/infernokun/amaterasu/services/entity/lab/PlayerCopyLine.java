package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Slots and the waiting line of per-player labs. A slot is a player copy that is running, or one admitted to start
 * and not finished starting yet; paused copies hold none. Admission happens under one lock per environment, so two
 * starts, or two slots freeing at once, never put more copies up than the lab's limit and never make a player two
 * copies. The line is stored, first come first served, one place per player and lab.
 */
@Component
@RequiredArgsConstructor
public class PlayerCopyLine {
    private final PlayerCopyWaitRepository waits;
    private final LabTrackerService labTrackerService;
    private final LabActionGuard labActionGuard;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** Admitted copies still starting, by tracker id, with their environment's id. */
    private final Map<String, String> admitted = new ConcurrentHashMap<>();

    public enum Outcome {
        /** A slot is the caller's: start the copy, then release it. */
        ADMITTED,
        /** No slot; the player is in line at {@code position}. */
        WAITING,
        /** No slot and the caller does not queue. */
        FULL,
        /** Already starting or busy with another action. */
        BUSY,
        /** Already running, so it already holds a slot. */
        RUNNING
    }

    public record Ticket(Outcome outcome, LabTracker tracker, int position, Integer limit, int running) {
    }

    private Object lock(Lab environment) {
        return locks.computeIfAbsent(environment.getId(), id -> new Object());
    }

    /** Whether this thread is admitting for the environment now; nothing must drain inside that. */
    public boolean admitting(String environmentId) {
        Object lock = environmentId == null ? null : locks.get(environmentId);
        return lock != null && Thread.holdsLock(lock);
    }

    /**
     * Gives the player a slot for their copy, making the copy on first use. With {@code join}, a player without a
     * slot takes a place in line, or keeps theirs; players ahead in line are served first.
     */
    public Ticket admit(Room room, String userId, boolean join) {
        Lab environment = room.getEnvironment();
        Integer limit = room.playerCopyLimit();
        synchronized (lock(environment)) {
            LabTracker tracker = labTrackerService.findPlayerCopy(environment, userId).orElse(null);
            int running = running(environment);
            if (tracker != null && (admitted.containsKey(tracker.getId()) || labActionGuard.isBusy(tracker.getId()))) {
                return new Ticket(Outcome.BUSY, tracker, 0, limit, running);
            }
            if (tracker != null && EnvironmentStatuses.isUp(tracker)) {
                waits.leave(room.getId(), userId);
                return new Ticket(Outcome.RUNNING, tracker, 0, limit, running);
            }
            List<PlayerCopyWait> line = waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId());
            int ahead = indexOf(line, userId);
            if (ahead < 0) {
                ahead = line.size();
            }
            if (limit == null || limit - running > ahead) {
                tracker = take(environment, tracker, userId);
                waits.leave(room.getId(), userId);
                return new Ticket(Outcome.ADMITTED, tracker, 0, limit, running);
            }
            if (!join) {
                return new Ticket(Outcome.FULL, tracker, 0, limit, running);
            }
            if (indexOf(line, userId) < 0) {
                try {
                    waits.save(PlayerCopyWait.builder().roomId(room.getId()).userId(userId).joinedAt(Instant.now()).build());
                } catch (DataIntegrityViolationException alreadyThere) {
                    // Another instance put them in line first
                }
            }
            return new Ticket(Outcome.WAITING, tracker, ahead + 1, limit, running);
        }
    }

    /**
     * The next player in line while a slot is free, admitted; null when there is no slot or nobody waits. Players
     * {@code eligible} turns down (removed, banned, disabled) lose their place; those already running leave the line.
     */
    public Ticket admitNext(Room room, Predicate<String> eligible) {
        Lab environment = room.getEnvironment();
        Integer limit = room.playerCopyLimit();
        synchronized (lock(environment)) {
            int running = running(environment);
            if (limit != null && running >= limit) {
                return null;
            }
            for (PlayerCopyWait wait : waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())) {
                if (!eligible.test(wait.getUserId())) {
                    waits.leave(room.getId(), wait.getUserId());
                    continue;
                }
                LabTracker tracker = labTrackerService.findPlayerCopy(environment, wait.getUserId()).orElse(null);
                if (tracker != null && (admitted.containsKey(tracker.getId()) || labActionGuard.isBusy(tracker.getId()))) {
                    continue;
                }
                waits.leave(room.getId(), wait.getUserId());
                if (tracker != null && EnvironmentStatuses.isUp(tracker)) {
                    continue;
                }
                return new Ticket(Outcome.ADMITTED, take(environment, tracker, wait.getUserId()), 0, limit, running + 1);
            }
            return null;
        }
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
        }
    }

    /** Player copies of the environment holding a slot: running, or admitted and starting. */
    public int running(Lab environment) {
        Set<String> ids = new HashSet<>();
        labTrackerService.findPlayerCopies(environment).stream().filter(EnvironmentStatuses::isUp)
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

    /** The player's place in line, from 1; empty when not waiting. */
    public Optional<Integer> position(Room room, String userId) {
        int index = indexOf(line(room), userId);
        return index < 0 ? Optional.empty() : Optional.of(index + 1);
    }

    public List<PlayerCopyWait> line(Room room) {
        return waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId());
    }

    public boolean waiting(Room room) {
        return waits.existsByRoomId(room.getId());
    }

    /** Takes the player out of line; false when they were not in it. */
    public boolean leave(Room room, String userId) {
        return waits.leave(room.getId(), userId) > 0;
    }

    public void clear(String roomId) {
        waits.clear(roomId);
    }

    private LabTracker take(Lab environment, LabTracker tracker, String userId) {
        if (tracker == null) {
            tracker = labTrackerService.createLabTracker(LabTracker.builder()
                    .labStarted(environment)
                    .ownerUserId(userId)
                    .labStatus(LabStatus.NONE)
                    .build());
        }
        admitted.put(tracker.getId(), environment.getId());
        return tracker;
    }

    private static int indexOf(List<PlayerCopyWait> line, String userId) {
        for (int i = 0; i < line.size(); i++) {
            if (line.get(i).getUserId().equals(userId)) {
                return i;
            }
        }
        return -1;
    }
}
