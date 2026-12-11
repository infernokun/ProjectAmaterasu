package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.TeamPointsAward;
import com.infernokun.amaterasu.models.entities.ctf.dto.CTFEntityAnswerRequest;
import com.infernokun.amaterasu.models.entities.ctf.dto.manage.LabManage;
import com.infernokun.amaterasu.models.entities.ctf.dto.manage.LabSessionView;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.services.entity.lab.LabSessionService;
import com.infernokun.amaterasu.services.entity.lab.ResourceUsageService;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.services.entity.ctf.LabManageService;
import com.infernokun.amaterasu.services.entity.ctf.PlayerActionsService;
import com.infernokun.amaterasu.services.entity.ctf.RoomPointsService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.entities.ctf.dto.RoomRules;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static com.infernokun.amaterasu.utils.AmaterasuConstants.buildSuccessResponse;

/**
 * Managing one lab: what happened in it and the fixes staff make to its scores. Admins and the lab's
 * facilitators only; SecurityConfig keeps everyone else out and {@link CurrentUser#requireCanRun} keeps
 * facilitators to their labs. Every action is audited with who did it and why.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/room/{roomId}/manage")
public class LabManageController {
    private final RoomService roomService;
    private final LabManageService labManageService;
    private final RoomPointsService roomPointsService;
    private final PlayerActionsService playerActions;
    private final CTFAnswerRepository answerRepository;
    private final CurrentUser currentUser;
    private final AuditService auditService;
    private final LabSessionService labSessionService;
    private final ResourceUsageService resourceUsage;
    private final ApplicationEventPublisher events;

    /**
     * Credit for a question: either {@code submissionId} ("answerId:index", from the submissions list)
     * or {@code userId} and {@code questionId}. {@code points} defaults to the question's.
     */
    public record CreditRequest(String submissionId, String userId, String questionId, Integer points, String reason) {
    }

    /**
     * Accepts an answer as another flag: {@code answer}, or the answer given in {@code submissionId}.
     * With {@code creditExisting}, everyone who submitted it gets the question.
     */
    public record AcceptRequest(String questionId, String answer, String submissionId, Boolean caseSensitive,
                                Boolean creditExisting, String reason) {
    }

    /** Points for a player ({@code userId}) or a team as a whole ({@code teamId}). */
    public record AwardRequest(String userId, String teamId, Integer points, String reason) {
    }

    /** Resets one question, or the whole lab when {@code questionId} is left out. {@code confirm} must be true. */
    public record ResetRequest(String userId, String questionId, String reason, Boolean confirm) {
    }

    /** More attempts for a player on a question with an attempt limit; {@code extra} defaults to 1. */
    public record AttemptsRequest(String userId, String questionId, Integer extra, String reason) {
    }

    /** Resets the player's whole lab and, with {@code rebuildCopy}, rebuilds the copy they work in. */
    public record StartOverRequest(String userId, String reason, Boolean rebuildCopy, Boolean confirm) {
    }

    /** JOINED lets a player back in; KICKED removes them; BANNED bans them. */
    public record StatusRequest(RoomUserStatus status, String reason) {
    }

    /** What an award did: the player's new total, or the team award. */
    public record Awarded(String userId, String teamId, int points, Integer total) {
    }

    /** Resets every player's progress in the lab. {@code confirm} must be true. */
    public record ResetAllRequest(String reason, Boolean confirm) {
    }

    /** A null {@code freezeAt} unfreezes the scoreboard. */
    public record FreezeRequest(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant freezeAt) {
    }

    /**
     * The lab's live controls: its rules, and whether answers are refused now (a lab with an environment takes none
     * while stopped, nor while paused when {@code pauseStopsAnswers}). {@code labState} is null without an environment.
     */
    public record Controls(RoomRules rules, boolean answersClosed, LabRunState labState, boolean pauseStopsAnswers) {
        static Controls of(Room room) {
            return new Controls(RoomRules.of(room), room.answersClosed(),
                    room.effectiveMode() == EnvironmentMode.NONE ? null : room.runState(), room.pausesAnswers());
        }
    }

    @GetMapping("/controls")
    public ResponseEntity<ApiResponse<Controls>> controls(@PathVariable String roomId) {
        return buildSuccessResponse("Controls", Controls.of(runnable(roomId)), HttpStatus.OK);
    }

    /** Freezes the scoreboard players see at a time, or unfreezes it. */
    @PutMapping("/freeze")
    public ResponseEntity<ApiResponse<Controls>> freeze(@PathVariable String roomId, @RequestBody FreezeRequest request) {
        Room room = runnable(roomId);
        Instant freezeAt = request == null ? null : request.freezeAt();
        room.setFreezeAt(freezeAt);
        Room saved = saveControls(room, freezeAt != null ? "SCOREBOARD_FROZEN" : "SCOREBOARD_UNFROZEN",
                freezeAt != null ? "As of " + freezeAt : null);
        return buildSuccessResponse(freezeAt != null ? "Scoreboard freeze set" : "Scoreboard unfrozen", Controls.of(saved), HttpStatus.OK);
    }

    private Room saveControls(Room room, String action, String detail) {
        room.setUpdatedAt(LocalDateTime.now());
        Room saved = roomService.saveRoom(room);
        auditService.record(action, "ROOM", saved.getId(), saved.getName(), null, detail);
        events.publishEvent(new RoomActivityEvent(saved.getId()));
        return saved;
    }

    @GetMapping("/overview")
    public ResponseEntity<ApiResponse<LabManage.Overview>> overview(@PathVariable String roomId) {
        return buildSuccessResponse("Lab overview", labManageService.overview(runnable(roomId)), HttpStatus.OK);
    }

    @GetMapping("/submissions")
    public ResponseEntity<ApiResponse<LabManage.SubmissionPage>> submissions(@PathVariable String roomId,
                                                                            @RequestParam(required = false) String userId,
                                                                            @RequestParam(required = false) String teamId,
                                                                            @RequestParam(required = false) String questionId,
                                                                            @RequestParam(required = false) String result,
                                                                            @RequestParam(defaultValue = "0") int page,
                                                                            @RequestParam(defaultValue = "50") int size) {
        return buildSuccessResponse("Submissions", labManageService.submissions(runnable(roomId), userId, teamId, questionId,
                result, page, size), HttpStatus.OK);
    }

    @GetMapping("/players")
    public ResponseEntity<ApiResponse<LabManage.Players>> players(@PathVariable String roomId) {
        return buildSuccessResponse("Players", labManageService.players(runnable(roomId)), HttpStatus.OK);
    }

    @GetMapping("/players/{userId}")
    public ResponseEntity<ApiResponse<LabManage.PlayerDetail>> player(@PathVariable String roomId, @PathVariable String userId) {
        return buildSuccessResponse("Player", labManageService.player(runnable(roomId), userId), HttpStatus.OK);
    }

    @GetMapping("/questions")
    public ResponseEntity<ApiResponse<List<LabManage.QuestionStats>>> questions(@PathVariable String roomId) {
        return buildSuccessResponse("Questions", labManageService.questions(runnable(roomId)), HttpStatus.OK);
    }

    @GetMapping("/activity")
    public ResponseEntity<ApiResponse<List<LabManage.ActivityItem>>> activity(@PathVariable String roomId,
                                                                             @RequestParam(defaultValue = "200") int limit) {
        return buildSuccessResponse("Activity", labManageService.activity(runnable(roomId), limit), HttpStatus.OK);
    }

    @PostMapping("/credit")
    public ResponseEntity<ApiResponse<RoomPointsService.Credited>> credit(@PathVariable String roomId,
                                                                         @RequestBody CreditRequest request) {
        Room room = runnable(roomId);
        if (request == null) {
            throw new IllegalArgumentException("Say who to credit and for which question");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        User user;
        CTFEntity question;
        Integer attempt = null;
        if (request.submissionId() != null && !request.submissionId().isBlank()) {
            Located located = locate(room, request.submissionId());
            user = located.answer().getRoomUser().getUser();
            question = located.answer().getCtfEntity();
            attempt = located.index();
        } else {
            if (request.userId() == null || request.questionId() == null) {
                throw new IllegalArgumentException("Give a submission, or a player and a question");
            }
            user = roomPointsService.requireUser(request.userId());
            question = roomPointsService.requireQuestion(room, request.questionId());
        }
        RoomPointsService.Credited credited = roomPointsService.credit(room, user, question, request.points(), reason, attempt);
        return buildSuccessResponse(credited.username() + " gets " + credited.points() + " pts for " + question.getQuestion()
                + (credited.team() != null ? ", and it counts for " + credited.team() : ""), credited, HttpStatus.OK);
    }

    @PostMapping("/accept-answer")
    public ResponseEntity<ApiResponse<RoomPointsService.Accepted>> acceptAnswer(@PathVariable String roomId,
                                                                               @RequestBody AcceptRequest request) {
        Room room = runnable(roomId);
        if (request == null) {
            throw new IllegalArgumentException("Say which answer to accept");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        CTFEntity question;
        String answer = request.answer();
        if (request.submissionId() != null && !request.submissionId().isBlank()) {
            Located located = locate(room, request.submissionId());
            question = located.answer().getCtfEntity();
            if (answer == null || answer.isBlank()) {
                answer = located.attempt().getFlag();
            }
        } else {
            if (request.questionId() == null) {
                throw new IllegalArgumentException("Give a submission, or a question and an answer");
            }
            question = roomPointsService.requireQuestion(room, request.questionId());
        }
        RoomPointsService.Accepted accepted = roomPointsService.acceptAnswer(room, question, answer, request.caseSensitive(),
                Boolean.TRUE.equals(request.creditExisting()), reason);
        int count = accepted.credited().size();
        return buildSuccessResponse("Accepted \"" + accepted.flag() + "\""
                + (Boolean.TRUE.equals(request.creditExisting()) ? "; " + count + (count == 1 ? " player" : " players") + " credited" : ""),
                accepted, HttpStatus.OK);
    }

    @PostMapping("/award")
    public ResponseEntity<ApiResponse<Awarded>> award(@PathVariable String roomId, @RequestBody AwardRequest request) {
        Room room = runnable(roomId);
        if (request == null) {
            throw new IllegalArgumentException("Say who gets the points");
        }
        int points = RoomPointsService.requireAward(request.points());
        String reason = RoomPointsService.requireReason(request.reason());
        boolean toUser = request.userId() != null && !request.userId().isBlank();
        boolean toTeam = request.teamId() != null && !request.teamId().isBlank();
        if (toUser == toTeam) {
            throw new IllegalArgumentException("Award points to a player or to a team, not both");
        }
        if (toUser) {
            RoomUser roomUser = roomPointsService.award(room, roomPointsService.requireUser(request.userId()), points, reason);
            return buildSuccessResponse(signed(points) + " pts to " + roomUser.getUser().getUsername(),
                    new Awarded(roomUser.getUser().getId(), null, points, roomUser.getPoints()), HttpStatus.OK);
        }
        TeamPointsAward award = roomPointsService.awardTeam(room, request.teamId(), points, reason);
        return buildSuccessResponse(signed(points) + " pts to " + award.getTeamName(),
                new Awarded(null, award.getTeamId(), points, null), HttpStatus.OK);
    }

    @PostMapping("/reset")
    public ResponseEntity<ApiResponse<RoomPointsService.Reset>> reset(@PathVariable String roomId, @RequestBody ResetRequest request) {
        Room room = runnable(roomId);
        if (request == null || request.userId() == null) {
            throw new IllegalArgumentException("Say whose progress to reset");
        }
        if (!Boolean.TRUE.equals(request.confirm())) {
            throw new IllegalArgumentException("Resetting progress cannot be undone. Send confirm: true to go ahead.");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        User user = roomPointsService.requireUser(request.userId());
        CTFEntity question = request.questionId() == null || request.questionId().isBlank() ? null
                : roomPointsService.requireQuestion(room, request.questionId());
        RoomPointsService.Reset reset = roomPointsService.reset(room, user, question, reason);
        return buildSuccessResponse("Reset " + (question != null ? question.getQuestion() : "the whole lab") + " for "
                + user.getUsername(), reset, HttpStatus.OK);
    }

    /** What each copy of the lab uses now: its containers and VMs, read live from their servers. */
    @GetMapping("/resources")
    public ResponseEntity<ApiResponse<ResourceView.LabResources>> resources(@PathVariable String roomId) {
        return buildSuccessResponse("Resources", resourceUsage.forLab(runnable(roomId)), HttpStatus.OK);
    }

    /** Every session of the lab, newest first, with who joined each and how they stood when it ended. */
    @GetMapping("/sessions")
    public ResponseEntity<ApiResponse<List<LabSessionView>>> sessions(@PathVariable String roomId) {
        return buildSuccessResponse("Sessions", labSessionService.sessions(runnable(roomId)), HttpStatus.OK);
    }

    /** Clears every player's answers, points and hints and the team awards in the lab; seats and sessions stay. */
    @PostMapping("/reset-all")
    public ResponseEntity<ApiResponse<RoomPointsService.ResetAll>> resetAll(@PathVariable String roomId,
                                                                           @RequestBody ResetAllRequest request) {
        Room room = runnable(roomId);
        if (request == null || !Boolean.TRUE.equals(request.confirm())) {
            throw new IllegalArgumentException("Resetting everyone's progress cannot be undone. Send confirm: true to go ahead.");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        RoomPointsService.ResetAll reset = roomPointsService.resetAll(room, reason);
        return buildSuccessResponse("Reset progress for " + reset.players() + (reset.players() == 1 ? " player" : " players")
                + " in " + room.getName(), reset, HttpStatus.OK);
    }

    @PostMapping("/attempts")
    public ResponseEntity<ApiResponse<PlayerActionsService.AttemptsGiven>> attempts(@PathVariable String roomId,
                                                                                   @RequestBody AttemptsRequest request) {
        Room room = runnable(roomId);
        if (request == null || request.userId() == null || request.questionId() == null) {
            throw new IllegalArgumentException("Say who gets more attempts and on which question");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        User user = roomPointsService.requireUser(request.userId());
        CTFEntity question = roomPointsService.requireQuestion(room, request.questionId());
        PlayerActionsService.AttemptsGiven given = playerActions.giveAttempts(room, user, question,
                request.extra() == null ? 1 : request.extra(), reason);
        return buildSuccessResponse(user.getUsername() + " has " + (given.limit() - given.attempts()) + " more "
                + (given.limit() - given.attempts() == 1 ? "attempt" : "attempts") + " on " + question.getQuestion(), given, HttpStatus.OK);
    }

    @PostMapping("/start-over")
    public ResponseEntity<ApiResponse<PlayerActionsService.StartedOver>> startOver(@PathVariable String roomId,
                                                                                  @RequestBody StartOverRequest request) {
        Room room = runnable(roomId);
        if (request == null || request.userId() == null) {
            throw new IllegalArgumentException("Say who starts over");
        }
        if (!Boolean.TRUE.equals(request.confirm())) {
            throw new IllegalArgumentException("Starting over cannot be undone. Send confirm: true to go ahead.");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        User user = roomPointsService.requireUser(request.userId());
        PlayerActionsService.StartedOver done = playerActions.startOver(room, user, reason, Boolean.TRUE.equals(request.rebuildCopy()));
        String message = user.getUsername() + " starts over in " + room.getName();
        if (Boolean.TRUE.equals(done.rebuilt())) {
            message += "; their copy was rebuilt";
        } else if (Boolean.FALSE.equals(done.rebuilt())) {
            message += ", but their copy was not rebuilt: " + done.rebuildMessage();
        }
        if (done.login() != null) {
            message += ". Their login " + done.login() + "; a fresh one is made when they next open the lab's access";
        }
        return buildSuccessResponse(message, done, HttpStatus.OK);
    }

    @PutMapping("/players/{userId}/status")
    public ResponseEntity<ApiResponse<PlayerActionsService.StatusChanged>> status(@PathVariable String roomId,
                                                                                 @PathVariable String userId,
                                                                                 @RequestBody StatusRequest request) {
        Room room = runnable(roomId);
        if (request == null || request.status() == null) {
            throw new IllegalArgumentException("Pick JOINED, KICKED or BANNED");
        }
        String reason = RoomPointsService.requireReason(request.reason());
        User user = roomPointsService.requireUser(userId);
        PlayerActionsService.StatusChanged changed = playerActions.setStatus(room, user, request.status(), reason);
        String message = switch (changed.status()) {
            case KICKED -> user.getUsername() + " was removed from " + room.getName();
            case BANNED -> user.getUsername() + " was banned from " + room.getName();
            default -> user.getUsername() + " is back in " + room.getName();
        };
        return buildSuccessResponse(message, changed, HttpStatus.OK);
    }

    private record Located(CTFEntityAnswer answer, int index, CTFEntityAnswerRequest attempt) {
    }

    /** An attempt by its "answerId:index", which must be in this lab. */
    private Located locate(Room room, String submissionId) {
        int colon = submissionId.lastIndexOf(':');
        if (colon <= 0) {
            throw new IllegalArgumentException("A submission id looks like answerId:index");
        }
        int index;
        try {
            index = Integer.parseInt(submissionId.substring(colon + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("A submission id looks like answerId:index");
        }
        CTFEntityAnswer answer = answerRepository.findById(submissionId.substring(0, colon))
                .filter(found -> found.getRoomUser() != null && found.getRoomUser().getRoom() != null
                        && room.getId().equals(found.getRoomUser().getRoom().getId()))
                .orElseThrow(() -> new ResourceNotFoundException("No submission " + submissionId + " in " + room.getName()));
        if (index < 0 || answer.getAnswers() == null || index >= answer.getAnswers().size()) {
            throw new ResourceNotFoundException("No submission " + submissionId + " in " + room.getName());
        }
        return new Located(answer, index, answer.getAnswers().get(index));
    }

    private Room runnable(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        currentUser.requireCanRun(room);
        return room;
    }

    private static String signed(int points) {
        return points > 0 ? "+" + points : String.valueOf(points);
    }
}
