package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.TestTick;
import com.infernokun.amaterasu.models.entities.ctf.dto.CTFEntityAnswerRequest;
import com.infernokun.amaterasu.models.entities.ctf.dto.TryItView;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.ctf.TestTickRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.CheckResult;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentStatuses;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.services.entity.lab.LabService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.services.metrics.AmaterasuMetrics;
import com.infernokun.amaterasu.utils.AESUtil;
import com.infernokun.amaterasu.utils.ComposeFacts;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Try it: authors (creators and admins) test a lab before players see it. Each author gets one private test copy per
 * lab, also of a draft and whatever the lab's run state, placed like any copy but in no player view, count, session or
 * line; Stop and Pause of the lab leave it alone. It stops when its author stops it, when its lifetime runs out (the
 * environment's copy lifetime, else {@link CopyLifetimes#TEST_COPY_MINUTES}), or when its lab or environment goes.
 * <p>
 * An answer tried here is checked exactly as a player's is, but never scores, records an attempt or meets the rate
 * limit. A correct one leaves a tick, which counts while the question's answer settings stay as they were.
 * Not transactional: starting and stopping call the servers.
 */
@Service
@RequiredArgsConstructor
public class LabTestService {
    private static final Logger LOGGER = LoggerFactory.getLogger(LabTestService.class);
    static final String NO_ENVIRONMENT = "This lab has no environment";
    static final String NOT_BUILT = "Build the machines first";
    static final String NOT_READY = "The environment is not ready yet. Check it on a server first";
    static final String START_FIRST = "Start your test copy first";
    static final String NEEDS_AGENT = "Can't be tried here yet: it needs a Docker environment with the agent";
    static final int CHECK_TIMEOUT_SECONDS = 30;

    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final CTFEntityService ctfEntityService;
    private final FlagService flagService;
    private final LabTrackerService labTrackerService;
    private final LabService labService;
    private final EnvironmentAvailabilityService availability;
    private final LabActionGuard labActionGuard;
    private final AgentDockerClient agent;
    private final TestTickRepository ticks;
    private final AmaterasuMetrics metrics;
    private final CurrentUser currentUser;
    private final AESUtil aesUtil;
    private final ApplicationEventPublisher events;

    // --- Reading -----------------------------------------------------------------------------------------------------

    public TryItView view(String roomId) {
        requireAuthor();
        return view(room(roomId), currentUser.id());
    }

    private TryItView view(Room room, String userId) {
        Lab environment = environmentOf(room);
        boolean dockerChecks = environment != null
                && (environment.getLabType() == LabType.DOCKER_COMPOSE || environment.getLabType() == LabType.MIXED);
        LabTracker copy = environment != null ? labTrackerService.findTestCopy(room.getId(), userId).orElse(null) : null;
        Map<String, TestTick> newest = validTicks(room);
        Map<String, String> names = names(newest.values().stream().map(TestTick::getUserId).distinct().toList());
        List<TryItView.Question> questions = new ArrayList<>();
        for (CTFEntity question : ctfEntityService.findCTFEntitiesByRoomId(room.getId())) {
            questions.add(question(question, dockerChecks, newest.get(question.getId()), names));
        }
        int tryable = (int) questions.stream().filter(TryItView.Question::tryable).count();
        int answered = (int) questions.stream().filter(q -> q.tryable() && q.ticked()).count();
        return new TryItView(room.getId(), environment != null ? environment.getId() : null,
                environment != null ? environment.getName() : null, environment != null ? environment.getLabType() : null,
                environment != null, blocked(environment), copy != null ? testCopy(room, copy) : null, questions, answered,
                tryable);
    }

    private static TryItView.Question question(CTFEntity question, boolean dockerChecks, TestTick tick, Map<String, String> names) {
        String kind = question.runsInLab() ? question.getCtfType().name() : "FLAG";
        String why = null;
        if (question.runsInLab() && !dockerChecks) {
            why = NEEDS_AGENT;
        } else if (!RoomService.answerable(question)) {
            why = question.runsInLab() ? "Give it a check id first" : "Give it a flag first";
        }
        boolean tryable = why == null;
        boolean ticked = tryable && tick != null;
        return new TryItView.Question(question.getId(), question.getQuestion(), kind, tryable, why, ticked,
                ticked ? tick.getAnsweredAt() : null, ticked ? names.getOrDefault(tick.getUserId(), "Removed author") : null);
    }

    /** Why no test copy can start; null when one can, or when the lab needs none. */
    private static String blocked(Lab environment) {
        if (environment == null) {
            return null;
        }
        if (!environment.isReady()) {
            return environment.isMachineBuilder() ? NOT_BUILT : NOT_READY;
        }
        return null;
    }

    private TryItView.TestCopy testCopy(Room room, LabTracker tracker) {
        tracker.setPendingAction(labActionGuard.actionFor(tracker.getId()));
        RemoteServer on = LabEnvironmentService.deployedOn(tracker);
        boolean stale = tracker.getLabStarted() != null && !Objects.equals(tracker.getLabStarted().getId(), room.getEnvironmentId());
        String bastion = bastionService(tracker);
        RemoteServer docker = LabTrackerService.dockerServerFor(tracker, null);
        LabType type = tracker.getLabStarted() != null ? tracker.getLabStarted().getLabType() : null;
        boolean terminal = (type == LabType.DOCKER_COMPOSE || type == LabType.MIXED) && RemoteServer.usesAgent(docker)
                && bastion != null && EnvironmentStatuses.isUp(tracker);
        return new TryItView.TestCopy(tracker.getId(), LabEnvironmentService.TEST + tracker.getTesterUserId(),
                EnvironmentStatuses.of(tracker), on != null ? on.getName() : null, tracker.getExpiresAt(), stale, terminal,
                terminal ? bastion : null, EnvironmentStatuses.isUp(tracker) ? login(tracker) : null, tracker);
    }

    private static String bastionService(LabTracker tracker) {
        if (tracker.getDockerBastion() != null && tracker.getDockerBastion().name() != null) {
            return tracker.getDockerBastion().name();
        }
        return tracker.getLabStarted() != null && tracker.getLabStarted().getComposeContent() != null
                ? ComposeFacts.bastionService(tracker.getLabStarted().getComposeContent()).orElse(null) : null;
    }

    /** The copy's own login, as GET /api/lab-tracker/{id}/access gives it to whoever works in a copy alone. */
    private TryItView.Login login(LabTracker tracker) {
        String password = null;
        try {
            password = tracker.getAccessPassword() != null ? aesUtil.decrypt(tracker.getAccessPassword()) : null;
        } catch (RuntimeException e) {
            LOGGER.warn("Could not read the password of test copy {}: {}", tracker.getId(), e.getMessage());
        }
        DockerBastion docker = tracker.getDockerBastion();
        if (docker != null) {
            return new TryItView.Login(docker.username(), password, docker.accessAddress(), docker.accessPort(), docker.name());
        }
        List<ProxmoxVM> vms = tracker.getVms() != null ? tracker.getVms() : List.of();
        ProxmoxVM bastion = vms.stream().filter(ProxmoxVM::isBastion).findFirst().orElse(null);
        String username = bastion != null && bastion.getCiuser() != null ? bastion.getCiuser()
                : vms.stream().map(ProxmoxVM::getCiuser).filter(Objects::nonNull).findFirst().orElse(null);
        if (bastion == null && username == null && password == null) {
            return null;
        }
        return new TryItView.Login(username, password, bastion != null ? bastion.getAccessAddress() : null,
                bastion != null ? (bastion.getAccessPort() != null ? bastion.getAccessPort() : 22) : null,
                bastion != null ? bastion.getName() : null);
    }

    // --- The test copy -----------------------------------------------------------------------------------------------

    /**
     * Starts the caller's test copy. One already running is left as it is; one of an older environment, or that failed,
     * is torn down first. With no room on any server it says so and does not wait.
     */
    public TryItView.Action start(String roomId) {
        requireAuthor();
        Room room = room(roomId);
        String userId = currentUser.id();
        Lab environment = environmentOf(room);
        if (environment == null) {
            throw new IllegalArgumentException(NO_ENVIRONMENT);
        }
        String blocked = blocked(environment);
        if (blocked != null) {
            throw new IllegalStateException(blocked);
        }
        LabTracker tracker = labTrackerService.findTestCopy(room.getId(), userId).orElse(null);
        if (tracker != null && labActionGuard.isBusy(tracker.getId())) {
            return action(false, "Your test copy is busy with another action", room, userId);
        }
        boolean current = tracker != null && tracker.getLabStarted() != null
                && environment.getId().equals(tracker.getLabStarted().getId());
        if (tracker != null && current && EnvironmentStatuses.isUp(tracker)) {
            return action(true, "Your test copy is running", room, userId);
        }
        if (tracker != null && LabEnvironmentService.deployedOn(tracker) != null) {
            LabActionResult stopped = stopTracker(tracker, userId);
            if (!stopped.isSuccessful()) {
                return action(false, "Your old test copy could not be stopped: " + outputOf(stopped), room, userId);
            }
            tracker = labTrackerService.findLabTrackerById(tracker.getId()).orElse(null);
        }
        Placement placement = availability.reserve(environment, null);
        LabActionResult result = null;
        try {
            if (placement.server() == null) {
                String why = placement.problem();
                return action(false, "No server has room for a test copy right now." + (why != null ? " " + why : ""), room, userId);
            }
            if (tracker == null) {
                tracker = labTrackerService.createLabTracker(LabTracker.builder()
                        .labStarted(environment)
                        .testRoomId(room.getId())
                        .testerUserId(userId)
                        .labStatus(LabStatus.NONE)
                        .build());
            } else if (!current) {
                tracker.setLabStarted(environment);
                tracker = labTrackerService.updateLabTracker(tracker);
            }
            result = labService.startLab(environment.getId(), userId, tracker.getId(), placement.server(), false);
        } finally {
            availability.release(placement, result != null && result.isSuccessful(), vmIds(result));
        }
        events.publishEvent(new RoomActivityEvent(room.getId()));
        return action(result.isSuccessful(), result.isSuccessful() ? "Your test copy is running" : outputOf(result), room, userId);
    }

    /** Stops the caller's test copy and removes what it deployed. */
    public TryItView.Action stop(String roomId) {
        requireAuthor();
        Room room = room(roomId);
        String userId = currentUser.id();
        LabTracker tracker = labTrackerService.findTestCopy(room.getId(), userId)
                .filter(found -> LabEnvironmentService.deployedOn(found) != null).orElse(null);
        if (tracker == null) {
            return action(true, "Your test copy is not running", room, userId);
        }
        LabActionResult result = stopTracker(tracker, userId);
        events.publishEvent(new RoomActivityEvent(room.getId()));
        return action(result.isSuccessful(), result.isSuccessful() ? "Your test copy was stopped" : outputOf(result), room, userId);
    }

    private TryItView.Action action(boolean successful, String message, Room room, String userId) {
        return new TryItView.Action(successful, message, view(room, userId));
    }

    private LabActionResult stopTracker(LabTracker tracker, String actorId) {
        String environmentId = tracker.getLabStarted() != null ? tracker.getLabStarted().getId() : null;
        return labService.stopLab(environmentId, actorId, tracker.getId(), null, false);
    }

    /**
     * Stops test copies whose time is up, whose lab or author is gone; a stopped one whose lab is gone is removed.
     * One on an offline server or busy with an action waits for a later run.
     */
    @Scheduled(cron = "45 * * * * *")
    public void sweep() {
        stopDue(Instant.now());
    }

    public void stopDue(Instant now) {
        for (LabTracker tracker : labTrackerService.findAllTestCopies()) {
            try {
                boolean roomGone = tracker.getTestRoomId() == null || roomRepository.findById(tracker.getTestRoomId()).isEmpty();
                RemoteServer on = LabEnvironmentService.deployedOn(tracker);
                if (on == null) {
                    if (roomGone && tracker.getLabStatus() != LabStatus.DELETED && !labActionGuard.isBusy(tracker.getId())) {
                        labTrackerService.deleteLabTracker(tracker.getId());
                    }
                    continue;
                }
                boolean authorGone = userRepository.findById(tracker.getTesterUserId()).isEmpty();
                if (!(roomGone || authorGone || !now.isBefore(deadline(tracker)))
                        || labActionGuard.isBusy(tracker.getId()) || !online(on)) {
                    continue;
                }
                LabActionResult result = stopTracker(tracker, AuditService.SYSTEM);
                LOGGER.info("Stopped test copy {}: {}", tracker.getId(), result.isSuccessful() ? "ok" : outputOf(result));
                if (result.isSuccessful() && roomGone) {
                    labTrackerService.deleteLabTracker(tracker.getId());
                }
                if (!roomGone) {
                    events.publishEvent(new RoomActivityEvent(tracker.getTestRoomId()));
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Could not stop test copy {}: {}", tracker.getId(), e.getMessage());
            }
        }
    }

    /** When the copy stops: its deadline, or, for one that never got one (a failed start), its lifetime from its last change. */
    static Instant deadline(LabTracker tracker) {
        if (tracker.getExpiresAt() != null) {
            return tracker.getExpiresAt();
        }
        Instant changed = tracker.getUpdatedAt() != null ? tracker.getUpdatedAt().atZone(ZoneId.systemDefault()).toInstant() : Instant.EPOCH;
        return changed.plus(Duration.ofMinutes(CopyLifetimes.testMinutes(tracker)));
    }

    private static boolean online(RemoteServer server) {
        return server.getRemoteServerStats() != null && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE;
    }

    /** The lab is gone: its test copies are torn down and removed with its ticks. One that fails waits for {@link #sweep}. */
    public void roomDeleted(String roomId) {
        ticks.deleteByRoomId(roomId);
        for (LabTracker tracker : labTrackerService.findTestCopies(roomId)) {
            try {
                if (LabEnvironmentService.deployedOn(tracker) != null
                        && !stopTracker(tracker, currentUserIdOrSystem()).isSuccessful()) {
                    continue;
                }
                labTrackerService.deleteLabTracker(tracker.getId());
            } catch (RuntimeException e) {
                LOGGER.warn("Could not remove test copy {} of deleted lab {}: {}", tracker.getId(), roomId, e.getMessage());
            }
        }
    }

    /**
     * The environment is about to be deleted: its test copies are stopped, unless a player's copy is still deployed,
     * which refuses the delete anyway.
     */
    public void environmentDeleting(String labId) {
        Lab lab;
        try {
            lab = labService.findLabById(labId);
        } catch (RuntimeException e) {
            return;
        }
        List<LabTracker> trackers = labTrackerService.findByLabStarted(lab);
        boolean blocked = trackers.stream().anyMatch(tracker -> !tracker.isTestCopy() && LabEnvironmentService.deployedOn(tracker) != null);
        if (blocked) {
            return;
        }
        for (LabTracker tracker : trackers) {
            if (tracker.isTestCopy() && LabEnvironmentService.deployedOn(tracker) != null) {
                stopTracker(tracker, currentUserIdOrSystem());
            }
        }
    }

    private String currentUserIdOrSystem() {
        return currentUser.isAuthenticated() ? currentUser.id() : AuditService.SYSTEM;
    }

    // --- Answers -----------------------------------------------------------------------------------------------------

    /**
     * Checks an answer as a player's is checked: a flag by the question's flags, a code or check question by the lab's
     * checker run in the caller's test copy. A lab with an environment needs the caller's test copy running. A
     * correct answer leaves the caller's tick; nothing is scored or recorded as an attempt.
     */
    public TryItView.Answer answer(String roomId, String questionId, String answer, String code) {
        requireAuthor();
        Room room = room(roomId);
        String userId = currentUser.id();
        CTFEntity question = ctfEntityService.findCTFEntityByIdWithFlags(questionId);
        if (question.getRoom() == null || !room.getId().equals(question.getRoom().getId())) {
            throw new IllegalArgumentException("That question is not in this lab");
        }
        Lab environment = environmentOf(room);
        boolean dockerChecks = environment != null
                && (environment.getLabType() == LabType.DOCKER_COMPOSE || environment.getLabType() == LabType.MIXED);
        TryItView.Question before = question(question, dockerChecks, null, Map.of());
        if (!before.tryable()) {
            throw new IllegalStateException(before.why());
        }
        LabTracker copy = null;
        if (environment != null) {
            copy = labTrackerService.findTestCopy(room.getId(), userId)
                    .filter(EnvironmentStatuses::isUp)
                    .filter(found -> found.getLabStarted() != null && environment.getId().equals(found.getLabStarted().getId()))
                    .orElseThrow(() -> new IllegalStateException(START_FIRST));
        }

        boolean correct;
        String message;
        String output = null;
        if (question.runsInLab()) {
            CheckResult result = check(question, copy, code);
            correct = result.passed();
            message = result.message();
            output = result.output();
        } else {
            if (answer != null && answer.length() > FlagService.MAX_FLAG) {
                throw new IllegalArgumentException("Answers can be up to " + FlagService.MAX_FLAG + " characters");
            }
            // The same match players get: every flag, the lab's flag wrapper, each flag's case setting
            correct = flagService.validateFlag(CTFEntityAnswerRequest.builder().roomId(room.getId())
                    .questionId(question.getId()).flag(answer).build());
            message = correct ? "Correct" : "Not accepted";
        }
        metrics.testAnswer(room, correct);
        TestTick tick = correct ? tick(room, question, userId) : validTicks(room).get(question.getId());
        Map<String, String> names = tick != null ? names(List.of(tick.getUserId())) : Map.of();
        return new TryItView.Answer(correct, message, output, question(question, dockerChecks, tick, names));
    }

    private CheckResult check(CTFEntity question, LabTracker copy, String code) {
        String sent = question.getCtfType() == CTFType.CODE ? (code == null ? "" : code) : null;
        if (sent != null && sent.getBytes(StandardCharsets.UTF_8).length > CTFEntityService.MAX_CODE_BYTES) {
            throw new IllegalArgumentException("Code is limited to 64 KiB");
        }
        RemoteServer server = LabTrackerService.dockerServerFor(copy, null);
        if (server == null) {
            throw new IllegalStateException(START_FIRST);
        }
        if (!RemoteServer.usesAgent(server)) {
            throw new IllegalStateException(NEEDS_AGENT);
        }
        try {
            return agent.runCheck(copy, server, question.getCheckId(), sent, currentUser.username(), "", CHECK_TIMEOUT_SECONDS);
        } catch (AgentException e) {
            LOGGER.warn("Check {} in test copy {} could not run: {}", question.getCheckId(), copy.getId(), e.full());
            throw new IllegalStateException(RunnerAnswerService.why(e));
        }
    }

    private TestTick tick(Room room, CTFEntity question, String userId) {
        TestTick tick = ticks.findByRoomIdAndQuestionIdAndUserId(room.getId(), question.getId(), userId).orElseGet(() -> {
            TestTick fresh = new TestTick();
            fresh.setRoomId(room.getId());
            fresh.setQuestionId(question.getId());
            fresh.setUserId(userId);
            return fresh;
        });
        tick.setAnsweredAt(Instant.now());
        tick.setFingerprint(fingerprint(question, room.getSurroundTag()));
        try {
            return ticks.save(tick);
        } catch (DataIntegrityViolationException e) {
            // Two answers at once: the other one ticked it
            return ticks.findByRoomIdAndQuestionIdAndUserId(room.getId(), question.getId(), userId).orElse(tick);
        }
    }

    /** The newest tick per question that still matches the question's answer settings. */
    private Map<String, TestTick> validTicks(Room room) {
        Map<String, String> fingerprints = ctfEntityService.findCTFEntitiesByRoomId(room.getId()).stream()
                .collect(Collectors.toMap(CTFEntity::getId, question -> fingerprint(question, room.getSurroundTag())));
        return ticks.findByRoomId(room.getId()).stream()
                .filter(tick -> tick.getFingerprint() != null && tick.getFingerprint().equals(fingerprints.get(tick.getQuestionId())))
                .collect(Collectors.toMap(TestTick::getQuestionId, Function.identity(),
                        (a, b) -> Comparator.comparing(TestTick::getAnsweredAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                                .compare(a, b) >= 0 ? a : b));
    }

    /**
     * What an answer is checked against: a question's flags (type, text, case, wrapper, and the lab's wrapper when a flag
     * uses it), or its kind and check id. A tick counts only while this stays the same.
     */
    public static String fingerprint(CTFEntity question, String surroundTag) {
        StringBuilder text = new StringBuilder();
        if (question.runsInLab()) {
            text.append(question.getCtfType().name()).append('\n').append(Objects.toString(question.getCheckId(), "").trim());
        } else {
            List<Flag> flags = question.getFlags() != null ? question.getFlags() : List.of();
            flags.stream()
                    .map(flag -> flag.effectiveType() + "|" + Boolean.TRUE.equals(flag.getCaseSensitive()) + "|"
                            + Boolean.TRUE.equals(flag.getSurroundWithTag()) + "|" + Objects.toString(flag.getFlag(), "").trim())
                    .sorted()
                    .forEach(line -> text.append(line).append('\n'));
            if (flags.stream().anyMatch(flag -> Boolean.TRUE.equals(flag.getSurroundWithTag()))) {
                text.append("wrapper|").append(Objects.toString(surroundTag, "").trim());
            }
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Helpers -----------------------------------------------------------------------------------------------------

    private void requireAuthor() {
        if (!currentUser.isAdmin() && !currentUser.hasRole(Role.CREATOR)) {
            throw new AccessDeniedException("Only authors try labs");
        }
    }

    private Room room(String roomId) {
        return roomRepository.findById(roomId)
                .orElseThrow(() -> new com.infernokun.amaterasu.exceptions.ResourceNotFoundException("Lab " + roomId + " not found"));
    }

    private static Lab environmentOf(Room room) {
        return room.effectiveMode() == EnvironmentMode.NONE ? null : room.getEnvironment();
    }

    private Map<String, String> names(List<String> userIds) {
        return userRepository.findAllById(userIds).stream().collect(Collectors.toMap(User::getId, User::getUsername));
    }

    private static List<Integer> vmIds(LabActionResult result) {
        LabTracker started = result != null ? result.getLabTracker() : null;
        return started != null && started.getVms() != null ? started.getVms().stream().map(ProxmoxVM::getVmid).toList() : List.of();
    }

    private static String outputOf(LabActionResult result) {
        return result.getOutput() == null || result.getOutput().isBlank() ? "no reason given" : result.getOutput().trim();
    }
}
