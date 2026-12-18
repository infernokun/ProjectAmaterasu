package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.TeamStamp;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.ctf.dto.*;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview.ChallengeState;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.models.enums.TeamCredit;
import com.infernokun.amaterasu.websocket.AnswerSubmittedEvent;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.infernokun.amaterasu.models.entities.ctf.*;
import com.infernokun.amaterasu.repositories.ctf.FlagRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.UserService;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.modelmapper.ModelMapper;
import org.springframework.stereotype.Service;

import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.services.alt.AnswerThrottle;
import com.infernokun.amaterasu.services.metrics.AmaterasuMetrics;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class FlagService {
    private final CTFEntityService ctfEntityService;
    private final UserService userService;
    private final CTFAnswerService ctfAnswerService;
    private final FlagRepository flagRepository;
    private final ModelMapper modelMapper;
    private final RoomUserService roomUserService;
    private final RoomService roomService;
    private final ApplicationEventPublisher events;
    private final AuditService auditService;
    private final CurrentUser currentUser;
    private final TeamResolver teamResolver;
    private final AnswerThrottle answerThrottle;
    private final EntityManager entityManager;
    private AmaterasuMetrics metrics = AmaterasuMetrics.detached();

    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(AmaterasuMetrics metrics) {
        this.metrics = metrics;
    }

    public Flag saveFlag(Flag flag) {
        return this.flagRepository.save(flag);
    }

    /** Whether the answer matches one of the question's flags; see {@link FlagMatcher}. */
    public boolean validateFlag(CTFEntityAnswerRequest ctfEntityAnswerRequest) {
        List<Flag> challengeFlags = getFlagsByCtfEntityId(ctfEntityAnswerRequest.getQuestionId());
        String surroundTag = challengeFlags.stream().anyMatch(flag -> Boolean.TRUE.equals(flag.getSurroundWithTag()))
                ? surroundTagOf(ctfEntityAnswerRequest.getQuestionId()) : null;
        return challengeFlags.stream().anyMatch(flag -> FlagMatcher.accepts(flag, ctfEntityAnswerRequest.getFlag(), surroundTag));
    }

    private String surroundTagOf(String questionId) {
        CTFEntity challenge = ctfEntityService.findCTFEntityByIdWithFlags(questionId);
        return challenge != null && challenge.getRoom() != null ? challenge.getRoom().getSurroundTag() : null;
    }

    /** A lab's flag format split around the answer: "CTF{x}" gives "CTF{" and "}"; null when it has none. */
    public static String[] wrapperParts(String tag) {
        if (tag == null || tag.isBlank()) {
            return null;
        }
        java.util.regex.Matcher parts = java.util.regex.Pattern.compile("^(.*?)(?:x|\\?)(\\W*)$").matcher(tag.trim());
        return parts.matches() ? new String[]{parts.group(1), parts.group(2)} : new String[]{tag.trim() + "{", "}"};
    }

    /** Whether a submitted answer matches one flag, as answering checks it. */
    public static boolean accepts(Flag flag, String submitted, String surroundTag) {
        return FlagMatcher.accepts(flag, submitted, surroundTag);
    }

    /** Longest answer kept; longer ones are refused. */
    static final int MAX_FLAG = 1000;
    /** Runs that keep their code and output; older ones keep only their verdict and a short message. */
    static final int KEEP_RUN_OUTPUT = 5;
    static final int OLD_RUN_MESSAGE = 200;

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'", Locale.ENGLISH)
            .withZone(ZoneOffset.UTC);

    public record Answering(User user, Room room, CTFEntity ctfEntity, RoomUser roomUser) {
    }

    /** What one run of a lab's checker gave, kept on the attempt for staff. */
    public record Run(String code, String message, String output) {
    }

    /**
     * Answers a question: every check, then the lab's rate limit, then the flags. An answer refused by a
     * check or the rate limit is not an attempt.
     */
    @Transactional
    public CTFEntityAnswerResponse submit(String userId, CTFEntityAnswerRequest request) {
        if (request.getFlag() != null && request.getFlag().length() > MAX_FLAG) {
            throw new IllegalArgumentException("Answers can be up to " + MAX_FLAG + " characters");
        }
        Answering answering = prepare(userId, request);
        if (answering.ctfEntity().runsInLab()) {
            throw new IllegalArgumentException("This question is answered by running it in your environment, not with a flag");
        }
        answerThrottle.check(answering.room(), answering.user().getId());
        return record(answering, request, validateFlag(request), null);
    }

    /**
     * The checks answering makes, for a question the lab's runner judges, before the runner is called: also
     * refused once solved or out of attempts, so no run is wasted.
     */
    @Transactional
    public Answering prepareRun(String userId, CTFEntityAnswerRequest request) {
        Answering answering = prepare(userId, request);
        if (!answering.ctfEntity().runsInLab()) {
            throw new IllegalArgumentException("This question is answered with a flag");
        }
        ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional(answering.roomUser().getId(), answering.ctfEntity().getId())
                .ifPresent(answer -> {
                    if (Boolean.TRUE.equals(answer.getCorrect())) {
                        throw new IllegalStateException("You already solved this");
                    }
                    if (answer.isMaxAttemptsReached()) {
                        throw new IllegalStateException("Maximum attempts reached");
                    }
                });
        return answering;
    }

    /** Records a run the checker judged, as an attempt like a flag answer; the lab's rules are checked again. */
    @Transactional
    public CTFEntityAnswerResponse recordRun(String userId, CTFEntityAnswerRequest request, boolean passed, Run run) {
        return record(prepare(userId, request), request, passed, run);
    }

    @Transactional
    public CTFEntityAnswerResponse addAnsweredCTFEntity(String userId, CTFEntityAnswerRequest ctfEntityAnswerRequest,
                                                        boolean correct) {
        return record(prepare(userId, ctfEntityAnswerRequest), ctfEntityAnswerRequest, correct, null);
    }

    private Answering prepare(String userId, CTFEntityAnswerRequest ctfEntityAnswerRequest) {
        User user = userService.findUserById(userId);
        Room room = roomService.findByRoomId(ctfEntityAnswerRequest.getRoomId());
        CTFEntity ctfEntity = ctfEntityService.findCTFEntityByIdWithFlags(ctfEntityAnswerRequest.getQuestionId());

        currentUser.requireCanSee(room);
        if (ctfEntity.getRoom() == null || !room.getId().equals(ctfEntity.getRoom().getId())) {
            throw new IllegalArgumentException("That question is not in this lab");
        }
        if (roomUserService.findByUserAndRoom(user, room).map(seat -> seat.getRoomUserStatus() == RoomUserStatus.KICKED
                || seat.getRoomUserStatus() == RoomUserStatus.BANNED).orElse(false)) {
            throw new IllegalStateException("You can no longer answer in this lab");
        }
        requireOpen(room, Instant.now());
        RoomUser roomUser = roomUserService.seatFor(user, room);
        ChallengeState state = RoomPlayService.stateOf(ctfEntity, LocalDateTime.now());
        if (state == ChallengeState.LOCKED) {
            throw new IllegalStateException("This challenge is not open yet");
        }
        if (state == ChallengeState.EXPIRED) {
            throw new IllegalStateException("This challenge has closed");
        }
        requirePrerequisites(room, ctfEntity, roomUser);
        if (room.effectiveTeamCredit() == TeamCredit.SHARED_SOLVES) {
            ctfAnswerService.solvedByTeammate(roomUser, ctfEntity).ifPresent(answer -> {
                throw new IllegalStateException(answer.username() + " already solved this for your team");
            });
        }
        return new Answering(user, room, ctfEntity, roomUser);
    }

    /** Refuses answers outside the lab's clock, and in a lab with an environment while it is stopped or paused. */
    public static void requireOpen(Room room, Instant now) {
        LabPhase phase = room.phaseAt(now);
        if (phase == LabPhase.UPCOMING) {
            throw new IllegalStateException("This lab opens at " + WHEN.format(room.getOpensAt()));
        }
        if (phase == LabPhase.CLOSED) {
            throw new IllegalStateException("This lab closed at " + WHEN.format(room.getClosesAt()));
        }
        if (room.answersClosed()) {
            throw new IllegalStateException(answersClosedMessage(room));
        }
    }

    /** Why a stopped or paused lab takes no answers. */
    public static String answersClosedMessage(Room room) {
        return room.runState() == LabRunState.PAUSED
                ? "This lab is paused. Answers open again when your instructor resumes it."
                : "This lab has not started. Answers open once your instructor starts it.";
    }

    /** Refuses a question whose prerequisites the player (or, with shared solves, their team) has not solved. */
    public void requirePrerequisites(Room room, CTFEntity ctfEntity, RoomUser roomUser) {
        if (ctfEntity.getRelatedChallengeIds() == null || ctfEntity.getRelatedChallengeIds().isEmpty()) {
            return;
        }
        Map<String, CTFEntity> playable = RoomPlayService.playable(ctfEntityService.findCTFEntitiesByRoomId(room.getId())).stream()
                .collect(Collectors.toMap(CTFEntity::getId, question -> question, (a, b) -> a));
        List<String> unmet = Prerequisites.unmet(ctfEntity, ctfAnswerService.solvedIds(roomUser, room), playable.keySet());
        if (!unmet.isEmpty()) {
            throw new IllegalStateException("Solve " + unmet.stream().map(id -> playable.get(id).getQuestion())
                    .collect(Collectors.joining(" and ")) + " first");
        }
    }

    private CTFEntityAnswerResponse record(Answering answering, CTFEntityAnswerRequest ctfEntityAnswerRequest, boolean correct,
                                           Run run) {
        User user = answering.user();
        Room room = answering.room();
        CTFEntity ctfEntity = answering.ctfEntity();
        RoomUser roomUser = answering.roomUser();

        // Get or create answer record
        RoomUser finalRoomUser = roomUser;
        CTFEntityAnswer ctfEntityAnswer = ctfAnswerService
                .findByRoomUserIdAndCtfEntityIdOptional(roomUser.getId(), ctfEntity.getId())
                .orElseGet(() -> CTFEntityAnswer
                        .builder()
                        .roomUser(finalRoomUser)
                        .ctfEntity(ctfEntity)
                        .correct(false)
                        .answers(new ArrayList<>())
                        .attemptTimes(new ArrayList<>())
                        .attempts(0)
                        .build());

        if (!ctfEntityAnswer.getCorrect() && ctfEntityAnswer.isMaxAttemptsReached()) {
            throw new IllegalStateException("Maximum attempts reached");
        }

        // Update answer record; who and when come from the server, as does whether it was right
        ctfEntityAnswerRequest.setUserId(user.getId());
        ctfEntityAnswerRequest.setSubmissionTime(LocalDateTime.now());
        ctfEntityAnswerRequest.setCorrect(correct);
        ctfEntityAnswerRequest.setCreditedBy(null);
        ctfEntityAnswerRequest.setCode(run != null ? run.code() : null);
        ctfEntityAnswerRequest.setMessage(run != null ? run.message() : null);
        ctfEntityAnswerRequest.setOutput(run != null ? run.output() : null);
        ctfEntityAnswer.getAnswers().add(ctfEntityAnswerRequest);
        forgetOldRunOutput(ctfEntityAnswer.getAnswers());
        ctfEntityAnswer.getAttemptTimes().add(LocalDateTime.now());
        ctfEntityAnswer.setAttempts(ctfEntityAnswer.getAttempts() + 1);

        // Set solved timestamp if correct and not already solved
        if (correct && ctfEntityAnswer.getSolvedAt() == null) {
            ctfEntityAnswer.setSolvedAt(LocalDateTime.now());
        }

        // Update points only if answer is correct and not already solved
        boolean scored = correct && !ctfEntityAnswer.getCorrect();
        if (scored) { // First correct attempt
            requireNoTeammateSolve(room, ctfEntity, roomUser, user);
            // The solve stays with the team the player is on now, even if they move later
            TeamStamp stamp = teamResolver.stamp(room, user);
            Integer newPoints = roomUser.getPoints() + ctfEntity.getPoints();
            roomUser.updatePoints(newPoints, "answered correctly", stamp);
            ctfEntityAnswer.setScore(ctfEntity.getPoints());
            ctfEntityAnswer.stamp(stamp);
            roomUser = roomUserService.save(roomUser);
            Team team = teamResolver.teamOf(room, user);
            auditService.record("FLAG_SOLVED", "CHALLENGE", ctfEntity.getId(), ctfEntity.getQuestion(), team != null ? team.getId() : null, ctfEntity.getPoints() + " pts in " + room.getName());
        }

        // Never downgrade a solved challenge
        if (correct) {
            ctfEntityAnswer.setCorrect(true);
        }
        ctfEntityAnswer = ctfAnswerService.saveAnsweredCTFEntity(ctfEntityAnswer);
        metrics.answer(room, correct);
        // A wrong or repeated answer changes no one's points: only staff views and the player's own reload
        events.publishEvent(scored ? RoomActivityEvent.scored(room.getId(), user.getId())
                : RoomActivityEvent.attempt(room.getId(), user.getId()));
        events.publishEvent(new AnswerSubmittedEvent(room.getId(), user.getId()));

        // Build response
        CTFEntityAnswerResponse response = modelMapper.map(ctfEntityAnswer, CTFEntityAnswerResponse.class);
        List<CTFEntityHintUsageResponse> hintUsageResponseList = ctfEntityAnswer.getHintUsages()
                .stream()
                .map(hintUsage -> modelMapper.map(hintUsage, CTFEntityHintUsageResponse.class))
                .collect(Collectors.toList());

        response.setHintUsages(hintUsageResponseList);

        response.setJoinRoomResponse(JoinRoomResponse.builder()
                .roomId(ctfEntityAnswerRequest.getRoomId())
                .points(roomUser.getPoints())
                .userId(roomUser.getUser().getId())
                .roomUserStatus(roomUser.getRoomUserStatus())
                .build());

        return response;
    }

    /**
     * With shared solves, teammates answering the same question at once must not both score: the team's row is
     * locked and the check made again, so the later one waits and then sees the earlier one's solve.
     */
    private void requireNoTeammateSolve(Room room, CTFEntity ctfEntity, RoomUser roomUser, User user) {
        if (room.effectiveTeamCredit() != TeamCredit.SHARED_SOLVES) {
            return;
        }
        Team team = teamResolver.teamOf(room, user);
        if (team == null || team.getId() == null) {
            return;
        }
        entityManager.find(Team.class, team.getId(), LockModeType.PESSIMISTIC_WRITE);
        ctfAnswerService.solvedByTeammate(roomUser, ctfEntity).ifPresent(answer -> {
            throw new IllegalStateException(answer.username() + " already solved this for your team");
        });
    }

    /**
     * Keeps code and output on the latest {@link #KEEP_RUN_OUTPUT} runs only, so a player who runs a question many
     * times does not grow its record without end. The player's last code is kept apart, as their draft.
     */
    static void forgetOldRunOutput(List<CTFEntityAnswerRequest> attempts) {
        int kept = 0;
        for (int i = attempts.size() - 1; i >= 0; i--) {
            CTFEntityAnswerRequest attempt = attempts.get(i);
            if (attempt == null || (attempt.getCode() == null && attempt.getOutput() == null)) {
                continue;
            }
            if (++kept > KEEP_RUN_OUTPUT) {
                attempt.setCode(null);
                attempt.setOutput(null);
                if (attempt.getMessage() != null && attempt.getMessage().length() > OLD_RUN_MESSAGE) {
                    attempt.setMessage(attempt.getMessage().substring(0, OLD_RUN_MESSAGE));
                }
            }
        }
    }

    public List<Flag> getFlagsByCtfEntityId(String ctfEntityId) {
        return flagRepository.getFlagsByCtfEntityId(ctfEntityId);
    }
}
