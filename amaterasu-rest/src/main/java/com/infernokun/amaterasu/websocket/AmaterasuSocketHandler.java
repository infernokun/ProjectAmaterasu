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

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;

@Slf4j
public class AmaterasuSocketHandler extends TextWebSocketHandler {
    static final String USER_ID = "amaterasu.userId";
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private static final int SEND_BUFFER_LIMIT_BYTES = 512 * 1024;

    private final List<WebSocketSession> currentSessions = new CopyOnWriteArrayList<>();
    private final ObjectMapper objectMapper;
    private final UserRepository userRepository;
    private final LabActionGuard labActionGuard;
    /** Whether a user works in a team or solo copy; the app resolves it through each lab's teams. */
    private final BiPredicate<User, LabTracker> worksIn;

    public AmaterasuSocketHandler(ObjectMapper objectMapper, UserRepository userRepository) {
        this(objectMapper, userRepository, new LabActionGuard(), AmaterasuSocketHandler::onSiteTeam);
    }

    public AmaterasuSocketHandler(ObjectMapper objectMapper, UserRepository userRepository, LabActionGuard labActionGuard,
                                  BiPredicate<User, LabTracker> worksIn) {
        // The app's mapper adds type info for the Redis cache; browsers need plain JSON, with lists as arrays
        this.objectMapper = objectMapper.copy().deactivateDefaultTyping();
        this.userRepository = userRepository;
        this.labActionGuard = labActionGuard;
        this.worksIn = worksIn;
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
        // Heartbeats and broadcasts come from different threads; the decorator serializes sends
        this.currentSessions.add(new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT_BYTES));
        log.info("WEBSOCKET Connection Established w ID: {}", session.getId());
    }

    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session, @NonNull CloseStatus status) {
        this.currentSessions.removeIf(open -> open.getId().equals(session.getId()));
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

        Map<String, Optional<User>> users = new HashMap<>();
        for (WebSocketSession session : this.currentSessions) {
            if (session.isOpen() && (labTracker.isShared() ? signedIn(session, users)
                    : canSeeCopy(session, labTracker, users))) {
                send(session, message);
            }
        }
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

    /** Tells every signed-in client that points or attempts changed in a room, so open views can reload. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onRoomActivity(RoomActivityEvent event) {
        String message;
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("type", "roomActivity");
            node.put("roomId", event.roomId());
            message = objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return;
        }
        for (WebSocketSession session : this.currentSessions) {
            if (session.isOpen()) {
                send(session, message);
            }
        }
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
        for (WebSocketSession session : this.currentSessions) {
            if (session.isOpen() && recipientId != null && recipientId.equals(session.getAttributes().get(USER_ID))) {
                send(session, message);
            }
        }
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
        Map<String, Optional<User>> users = new HashMap<>();
        for (WebSocketSession session : this.currentSessions) {
            if (!session.isOpen() || !(session.getAttributes().get(USER_ID) instanceof String userId)) {
                continue;
            }
            Optional<User> user = users.computeIfAbsent(userId, userRepository::findById);
            if (user.isPresent() && user.get().isEnabled() && event.audience().test(user.get())) {
                send(session, message);
            }
        }
    }

    private void send(WebSocketSession session, String message) {
        try {
            session.sendMessage(new TextMessage(message));
        } catch (IOException | IllegalStateException e) {
            log.warn("WEBSOCKET Error sending message to session {}: {}", session.getId(), e.getMessage());
        }
    }

    @Scheduled(fixedRateString = "${SOCKET_POLL_MS:30000}")
    public void sendHeartbeatToClients() {
        for (WebSocketSession session : this.currentSessions) {
            if (!session.isOpen()) {
                continue;
            }
            try {
                send(session, objectMapper.writeValueAsString(HeartbeatDTO.builder()
                        .type("heartbeat")
                        .timestamp(LocalDateTime.now())
                        .session(session.getId())
                        .build()));
            } catch (JsonProcessingException e) {
                log.warn("WEBSOCKET issue sending heartbeat: {}", session.getId(), e);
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
