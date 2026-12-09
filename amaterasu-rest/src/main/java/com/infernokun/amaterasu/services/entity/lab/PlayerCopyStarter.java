package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService.PlayerSlotFreedEvent;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Ticket;
import com.infernokun.amaterasu.services.notification.NotificationService;
import com.infernokun.amaterasu.websocket.LabTrackerChangedEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Moves per-player waiting lines. When a player copy stops holding a slot (it paused, stopped, failed, was removed,
 * or its start failed) the next players in line get the free slots and their copies start, each on its own; they are
 * notified when it is up or did not start. A minute job catches anything no event reported, such as a server that
 * can take copies again. Lines only move while the lab is live and open and a server can take the environment.
 */
@Service
public class PlayerCopyStarter {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlayerCopyStarter.class);
    public static final String COPY_READY = "COPY_READY";
    public static final String COPY_NOT_STARTED = "COPY_NOT_STARTED";

    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final CurrentUser currentUser;
    private final PlayerCopyLine line;
    private final LabEnvironmentService labEnvironmentService;
    private final EnvironmentAvailabilityService availability;
    private final NotificationService notifications;
    private final ExecutorService executor;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();

    public PlayerCopyStarter(RoomRepository roomRepository, UserRepository userRepository, CurrentUser currentUser,
                             PlayerCopyLine line, LabEnvironmentService labEnvironmentService,
                             EnvironmentAvailabilityService availability, NotificationService notifications,
                             @Value("${amaterasu.player-copies.async:true}") boolean async) {
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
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

    /** A player copy that no longer runs frees its slot. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onTrackerChanged(LabTrackerChangedEvent event) {
        LabTracker tracker = event.labTracker();
        if (tracker == null || !tracker.isPlayerCopy() || tracker.getLabStarted() == null) {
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
        if (!room.isLive() || room.phaseAt(Instant.now()) != LabPhase.OPEN || !LabService.isPublished(room.getEnvironment())) {
            return;
        }
        while (line.waiting(room)) {
            // With no server able to take a copy, starting would only fail; the line waits for the next try
            if (availability.placement(room.getEnvironment()).isEmpty()) {
                return;
            }
            Ticket ticket = line.admitNext(room, userId -> eligible(room, userId));
            if (ticket == null) {
                return;
            }
            Runnable start = () -> start(room, ticket);
            if (executor != null) {
                executor.execute(start);
            } else {
                start.run();
            }
        }
    }

    private void start(Room room, Ticket ticket) {
        String userId = ticket.tracker().getOwnerUserId();
        LabActionResult result;
        try {
            result = labEnvironmentService.startFromLine(room, ticket);
        } catch (RuntimeException e) {
            line.release(ticket.tracker().getId());
            result = new LabActionResult(false, ticket.tracker(), e.getMessage());
        }
        LOGGER.info("Started {}'s copy of {} from the line: {}", userId, room.getName(), result.isSuccessful() ? "ok" : result.getOutput());
        try {
            if (result.isSuccessful()) {
                notifications.send(List.of(userId), COPY_READY, "Your copy of " + room.getName() + " is ready",
                        "It was your turn in line. Open the lab to get in.", "/labs/" + room.getId());
            } else {
                String why = result.getOutput() == null || result.getOutput().isBlank() ? "no reason given" : result.getOutput().trim();
                notifications.send(List.of(userId), COPY_NOT_STARTED, "Your copy of " + room.getName() + " did not start",
                        "It was your turn in line, but it did not start: " + why + ". Start it again from the lab.",
                        "/labs/" + room.getId());
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Could not tell {} about their copy of {}: {}", userId, room.getName(), e.getMessage());
        }
    }

    /** Still allowed to start a copy here: the account exists, is enabled and is not removed or banned. */
    private boolean eligible(Room room, String userId) {
        User user = userRepository.findById(userId).orElse(null);
        return user != null && user.isEnabled() && !currentUser.isOut(user, room);
    }

    private List<Room> perPlayerRooms(String environmentId) {
        return roomRepository.findAll().stream()
                .filter(room -> room.effectiveMode() == EnvironmentMode.PER_PLAYER)
                .filter(room -> environmentId == null || environmentId.equals(room.getEnvironmentId()))
                .toList();
    }
}
