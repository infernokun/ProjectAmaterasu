package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService.PlayerSlotFreedEvent;
import com.infernokun.amaterasu.services.notification.NotificationService;
import com.infernokun.amaterasu.websocket.LabTrackerChangedEvent;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Moves the waiting lines of labs with a copy per team or player. When such a copy stops holding a slot (it paused,
 * stopped, failed, was removed, or its start failed) the next copies in line get the free slots and start, each on
 * its own; the player whose arrival queued one is notified when it is up or did not start. A minute job catches
 * anything no event reported, such as a server that can take copies again. Lines only move while the lab is live and
 * started and a server can take the environment.
 */
@Service
public class PlayerCopyStarter {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlayerCopyStarter.class);
    public static final String COPY_READY = "COPY_READY";
    public static final String COPY_NOT_STARTED = "COPY_NOT_STARTED";

    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final TeamRepository teamRepository;
    private final TeamResolver teamResolver;
    private final CurrentUser currentUser;
    private final PlayerCopyLine line;
    private final LabEnvironmentService labEnvironmentService;
    private final EnvironmentAvailabilityService availability;
    private final NotificationService notifications;
    private final ExecutorService executor;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final CopyLaunches launches;
    private final ApplicationEventPublisher events;

    public PlayerCopyStarter(RoomRepository roomRepository, UserRepository userRepository, TeamRepository teamRepository,
                             TeamResolver teamResolver, CurrentUser currentUser,
                             PlayerCopyLine line, LabEnvironmentService labEnvironmentService,
                             EnvironmentAvailabilityService availability, NotificationService notifications,
                             CopyLaunches launches, ApplicationEventPublisher events,
                             @Value("${amaterasu.player-copies.async:true}") boolean async) {
        this.launches = launches;
        this.events = events;
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
        this.teamRepository = teamRepository;
        this.teamResolver = teamResolver;
        this.currentUser = currentUser;
        this.line = line;
        this.labEnvironmentService = labEnvironmentService;
        this.availability = availability;
        this.notifications = notifications;
        this.executor = async ? Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "player-copies");
            thread.setDaemon(true);
            return thread;
        }) : null;
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** A team or player copy that no longer runs frees its slot. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onTrackerChanged(LabTrackerChangedEvent event) {
        LabTracker tracker = event.labTracker();
        if (tracker == null || !(tracker.isPlayerCopy() || tracker.isTeamCopy()) || tracker.getLabStarted() == null) {
            return;
        }
        if (!event.removed() && (EnvironmentStatuses.isUp(tracker) || tracker.getLabStatus() == LabStatus.NONE)) {
            return;
        }
        request(tracker.getLabStarted().getId());
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onSlotFreed(PlayerSlotFreedEvent event) {
        request(event.environmentId());
    }

    @Scheduled(fixedDelayString = "${amaterasu.player-copies.drain-ms:60000}", initialDelayString = "${amaterasu.player-copies.drain-ms:60000}")
    public void drainAll() {
        perPlayerRooms(null).stream().filter(line::waiting).map(Room::getEnvironmentId).distinct().forEach(this::request);
    }

    private void request(String environmentId) {
        // Never inside an admission on this thread: its lock is held and the count is mid-change
        if (environmentId == null || line.admitting(environmentId)) {
            return;
        }
        if (executor != null) {
            if (queued.add(environmentId)) {
                executor.execute(() -> {
                    queued.remove(environmentId);
                    drain(environmentId);
                });
            }
            return;
        }
        // Tests: waited for, but on its own thread, since listeners run inside the finished transaction
        Thread thread = new Thread(() -> drain(environmentId), "player-copies");
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Fills the environment's free slots from the lines of the per-player labs that run it. */
    public void drain(String environmentId) {
        for (Room room : perPlayerRooms(environmentId)) {
            try {
                drain(room);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not move the waiting line of {}: {}", room.getName(), e.getMessage());
            }
        }
    }

    private void drain(Room room) {
        if (!room.isLive() || !room.isRunning() || !LabService.isPublished(room.getEnvironment())) {
            return;
        }
        String sessionId = labEnvironmentService.sessionOf(room);
        while (line.waiting(room)) {
            // Each admitted copy has its slot and its memory held; with neither left the line waits for the next try
            PlayerCopyLine.Admitted admitted = line.admitNext(room, wait -> true, wait -> ownerOf(room, wait));
            if (admitted == null) {
                return;
            }
            // Everyone behind moves up now
            events.publishEvent(new RoomActivityEvent(room.getId()));
            try {
                // Takes its turn with the lab's other starts, and waits for a place on its server
                launches.run(room.getEnvironmentId(), LabEnvironmentService.serverOf(admitted.ticket()),
                        () -> start(room, admitted, sessionId));
            } catch (RuntimeException e) {
                line.abandon(admitted.ticket());
                throw e;
            }
        }
    }

    private void start(Room room, PlayerCopyLine.Admitted admitted, String sessionId) {
        LabTracker tracker = admitted.ticket().tracker();
        String userId = admitted.queuedBy();
        LabActionResult result;
        try {
            result = labEnvironmentService.startFromLine(room, admitted, sessionId);
        } catch (RuntimeException e) {
            line.release(tracker.getId());
            result = new LabActionResult(false, tracker, e.getMessage());
        }
        // A lab paused or stopped meanwhile says so itself; nobody is told their turn came
        if (userId == null || !roomRepository.findById(room.getId()).map(Room::isRunning).orElse(false)) {
            return;
        }
        LOGGER.info("Started {}'s copy of {} from the line: {}", userId, room.getName(), result.isSuccessful() ? "ok" : result.getOutput());
        try {
            if (result.isSuccessful()) {
                notifications.send(List.of(userId), COPY_READY, "Your copy of " + room.getName() + " is ready",
                        "It was your turn in line. Open the lab to get in.", "/labs/" + room.getId());
            } else {
                notifications.send(List.of(userId), COPY_NOT_STARTED, "Your copy of " + room.getName() + " did not start",
                        "It was your turn in line, but your copy couldn't start. Start it again from the lab, or ask your instructor.",
                        "/labs/" + room.getId());
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Could not tell {} about their copy of {}: {}", userId, room.getName(), e.getMessage());
        }
    }

    /**
     * Whose copy a place in line is for, while it may still start: a player who is enabled, not removed or banned and
     * still without a team; a team in the lab with someone left to use it. Null loses the place.
     */
    private Owner ownerOf(Room room, PlayerCopyWait wait) {
        String target = PlayerCopyLine.targetOf(wait);
        if (target.startsWith(LabEnvironmentService.TEAM)) {
            Team team = teamRepository.findById(target.substring(LabEnvironmentService.TEAM.length())).orElse(null);
            boolean used = team != null && teamResolver.playsIn(room, team) && teamResolver.members(room, team).stream()
                    .anyMatch(user -> user.isEnabled() && !currentUser.isOut(user, room));
            return used ? Owner.team(team) : null;
        }
        String userId = target.substring(LabEnvironmentService.PLAYER.length());
        User user = userRepository.findById(userId).orElse(null);
        boolean eligible = user != null && user.isEnabled() && !currentUser.isOut(user, room) && teamResolver.teamOf(room, user) == null;
        return eligible ? Owner.player(userId) : null;
    }

    private List<Room> perPlayerRooms(String environmentId) {
        return roomRepository.findAll().stream()
                .filter(room -> room.effectiveMode().ownsCopies())
                .filter(room -> environmentId == null || environmentId.equals(room.getEnvironmentId()))
                .toList();
    }
}
