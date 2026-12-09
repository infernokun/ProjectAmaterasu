package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomUserRepository;
import com.infernokun.amaterasu.services.accounts.PlayerAccessChangedEvent;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Keeps copies with their owners in labs with a copy per team or player. A player moved onto a team loses their own
 * copy at once (torn down) and works in the team's, which comes up if the lab is started; moved off it, they get a
 * fresh copy of their own. A team nobody uses any more loses its copy. Copies of accounts that are gone go too. Runs
 * after team moves, removals and bans, and every few minutes for anything no event reported (without starting copies).
 */
@Service
@RequiredArgsConstructor
public class CopyOwnershipService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CopyOwnershipService.class);
    public static final String COPY_RELEASED = "COPY_RELEASED";

    private final RoomRepository roomRepository;
    private final RoomUserRepository roomUserRepository;
    private final UserRepository userRepository;
    private final TeamResolver teamResolver;
    private final CurrentUser currentUser;
    private final LabTrackerService labTrackerService;
    private final LabEnvironmentService environments;
    private final PlayerCopyLine line;
    private final CopyLaunches launches;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    @TransactionalEventListener(fallbackExecution = true)
    public void onAccessChanged(PlayerAccessChangedEvent event) {
        launches.submit(() -> reconcile(event.everyone() ? null : event.userIds()));
    }

    @Scheduled(fixedDelayString = "${amaterasu.copy-owners.sweep-ms:300000}", initialDelayString = "${amaterasu.copy-owners.sweep-ms:300000}")
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void sweep() {
        reconcile(List.of());
    }

    /**
     * Releases copies nobody owns now in every lab with a copy per team or player; then brings up the copy each of
     * {@code moved} works in, where the lab is started and they joined it. Null: everyone may have moved.
     */
    public void reconcile(List<String> moved) {
        List<Room> rooms = roomRepository.findAll().stream().filter(room -> room.effectiveMode().ownsCopies()).toList();
        Map<String, List<Room>> byEnvironment = rooms.stream().collect(Collectors.groupingBy(Room::getEnvironmentId));
        byEnvironment.forEach((environmentId, using) -> {
            try {
                release(using);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not release unowned copies of {}: {}", environmentId, e.getMessage());
            }
        });
        if (moved == null || moved.isEmpty()) {
            return;
        }
        for (String userId : moved) {
            User user = userRepository.findById(userId).orElse(null);
            if (user == null || !user.isEnabled()) {
                continue;
            }
            for (Room room : rooms) {
                if (!room.isRunning() || currentUser.isOut(user, room) || !joined(user, room)) {
                    continue;
                }
                try {
                    LabActionResult result = environments.arriveAs(room, user);
                    LOGGER.info("{} moved in {}: {}", user.getUsername(), room.getName(), result.getOutput());
                } catch (RuntimeException e) {
                    LOGGER.warn("Could not bring up {}'s copy of {}: {}", user.getUsername(), room.getName(), e.getMessage());
                }
            }
        }
    }

    private boolean joined(User user, Room room) {
        return roomUserRepository.findByUserAndRoom(user, room).isPresent();
    }

    /** Player copies whose owner is gone or on a team in every lab running them; team copies nobody can use. */
    private void release(List<Room> rooms) {
        var environment = rooms.getFirst().getEnvironment();
        for (LabTracker tracker : labTrackerService.findPlayerCopies(environment)) {
            User owner = userRepository.findById(tracker.getOwnerUserId()).orElse(null);
            boolean owned = owner != null && rooms.stream().anyMatch(room -> teamResolver.teamOf(room, owner) == null);
            if (owned) {
                continue;
            }
            rooms.forEach(room -> line.leave(room, LabEnvironmentService.PLAYER + tracker.getOwnerUserId()));
            String who = owner != null ? owner.getUsername() : "a removed player";
            release(rooms, tracker, who + "'s own copy", owner == null ? "the account is gone"
                    : who + " now works in their team's copy");
        }
        for (LabTracker tracker : labTrackerService.findTeamCopies(environment)) {
            if (LabEnvironmentService.deployedOn(tracker) == null) {
                continue;
            }
            Team team = tracker.getLabOwner();
            boolean used = rooms.stream().anyMatch(room -> teamResolver.playsIn(room, team)
                    && teamResolver.members(room, team).stream().anyMatch(member -> member.isEnabled() && !currentUser.isOut(member, room)));
            if (!used) {
                release(rooms, tracker, team.getName() + "'s copy", team.getName() + " has nobody left to use it");
            }
        }
    }

    private void release(List<Room> rooms, LabTracker tracker, String label, String why) {
        if (LabEnvironmentService.deployedOn(tracker) == null) {
            return;
        }
        LabActionResult result = environments.stopCopy(tracker, AuditService.SYSTEM);
        String environment = tracker.getLabStarted() != null ? tracker.getLabStarted().getName() : tracker.getId();
        auditService.record(result.isSuccessful() ? COPY_RELEASED : "LAB_ACTION_FAILED", "LAB_TRACKER", tracker.getId(),
                environment, tracker.getLabOwner() != null ? tracker.getLabOwner().getId() : null,
                (result.isSuccessful() ? label + " was torn down: " : "Could not tear down " + label + ": ") + why
                        + (result.isSuccessful() ? "" : " (" + result.getOutput() + ")"));
        rooms.forEach(room -> events.publishEvent(new RoomActivityEvent(room.getId())));
    }
}
