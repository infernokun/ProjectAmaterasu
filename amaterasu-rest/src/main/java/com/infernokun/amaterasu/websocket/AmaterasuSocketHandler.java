package com.infernokun.amaterasu.websocket;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.UserRepository;
import lombok.Builder;
import lombok.Data;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Pushes changes to open browsers. The thread that published a change only builds the message: choosing who gets
 * it (which reads users) runs on one dispatch thread, and each socket is written by a small pool from its own queue,
 * in order, so a stalled browser delays nobody else and a failing socket is dropped without stopping the rest.
 */
@Slf4j
public class AmaterasuSocketHandler extends TextWebSocketHandler {
    static final String USER_ID = "amaterasu.userId";
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private static final int SEND_BUFFER_LIMIT_BYTES = 512 * 1024;
    /** Messages waiting for one socket before it counts as gone. */
    static final int MAX_QUEUED = 200;
    private static final int DISPATCH_QUEUE = 10_000;
    private static final int SENDERS = 16;

    private final List<Outbox> currentSessions = new CopyOnWriteArrayList<>();
    private final ObjectMapper objectMapper;
    private final UserRepository userRepository;
    private final LabActionGuard labActionGuard;
    /** Whether a user works in a team or solo copy; the app resolves it through each lab's teams. */
    private final BiPredicate<User, LabTracker> worksIn;
    private final Executor dispatcher;
    private final Executor senders;

    public AmaterasuSocketHandler(ObjectMapper objectMapper, UserRepository userRepository) {
        this(objectMapper, userRepository, new LabActionGuard(), AmaterasuSocketHandler::onSiteTeam);
    }

    public AmaterasuSocketHandler(ObjectMapper objectMapper, UserRepository userRepository, LabActionGuard labActionGuard,
                                  BiPredicate<User, LabTracker> worksIn) {
        this(objectMapper, userRepository, labActionGuard, worksIn,
                pool("socket-dispatch", 1, new ArrayBlockingQueue<>(DISPATCH_QUEUE)),
                pool("socket-send", SENDERS, new LinkedBlockingQueue<>()));
    }

    AmaterasuSocketHandler(ObjectMapper objectMapper, UserRepository userRepository, LabActionGuard labActionGuard,
                           BiPredicate<User, LabTracker> worksIn, Executor dispatcher, Executor senders) {
        // The app's mapper adds type info for the Redis cache; browsers need plain JSON, with lists as arrays
        this.objectMapper = objectMapper.copy().deactivateDefaultTyping();
        this.userRepository = userRepository;
        this.labActionGuard = labActionGuard;
        this.worksIn = worksIn;
        this.dispatcher = dispatcher;
        this.senders = senders;
    }

    private static Executor pool(String name, int threads, java.util.concurrent.BlockingQueue<Runnable> queue) {
        AtomicInteger count = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, queue, runnable -> {
            Thread thread = new Thread(runnable, name + "-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /** One socket's messages, written in order by one sender at a time. */
    private final class Outbox {
        final WebSocketSession session;
        final Queue<String> queue = new ConcurrentLinkedQueue<>();
        final AtomicInteger queued = new AtomicInteger();
        final AtomicBoolean draining = new AtomicBoolean();
        volatile boolean closed;

        Outbox(WebSocketSession session) {
            this.session = session;
        }

        void offer(String message) {
            if (closed) {
                return;
            }
            if (queued.incrementAndGet() > MAX_QUEUED) {
                drop(this, MAX_QUEUED + " messages waiting");
                return;
            }
            queue.add(message);
            schedule();
        }

        private void schedule() {
            if (!closed && !queue.isEmpty() && draining.compareAndSet(false, true)) {
                try {
                    senders.execute(this::drain);
                } catch (RejectedExecutionException e) {
                    draining.set(false);
                }
            }
        }

        private void drain() {
            try {
                String message;
                while (!closed && (message = queue.poll()) != null) {
                    queued.decrementAndGet();
                    write(this, message);
                }
            } finally {
                draining.set(false);
            }
            schedule();
        }
    }

    private void dispatch(Runnable delivery) {
        try {
            dispatcher.execute(() -> {
                try {
                    delivery.run();
                } catch (RuntimeException e) {
                    log.warn("WEBSOCKET Could not deliver a message: {}", e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("WEBSOCKET Dropped a message: {} are waiting", DISPATCH_QUEUE);
        }
    }

    /** A copy belongs to its owner's site team; the solo copy to everyone without one. */
    static boolean onSiteTeam(User user, LabTracker tracker) {
        Team owner = tracker.getLabOwner();
        if (tracker.isSolo()) {
            return user.getTeam() == null;
        }
        return owner != null && user.getTeam() != null && user.getTeam().getId().equals(owner.getId());
    }

    @Override
    public void afterConnectionEstablished(@NonNull WebSocketSession session) {
        if (session.getPrincipal() instanceof JwtAuthenticationToken token) {
            session.getAttributes().put(USER_ID, token.getName());
        }
        this.currentSessions.add(new Outbox(new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT_BYTES)));
        log.info("WEBSOCKET Connection Established w ID: {}", session.getId());
    }

    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session, @NonNull CloseStatus status) {
        this.currentSessions.removeIf(open -> {
            if (open.session.getId().equals(session.getId())) {
                open.closed = true;
                return true;
            }
            return false;
        });
        log.info("WEBSOCKET Connection Closed for ID: {}", session.getId());
    }

    /**
     * Sends a tracker change to admins, facilitators and members of the team that owns the lab. A
     * shared copy goes to everyone signed in, the solo copy to everyone without a team.
     */
    @TransactionalEventListener(fallbackExecution = true)
    public void onLabTrackerChanged(LabTrackerChangedEvent event) {
        sendTracker(event.labTracker(), event.removed());
    }

    /** A start or stop began or ended; sent at once, not after the action's transaction. */
    @EventListener
    public void onLabTrackerBusy(LabTrackerBusyEvent event) {
        sendTracker(event.labTracker(), false);
    }

    private void sendTracker(LabTracker labTracker, boolean removed) {
        labTracker.setPendingAction(labActionGuard.actionFor(labTracker.getId()));

        String message;
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("type", "labTracker");
            node.put("action", removed ? "removed" : "updated");
            node.set("labTracker", objectMapper.valueToTree(labTracker));
            message = objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            log.warn("WEBSOCKET Could not serialize lab tracker {}: {}", labTracker.getId(), e.getMessage());
            return;
        }

        dispatch(() -> {
            Map<String, Optional<User>> users = new HashMap<>();
            for (Outbox outbox : this.currentSessions) {
                if (outbox.session.isOpen() && (labTracker.isShared() ? signedIn(outbox.session, users)
                        : canSeeCopy(outbox.session, labTracker, users))) {
                    outbox.offer(message);
                }
            }
        });
    }

    private boolean signedIn(WebSocketSession session, Map<String, Optional<User>> users) {
        if (!(session.getAttributes().get(USER_ID) instanceof String userId)) {
            return false;
        }
        Optional<User> user = users.computeIfAbsent(userId, userRepository::findById);
        return user.isPresent() && user.get().isEnabled();
    }

    // Looked up on every change so a role, team or disabled flag change applies to open sockets too
    private boolean canSeeCopy(WebSocketSession session, LabTracker labTracker, Map<String, Optional<User>> users) {
        if (!(session.getAttributes().get(USER_ID) instanceof String userId)) {
            return false;
        }
        Optional<User> user = users.computeIfAbsent(userId, userRepository::findById);
        if (user.isEmpty() || !user.get().isEnabled()) {
            return false;
        }
        if (user.get().getRole() == Role.ADMIN || user.get().getRole() == Role.FACILITATOR) {
            return true;
        }
        return worksIn.test(user.get(), labTracker);
    }

    /**
     * Tells signed-in clients that points or attempts changed in a room, so open views can reload. An attempt that
     * changed no points goes only to staff, who count attempts, and to the player who made it.
     */
    @TransactionalEventListener(fallbackExecution = true)
    public void onRoomActivity(RoomActivityEvent event) {
        String message;
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("type", "roomActivity");
            node.put("roomId", event.roomId());
            if (event.userId() != null) {
                node.put("userId", event.userId());
            }
            message = objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return;
        }
        dispatch(() -> {
            Map<String, Optional<User>> users = new HashMap<>();
            for (Outbox outbox : this.currentSessions) {
                if (outbox.session.isOpen() && (event.everyone() || seesAttempt(outbox.session, event.userId(), users))) {
                    outbox.offer(message);
                }
            }
        });
    }

    private boolean seesAttempt(WebSocketSession session, String playerId, Map<String, Optional<User>> users) {
        if (!(session.getAttributes().get(USER_ID) instanceof String userId)) {
            return false;
        }
        if (userId.equals(playerId)) {
            return true;
        }
        return users.computeIfAbsent(userId, userRepository::findById)
                .filter(User::isEnabled)
                .map(user -> user.getRole() != null && user.getRole() != Role.MEMBER)
                .orElse(false);
    }

    /** Sends a new notification to its recipient's open sockets only. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onNotificationCreated(NotificationCreatedEvent event) {
        String recipientId = event.notification().getRecipientId();
        String message;
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("type", "notification");
            node.set("notification", objectMapper.valueToTree(event.notification()));
            message = objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            log.warn("WEBSOCKET Could not serialize notification {}: {}", event.notification().getId(), e.getMessage());
            return;
        }
        dispatch(() -> {
            for (Outbox outbox : this.currentSessions) {
                if (outbox.session.isOpen() && recipientId != null
                        && recipientId.equals(outbox.session.getAttributes().get(USER_ID))) {
                    outbox.offer(message);
                }
            }
        });
    }

    /** Sends a posted or deleted announcement to everyone who can see its lab, or everyone signed in. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onAnnouncement(AnnouncementEvent event) {
        String message;
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("type", "announcement");
            node.put("action", event.removed() ? "removed" : "posted");
            node.set("announcement", objectMapper.valueToTree(event.announcement()));
            message = objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            log.warn("WEBSOCKET Could not serialize announcement {}: {}", event.announcement().getId(), e.getMessage());
            return;
        }
        Predicate<User> audience = event.audience();
        dispatch(() -> {
            Map<String, Optional<User>> users = new HashMap<>();
            for (Outbox outbox : this.currentSessions) {
                if (!outbox.session.isOpen() || !(outbox.session.getAttributes().get(USER_ID) instanceof String userId)) {
                    continue;
                }
                Optional<User> user = users.computeIfAbsent(userId, userRepository::findById);
                if (user.isPresent() && user.get().isEnabled() && audience.test(user.get())) {
                    outbox.offer(message);
                }
            }
        });
    }

    // Any failure, a send limit included, drops that socket only; the browser reconnects
    private void write(Outbox outbox, String message) {
        try {
            outbox.session.sendMessage(new TextMessage(message));
        } catch (Exception e) {
            drop(outbox, e.getMessage());
        }
    }

    private void drop(Outbox outbox, String why) {
        outbox.closed = true;
        if (currentSessions.remove(outbox)) {
            log.warn("WEBSOCKET Dropping session {}: {}", outbox.session.getId(), why);
        }
        try {
            senders.execute(() -> {
                try {
                    outbox.session.close(CloseStatus.SESSION_NOT_RELIABLE);
                } catch (Exception e) {
                    log.debug("WEBSOCKET Could not close session {}: {}", outbox.session.getId(), e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            log.debug("WEBSOCKET Could not close session {}", outbox.session.getId());
        }
    }

    @Scheduled(fixedRateString = "${SOCKET_POLL_MS:30000}")
    public void sendHeartbeatToClients() {
        for (Outbox outbox : this.currentSessions) {
            if (!outbox.session.isOpen()) {
                continue;
            }
            try {
                outbox.offer(objectMapper.writeValueAsString(HeartbeatDTO.builder()
                        .type("heartbeat")
                        .timestamp(LocalDateTime.now())
                        .session(outbox.session.getId())
                        .build()));
            } catch (JsonProcessingException e) {
                log.warn("WEBSOCKET issue sending heartbeat: {}", outbox.session.getId(), e);
            }
        }
    }

    @Data
    @Builder
    private static class HeartbeatDTO {
        private String type;
        @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss")
        private LocalDateTime timestamp;
        private String session;
    }
}
