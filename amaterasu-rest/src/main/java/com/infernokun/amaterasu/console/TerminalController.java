package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.controllers.BaseController;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.accounts.LabAccountService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.utils.ComposeFacts;
import com.infernokun.amaterasu.utils.PlayerLogins;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Opens a browser terminal into one service of a Docker copy, through the agent's exec websocket. Those who work
 * in the copy get its bastion only, logged in as the bastion's user (their own login on a copy with player logins);
 * admins and facilitators may open any service, as the image's user. The browser then connects to {@code /socket-handler/terminal/{sessionId}}, which relays to
 * the agent, so it never talks to the agent itself.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/lab-tracker")
public class TerminalController extends BaseController {
    private static final Set<LabStatus> RUNNING = Set.of(LabStatus.ACTIVE, LabStatus.DEGRADED, LabStatus.ACTIVE_FAILED,
            LabStatus.FAILED_ACTIVE);
    static final String SHELL = "/bin/sh";

    private final LabTrackerService labTrackerService;
    private final ConsoleSessions consoleSessions;
    private final CurrentUser currentUser;
    private final LabAccountService labAccountService;

    /** {@code user} is who the shell runs as: the bastion's login, or "root" for the image's own. */
    public record TerminalSession(String sessionId, String path, String service, String user) {
    }

    @PostMapping("/{labTrackerId}/services/{service}/terminal")
    public ResponseEntity<ApiResponse<TerminalSession>> open(@PathVariable String labTrackerId, @PathVariable String service) {
        LabTracker tracker = labTrackerService.findLabTrackerById(labTrackerId)
                .orElseThrow(() -> new ResourceNotFoundException("Lab not found"));
        currentUser.requireTrackerAccess(tracker);

        RemoteServer server = LabTrackerService.dockerServerFor(tracker, null);
        LabType type = tracker.getLabStarted() == null ? null : tracker.getLabStarted().getLabType();
        if (type != LabType.DOCKER_COMPOSE && type != LabType.MIXED || !RemoteServer.usesAgent(server)) {
            return unavailable(HttpStatus.CONFLICT, "This lab has no terminal.");
        }
        String bastion = bastionService(tracker);
        // A test copy logs its author in as a player would be
        boolean runner = currentUser.canControl(tracker) && !tracker.isTestCopy();
        if (!runner && !Objects.equals(service, bastion)) {
            return unavailable(HttpStatus.FORBIDDEN, bastion == null ? "This lab has no bastion to open a terminal on."
                    : "Players get a terminal on the lab's bastion, " + bastion + ", only.");
        }
        Optional<DockerServiceInfo> container = tracker.getServices() == null ? Optional.empty()
                : tracker.getServices().stream().filter(candidate -> service.equals(candidate.getService())).findFirst();
        if (container.isEmpty()) {
            throw new ResourceNotFoundException("Service " + service + " is not part of this lab");
        }
        if (!RUNNING.contains(tracker.getLabStatus()) || !"running".equals(container.get().getState())) {
            return unavailable(HttpStatus.CONFLICT, service + " is " + (container.get().getState() != null
                    ? container.get().getState() : "not running") + ". Start or resume the lab first.");
        }

        // The container half's own logins; VM-only logins leave the bastion container on its shared one
        String user = runner ? null : PlayerLogins.docker(tracker) && labAccountService.appliesTo(tracker)
                ? labAccountService.ensure(tracker, currentUser.user()).username() : loginUser(tracker);
        if (!runner && user == null) {
            return unavailable(HttpStatus.CONFLICT, "The bastion's login is not known yet. Refresh the lab and try again.");
        }
        // su - gives the bastion's user a login shell in their home, as SSH would
        ConsoleSessions.Terminal terminal = new ConsoleSessions.Terminal(tracker.getId(), service, "",
                user != null ? "su - " + user : SHELL);
        String sessionId = consoleSessions.issueTerminal(currentUser.id(), server.getId(), terminal);
        log.info("TERMINAL {} may open {} of {} as {}", currentUser.id(), service, tracker.getId(), user != null ? user : "root");
        return createSuccessResponse(new TerminalSession(sessionId, "/socket-handler/terminal/" + sessionId, service,
                user != null ? user : "root"), "Terminal ready.");
    }

    /** The published bastion, or the labelled service of the lab's file when the agent publishes none. */
    static String bastionService(LabTracker tracker) {
        if (tracker.getDockerBastion() != null && tracker.getDockerBastion().name() != null) {
            return tracker.getDockerBastion().name();
        }
        return ComposeFacts.bastionService(tracker.getLabStarted().getComposeContent()).orElse(null);
    }

    private static String loginUser(LabTracker tracker) {
        String user = tracker.getDockerBastion() != null && tracker.getDockerBastion().username() != null
                ? tracker.getDockerBastion().username() : ComposeFacts.bastionUser(tracker.getLabStarted().getComposeContent());
        return ComposeFacts.validUser(user) ? user : null;
    }

    private static ResponseEntity<ApiResponse<TerminalSession>> unavailable(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(ApiResponse.<TerminalSession>builder()
                .code(status.value()).message(message).build());
    }
}
