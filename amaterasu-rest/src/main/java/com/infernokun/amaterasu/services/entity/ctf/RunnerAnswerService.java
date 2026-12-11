package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CodeDraft;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.CTFEntityAnswerRequest;
import com.infernokun.amaterasu.models.entities.ctf.dto.CTFEntityAnswerResponse;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.repositories.ctf.CodeDraftRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.CheckResult;
import com.infernokun.amaterasu.services.alt.AnswerThrottle;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentStatuses;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * CODE and CHECK questions: the lab's checker judges them inside the player's own copy, through the Docker agent
 * (API.md, Checks). Nothing a player sends runs in the API. A checker that could not judge is not an attempt.
 */
@Service
public class RunnerAnswerService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunnerAnswerService.class);
    static final int TIMEOUT_SECONDS = 30;
    static final int MAX_OUTPUT = 8 * 1024;
    static final int MAX_MESSAGE = 2000;
    static final String START_FIRST = "Start your environment first";
    static final String NEEDS_AGENT = "This question needs a Docker host with the agent";
    static final String COULD_NOT_RUN = "The checker could not run your code. This was not counted as an attempt.";

    private final FlagService flagService;
    private final LabEnvironmentService labEnvironmentService;
    private final TeamResolver teamResolver;
    private final AnswerThrottle answerThrottle;
    private final AgentDockerClient agent;
    private final CodeDraftRepository codeDrafts;
    private final TransactionTemplate transaction;

    public RunnerAnswerService(FlagService flagService, LabEnvironmentService labEnvironmentService, TeamResolver teamResolver,
                               AnswerThrottle answerThrottle, AgentDockerClient agent, CodeDraftRepository codeDrafts,
                               PlatformTransactionManager transactionManager) {
        this.flagService = flagService;
        this.labEnvironmentService = labEnvironmentService;
        this.teamResolver = teamResolver;
        this.answerThrottle = answerThrottle;
        this.agent = agent;
        this.codeDrafts = codeDrafts;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** A judged run, recorded as an attempt; runs the checker could not judge throw instead. */
    public record RunResult(boolean passed, String message, String output, long durationMs, CTFEntityAnswerResponse answer) {
    }

    private record Target(String username, Room room, CTFEntity question, String teamName,
                          LabTracker copy, RemoteServer server) {
    }

    /** Runs the player's code (or, for CHECK, just the check) in their copy and records the verdict as an attempt. */
    public RunResult run(String userId, String roomId, String questionId, String code) {
        CTFEntityAnswerRequest request = CTFEntityAnswerRequest.builder().roomId(roomId).questionId(questionId).build();
        Target target = transaction.execute(status -> target(userId, request));
        boolean isCode = target.question().getCtfType() == CTFType.CODE;
        String sent = isCode ? (code == null ? "" : code) : null;
        if (isCode) {
            if (sent.getBytes(StandardCharsets.UTF_8).length > CTFEntityService.MAX_CODE_BYTES) {
                throw new IllegalArgumentException("Code is limited to 64 KiB");
            }
            saveDraft(userId, questionId, sent);
        }
        answerThrottle.check(target.room(), userId);

        CheckResult result;
        try {
            result = agent.runCheck(target.copy(), target.server(), target.question().getCheckId(), sent, target.username(),
                    target.teamName(), TIMEOUT_SECONDS);
        } catch (AgentException e) {
            LOGGER.warn("Check {} for {} in copy {} on {} could not run: {}", target.question().getCheckId(), target.username(),
                    target.copy().getId(), target.server().getName(), e.full());
            throw new IllegalStateException(why(e));
        }
        String message = trim(result.message(), MAX_MESSAGE);
        String output = trim(result.output(), MAX_OUTPUT);
        CTFEntityAnswerResponse answer = RetryOnConflict.once(() -> flagService.recordRun(userId, request, result.passed(),
                new FlagService.Run(sent, message, output)));
        return new RunResult(result.passed(), message, output, result.durationMs(), answer);
    }

    /** The code the player last ran for a question, or null. */
    public String lastCode(String userId, String questionId) {
        return codeDrafts.findByUserIdAndCtfEntityId(userId, questionId).map(CodeDraft::getCode).orElse(null);
    }

    private Target target(String userId, CTFEntityAnswerRequest request) {
        FlagService.Answering answering = flagService.prepareRun(userId, request);
        Room room = answering.room();
        Optional<LabTracker> found = labEnvironmentService.copyFor(room, answering.user());
        if (found.isEmpty()) {
            if (room.getEnvironment() == null) {
                throw new IllegalStateException("This lab has no environment for the checker to run in");
            }
            throw new IllegalStateException(START_FIRST);
        }
        LabTracker copy = found.get();
        LabType type = copy.getLabStarted() != null ? copy.getLabStarted().getLabType() : null;
        if (type != LabType.DOCKER_COMPOSE && type != LabType.MIXED) {
            throw new IllegalStateException(NEEDS_AGENT);
        }
        if (!EnvironmentStatuses.isUp(copy)) {
            throw new IllegalStateException(copy.getLabStatus() == LabStatus.PAUSED
                    ? "Your environment is paused. Start it again first" : START_FIRST);
        }
        RemoteServer server = LabTrackerService.dockerServerFor(copy, null);
        if (server == null) {
            throw new IllegalStateException(START_FIRST);
        }
        if (!RemoteServer.usesAgent(server)) {
            throw new IllegalStateException(NEEDS_AGENT);
        }
        Team team = teamResolver.teamOf(room, answering.user());
        return new Target(answering.user().getUsername(), room, answering.ctfEntity(),
                team != null ? team.getName() : "", copy, server);
    }

    private void saveDraft(String userId, String questionId, String code) {
        try {
            transaction.executeWithoutResult(status -> {
                CodeDraft draft = codeDrafts.findByUserIdAndCtfEntityId(userId, questionId).orElseGet(() -> {
                    CodeDraft fresh = new CodeDraft();
                    fresh.setUserId(userId);
                    fresh.setCtfEntityId(questionId);
                    return fresh;
                });
                draft.setCode(code);
                draft.setUpdatedAt(LocalDateTime.now());
                codeDrafts.save(draft);
            });
        } catch (RuntimeException e) {
            // Two runs at once; the other one kept its code
            LOGGER.debug("Could not keep the code for {}: {}", questionId, e.getMessage());
        }
    }

    static String why(AgentException e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        return switch (e.code()) {
            case "not_found" -> message.contains("amaterasu.runner")
                    ? "Your environment has no running checker. Restart your environment, or tell a facilitator if it keeps happening"
                    : START_FIRST;
            case "timeout" -> "The checker did not finish in time. This was not counted as an attempt; try again.";
            case "busy" -> "The checker is busy with other runs. Try again in a few seconds; this was not counted.";
            default -> COULD_NOT_RUN;
        };
    }

    private static String trim(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
