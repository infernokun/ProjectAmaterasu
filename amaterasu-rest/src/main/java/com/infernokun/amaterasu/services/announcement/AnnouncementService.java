package com.infernokun.amaterasu.services.announcement;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.Announcement;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.AnnouncementSeverity;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.AnnouncementRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.notification.NotificationService;
import com.infernokun.amaterasu.websocket.AnnouncementEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Announcements from staff: admins post to any lab or to everyone, a lab's facilitators to their lab.
 * Each post and delete is pushed over the socket to whoever can see the lab, and recorded in the audit log.
 * Site-wide ones also land in everyone's notifications.
 */
@Service
@RequiredArgsConstructor
public class AnnouncementService {
    public static final String NOTIFICATION_TYPE = "ANNOUNCEMENT";
    public static final int MAX_MESSAGE = 2000;
    private static final Duration LISTED = Duration.ofDays(14);
    private static final Duration KEEP = Duration.ofDays(90);
    private static final int MAX_LISTED = 50;

    private final AnnouncementRepository repository;
    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final NotificationService notifications;
    private final AuditService auditService;
    private final CurrentUser currentUser;
    private final ApplicationEventPublisher events;

    /** A lab's announcements and the site-wide ones, newest first. */
    @Transactional(readOnly = true)
    public List<Announcement> forRoom(Room room) {
        List<Announcement> list = repository.findForRoom(room.getId(), Instant.now().minus(LISTED), PageRequest.of(0, MAX_LISTED));
        list.forEach(announcement -> announcement.setRoomName(announcement.getRoomId() == null ? null : room.getName()));
        return list;
    }

    @Transactional(readOnly = true)
    public List<Announcement> siteWide() {
        return repository.findSiteWide(Instant.now().minus(LISTED), PageRequest.of(0, MAX_LISTED));
    }

    /** Posts to one lab; the caller has to run it. */
    @Transactional
    public Announcement postToRoom(Room room, String message, AnnouncementSeverity severity) {
        currentUser.requireCanRun(room);
        Announcement saved = save(room.getId(), message, severity);
        saved.setRoomName(room.getName());
        events.publishEvent(new AnnouncementEvent(saved, false, audienceOf(room)));
        auditService.record("ANNOUNCEMENT_POSTED", "ROOM", room.getId(), room.getName(), null, summary(saved));
        return saved;
    }

    /** Posts to everyone signed in. Admins only. */
    @Transactional
    public Announcement postToEveryone(String message, AnnouncementSeverity severity) {
        if (!currentUser.isAdmin()) {
            throw new AccessDeniedException("Only admins announce to everyone");
        }
        Announcement saved = save(null, message, severity);
        events.publishEvent(new AnnouncementEvent(saved, false, user -> true));
        List<String> everyone = userRepository.findAll().stream()
                .filter(User::isEnabled)
                .map(User::getId)
                .filter(id -> !id.equals(saved.getAuthorId()))
                .toList();
        notifications.send(everyone, NOTIFICATION_TYPE,
                saved.getSeverity() == AnnouncementSeverity.IMPORTANT ? "Important announcement" : "Announcement",
                plain(saved.getMessage()) + " · from " + saved.getAuthorUsername(), notificationLink(saved.getId()));
        auditService.record("ANNOUNCEMENT_POSTED", "ANNOUNCEMENT", saved.getId(), "Everyone", null, summary(saved));
        return saved;
    }

    /** Admins delete any announcement, a lab's facilitators the ones in their lab. */
    @Transactional
    public void delete(String id) {
        Announcement announcement = repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Announcement not found"));
        Optional<Room> room = Optional.ofNullable(announcement.getRoomId()).flatMap(roomRepository::findById);
        boolean allowed = currentUser.isAdmin() || room.map(currentUser::canRun).orElse(false);
        if (!allowed) {
            throw new AccessDeniedException("Access denied");
        }
        repository.delete(announcement);
        room.ifPresent(r -> announcement.setRoomName(r.getName()));
        Predicate<User> audience = room.map(AnnouncementService::audienceOf).orElse(user -> true);
        events.publishEvent(new AnnouncementEvent(announcement, true, audience));
        if (announcement.getRoomId() == null) {
            notifications.withdraw(NOTIFICATION_TYPE, notificationLink(announcement.getId()));
            auditService.record("ANNOUNCEMENT_DELETED", "ANNOUNCEMENT", announcement.getId(), "Everyone", null,
                    summary(announcement));
        } else {
            auditService.record("ANNOUNCEMENT_DELETED", "ROOM", announcement.getRoomId(),
                    room.map(Room::getName).orElse(null), null, summary(announcement));
        }
    }

    @Scheduled(cron = "${ANNOUNCEMENT_CLEANUP_CRON:0 27 3 * * *}")
    @Transactional
    public void deleteOld() {
        repository.deleteOlderThan(Instant.now().minus(KEEP));
    }

    public static String notificationLink(String announcementId) {
        return "/home?announcement=" + announcementId;
    }

    /** Who can see the lab (CurrentUser.canSee): everyone for a live lab, authors and its staff for a draft. */
    public static Predicate<User> audienceOf(Room room) {
        if (room.isLive()) {
            return user -> true;
        }
        List<String> facilitators = room.getFacilitators() == null ? List.of() : List.copyOf(room.getFacilitators());
        return user -> user.getRole() == Role.ADMIN || user.getRole() == Role.CREATOR
                || (user.getRole() == Role.FACILITATOR && facilitators.contains(user.getId()));
    }

    private Announcement save(String roomId, String message, AnnouncementSeverity severity) {
        String text = message == null ? "" : message.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Write a message first");
        }
        if (text.length() > MAX_MESSAGE) {
            throw new IllegalArgumentException("Keep announcements under " + MAX_MESSAGE + " characters");
        }
        return repository.save(Announcement.builder()
                .roomId(roomId)
                .message(text)
                .severity(severity == null ? AnnouncementSeverity.INFO : severity)
                .authorId(currentUser.id())
                .authorUsername(currentUser.username())
                .createdAt(Instant.now())
                .build());
    }

    private static String summary(Announcement announcement) {
        String text = plain(announcement.getMessage());
        String clipped = text.length() > 200 ? text.substring(0, 199) + "…" : text;
        return announcement.getSeverity() == AnnouncementSeverity.IMPORTANT ? "Important: " + clipped : clipped;
    }

    // Markdown read as text, for the bell and the audit log
    static String plain(String markdown) {
        if (markdown == null) {
            return "";
        }
        String text = markdown.replaceAll("!?\\[([^\\]]*)]\\([^)]*\\)", "$1")
                .replaceAll("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+\\.)\\s+", "")
                .replaceAll("[*`~]", "")
                .replaceAll("\\s+", " ");
        return text.strip();
    }
}
