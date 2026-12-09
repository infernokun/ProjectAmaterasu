package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.services.accounts.LabAccountService;
import com.infernokun.amaterasu.services.accounts.PlayerAccessChangedEvent;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What staff do to one player in a lab beyond their points: more attempts on a question, starting over,
 * and removing or banning them (and letting them back in). Each is audited against the player's seat in
 * the lab ("ROOM_USER"), so the lab's activity shows it.
 */
@Service
@RequiredArgsConstructor
public class PlayerActionsService {
    public static final int MAX_EXTRA_ATTEMPTS = 100;
    public static final String SEAT = "ROOM_USER";
    public static final String ATTEMPTS_GIVEN = "ATTEMPTS_GIVEN";
    public static final String PLAYER_REMOVED = "PLAYER_REMOVED";
    public static final String PLAYER_BANNED = "PLAYER_BANNED";
    public static final String PLAYER_RESTORED = "PLAYER_RESTORED";
    public static final List<String> ACTIONS = List.of(ATTEMPTS_GIVEN, PLAYER_REMOVED, PLAYER_BANNED, PLAYER_RESTORED);
    private static final Set<RoomUserStatus> SETTABLE = Set.of(RoomUserStatus.JOINED, RoomUserStatus.KICKED, RoomUserStatus.BANNED);

    private final RoomUserService roomUserService;
    private final CTFAnswerRepository answerRepository;
    private final RoomPointsService roomPointsService;
    private final LabEnvironmentService labEnvironmentService;
    private final TeamResolver teamResolver;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;
    private final LabAccountService labAccountService;

    /** What giving attempts did. {@code limit} is the player's limit on the question now. */
    public record AttemptsGiven(String userId, String username, String questionId, int extra, int attempts, int limit,
                                boolean wasLockedOut) {
    }

    /**
     * Gives a player more attempts on a question with an attempt limit. Their answers, hints and score stay;
     * a player who was out of attempts can answer again.
     */
    @Transactional
    public AttemptsGiven giveAttempts(Room room, User user, CTFEntity question, int extra, String reason) {
        if (extra < 1 || extra > MAX_EXTRA_ATTEMPTS) {
            throw new IllegalArgumentException("Give from 1 to " + MAX_EXTRA_ATTEMPTS + " more attempts");
        }
        if (question.getMaxAttempts() == null) {
            throw new IllegalArgumentException(question.getQuestion() + " has no attempt limit");
        }
        RoomUser seat = requireSeat(room, user);
        CTFEntityAnswer answer = answerRepository.findByRoomUserIdAndCtfEntityId(seat.getId(), question.getId())
                .orElseGet(() -> CTFEntityAnswer.builder().roomUser(seat).ctfEntity(question).correct(false)
                        .answers(new ArrayList<>()).attemptTimes(new ArrayList<>()).attempts(0).build());
        if (Boolean.TRUE.equals(answer.getCorrect())) {
            throw new IllegalStateException(user.getUsername() + " already solved " + question.getQuestion());
        }
        boolean locked = answer.isMaxAttemptsReached();
        answer.setExtraAttempts((answer.getExtraAttempts() == null ? 0 : answer.getExtraAttempts()) + extra);
        answer = answerRepository.save(answer);
        int limit = answer.attemptLimit();
        int attempts = answer.getAttempts() == null ? 0 : answer.getAttempts();
        audit(ATTEMPTS_GIVEN, room, seat, "+" + extra + (extra == 1 ? " attempt" : " attempts") + " on " + question.getQuestion()
                + " (" + attempts + " of " + limit + " used) in " + room.getName() + ": " + reason);
        events.publishEvent(new RoomActivityEvent(room.getId()));
        return new AttemptsGiven(user.getId(), user.getUsername(), question.getId(), extra, attempts, limit, locked);
    }

    /**
     * What starting over did: the reset, the rebuild when one was asked for, and what happened to the player's own
     * login on their copy (null when they had none).
     */
    public record StartedOver(RoomPointsService.Reset reset, String copy, Boolean rebuilt, String rebuildMessage,
                              String login) {
    }

    /**
     * Wipes the player's progress in the whole lab and removes their own login on the copy they work in (a fresh
     * one, with an empty home, is made on their next access), then, when asked, rebuilds that copy. A rebuild that
     * fails leaves the reset done and says why.
     */
    public StartedOver startOver(Room room, User user, String reason, boolean rebuildCopy) {
        RoomPointsService.Reset reset = roomPointsService.reset(room, user, null, reason);
        String login = labEnvironmentService.copyFor(room, user)
                .flatMap(tracker -> labAccountService.remove(tracker, user))
                .map(removed -> removed.username() + ": " + removed.outcome()).orElse(null);
        if (!rebuildCopy) {
            return new StartedOver(reset, null, null, null, login);
        }
        String target = labEnvironmentService.copyTargetFor(room, user)
                .orElseThrow(() -> new IllegalArgumentException(room.getName() + " has no environment to rebuild"));
        LabActionResult result = labEnvironmentService.rebuild(room, target);
        return new StartedOver(reset, target, result.isSuccessful(), result.isSuccessful() ? null : result.getOutput(), login);
    }

    public record StatusChanged(String userId, String username, RoomUserStatus status, RoomUserStatus before) {
    }

    /**
     * Removes (KICKED) or bans (BANNED) a player, or lets them back in (JOINED). Either way out, they cannot answer,
     * unlock hints, run checks or reach the lab's copies; banned players also leave the public boards and cannot be
     * put on one of the lab's teams.
     */
    @Transactional
    public StatusChanged setStatus(Room room, User user, RoomUserStatus status, String reason) {
        if (status == null || !SETTABLE.contains(status)) {
            throw new IllegalArgumentException("Status is JOINED, KICKED or BANNED");
        }
        RoomUser seat = requireSeat(room, user);
        RoomUserStatus before = seat.getRoomUserStatus() == null ? RoomUserStatus.NONE : seat.getRoomUserStatus();
        boolean wasOut = before.isOut();
        if (before == status || (status == RoomUserStatus.JOINED && !wasOut)) {
            throw new IllegalStateException(user.getUsername() + " is already " + describe(status) + " in " + room.getName());
        }
        seat.setRoomUserStatus(status);
        seat.setUpdatedAt(LocalDateTime.now());
        roomUserService.save(seat);
        String action = switch (status) {
            case KICKED -> PLAYER_REMOVED;
            case BANNED -> PLAYER_BANNED;
            default -> PLAYER_RESTORED;
        };
        audit(action, room, seat, (status == RoomUserStatus.JOINED ? "Let back in after being " + describe(before)
                : describe(status).substring(0, 1).toUpperCase() + describe(status).substring(1)
                + (wasOut ? " (was " + describe(before) + ")" : "")) + " in " + room.getName() + ": " + reason);
        events.publishEvent(new RoomActivityEvent(room.getId()));
        // Their own logins on the lab's copies lock or unlock to match
        events.publishEvent(PlayerAccessChangedEvent.of(user.getId()));
        return new StatusChanged(user.getId(), user.getUsername(), status, before);
    }

    static String describe(RoomUserStatus status) {
        return switch (status) {
            case KICKED -> "removed";
            case BANNED -> "banned";
            default -> "in the lab";
        };
    }

    private RoomUser requireSeat(Room room, User user) {
        return roomUserService.findByUserAndRoom(user, room)
                .orElseThrow(() -> new ResourceNotFoundException(user.getUsername() + " has not played " + room.getName()));
    }

    private void audit(String action, Room room, RoomUser seat, String detail) {
        User user = seat.getUser();
        Team team = teamResolver.teamOf(room, user);
        auditService.record(action, SEAT, seat.getId(), user.getUsername(), team != null ? team.getId() : null, detail);
    }
}
