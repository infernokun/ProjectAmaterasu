package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView.EnvironmentCopy;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.EnvironmentStatus;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Runs a lab's environment from the lab page. Admins and the lab's facilitators start and stop every
 * copy: the shared one, each team's, and the solo copy players without a team share. Players only see
 * the copy they work in.
 */
@Service
@RequiredArgsConstructor
public class LabEnvironmentService {
    public static final String SHARED = "shared";
    public static final String SOLO = "solo";
    public static final String TEAM = "team:";
    static final String NOT_RUNNING = "Not running yet: an admin starts this environment.";
    static final String PAUSED = "Paused: an admin resumes this environment.";
    private static final Set<LabStatus> NOT_DEPLOYED = Set.of(LabStatus.STOPPED, LabStatus.DELETED, LabStatus.NONE);

    private final LabTrackerService labTrackerService;
    private final LabService labService;
    private final RemoteServerService remoteServerService;
    private final CurrentUser currentUser;
    private final LabActionGuard labActionGuard;
    private final TeamRepository teamRepository;
    private final UserRepository userRepository;
    private final TeamResolver teamResolver;
    private final EnvironmentAvailabilityService availability;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    /** One copy of a lab's environment: the shared one, a team's, or the solo copy. */
    record Copy(String target, Team team, boolean solo, Optional<LabTracker> tracker) {
    }

    /** The copy the viewer works in: the lab's shared one, their team's, or the solo copy. */
    public Optional<LabTracker> copyFor(Room room, User viewer) {
        Lab environment = room.getEnvironment();
        return switch (room.effectiveMode()) {
            case NONE -> Optional.empty();
            case SHARED -> labTrackerService.findSharedCopy(room.getId(), environment);
            case PER_TEAM -> {
                Team team = teamResolver.teamOf(room, viewer);
                yield team != null ? labTrackerService.findTeamCopy(environment, team) : labTrackerService.findSoloCopy(environment);
            }
        };
    }

    /** The target of the copy the user works in ("shared", "solo" or "team:" and an id); empty without an environment. */
    public Optional<String> copyTargetFor(Room room, User user) {
        return switch (room.effectiveMode()) {
            case NONE -> Optional.empty();
            case SHARED -> Optional.of(SHARED);
            case PER_TEAM -> {
                Team team = teamResolver.teamOf(room, user);
                yield Optional.of(team != null ? TEAM + team.getId() : SOLO);
            }
        };
    }

    /** Null for a lab without an environment. Those who run the lab also get every copy. */
    public EnvironmentView view(Room room, User viewer, boolean canRun) {
        return view(room, viewer, canRun, true);
    }

    public EnvironmentView view(Room room, User viewer, boolean canRun, boolean withCopies) {
        EnvironmentMode mode = room.effectiveMode();
        if (mode == EnvironmentMode.NONE) {
            return null;
        }
        Lab environment = room.getEnvironment();
        LabTracker tracker = copyFor(room, viewer).map(this::withPending).orElse(null);
        EnvironmentStatus status = EnvironmentStatuses.of(tracker);
        boolean published = LabService.isPublished(environment);
        String note = null;
        if (!published) {
            note = environment.getName() + " is still a draft. Its authors publish it before it can start.";
        } else if (!canRun && status == EnvironmentStatus.PAUSED) {
            note = tracker != null && tracker.getAutoPauseReason() != null
                    ? tracker.getAutoPauseReason() + ". An admin resumes this environment." : PAUSED;
        } else if (!canRun && (status == EnvironmentStatus.NOT_RUNNING || status == EnvironmentStatus.FAILED)) {
            note = NOT_RUNNING;
        }
        Team team = teamResolver.teamOf(room, viewer);
        String copyLabel = mode == EnvironmentMode.SHARED ? "Shared copy"
                : team != null ? team.getName() + "'s copy" : "Solo copy";
        int running = mode == EnvironmentMode.SHARED ? (EnvironmentStatuses.isUp(tracker) ? 1 : 0)
                : (int) labTrackerService.findByLabStarted(environment).stream()
                .filter(copy -> !copy.isShared() && EnvironmentStatuses.isUp(copy))
                .count();
        // Where copies are and where a new one would start, for those who start them
        String startsOn = null;
        String cannotStart = null;
        List<ServerAvailability> servers = List.of();
        if (canRun && published && withCopies) {
            startsOn = availability.placement(environment).map(RemoteServer::getName).orElse(null);
            cannotStart = startsOn == null ? availability.whyNoServer(environment) : null;
            servers = availability.forEnvironment(environment);
        }
        List<EnvironmentCopy> copies = canRun && withCopies ? copies(room, startsOn) : List.of();
        return new EnvironmentView(environment.getId(), environment.getName(), environment.getLabType(), mode,
                status, tracker != null ? tracker.getId() : null, tracker, copyLabel, canRun && published, note,
                running, copies, startsOn, cannotStart, servers);
    }

    /** Every copy of the lab's environment: the shared one, or one per team in the lab then the solo copy. */
    public List<EnvironmentCopy> copies(Room room) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            return List.of();
        }
        return copies(room, availability.placement(room.getEnvironment()).map(RemoteServer::getName).orElse(null));
    }

    private List<EnvironmentCopy> copies(Room room, String placement) {
        Lab environment = room.getEnvironment();
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            Copy shared = new Copy(SHARED, null, false, labTrackerService.findSharedCopy(room.getId(), environment));
            return List.of(view(shared, "Shared copy", userRepository.count(), placement));
        }
        if (room.effectiveMode() != EnvironmentMode.PER_TEAM) {
            return List.of();
        }
        Map<String, Long> members = teamResolver.memberCounts(room);
        List<EnvironmentCopy> views = new ArrayList<>();
        for (Team team : teamResolver.teamsIn(room)) {
            Copy copy = new Copy(TEAM + team.getId(), team, false, labTrackerService.findTeamCopy(environment, team));
            views.add(view(copy, team.getName(), members.getOrDefault(team.getId(), 0L), placement));
        }
        Copy solo = new Copy(SOLO, null, true, labTrackerService.findSoloCopy(environment));
        views.add(view(solo, "Solo copy", members.getOrDefault(TeamResolver.SOLO, 0L), placement));
        return views;
    }

    /**
     * One copy as its row shows it, labelled "Shared copy", "Solo copy" or the team's name. Placement is not
     * asked for, so no server is called.
     */
    public Optional<EnvironmentCopy> copy(Room room, String target) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            return Optional.empty();
        }
        Copy copy = resolve(room, target);
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            return Optional.of(view(copy, "Shared copy", userRepository.count(), null));
        }
        long members = teamResolver.memberCounts(room).getOrDefault(copy.team() != null ? copy.team().getId() : TeamResolver.SOLO, 0L);
        return Optional.of(view(copy, copy.team() != null ? copy.team().getName() : "Solo copy", members, null));
    }

    private EnvironmentCopy view(Copy copy, String label, long members, String placement) {
        LabTracker tracker = copy.tracker().map(this::withPending).orElse(null);
        RemoteServer on = deployedOn(tracker);
        boolean online = on != null && EnvironmentAvailabilityService.online(on);
        String freshOn = on != null && !online && placement != null && !placement.equals(on.getName()) ? placement : null;
        return new EnvironmentCopy(copy.target(), label, copy.team() != null ? copy.team().getId() : null, copy.solo(),
                (int) members, EnvironmentStatuses.of(tracker), tracker != null ? tracker.getId() : null, tracker,
                on != null ? on.getName() : null, online, on != null ? on.getName() : placement, freshOn);
    }

    public LabTracker withPending(LabTracker tracker) {
        tracker.setPendingAction(labActionGuard.actionFor(tracker.getId()));
        return tracker;
    }

    /**
     * Starts, or resumes, one copy. A first start creates it. A copy whose server is offline only starts
     * again with fresh: a new copy on another server, leaving the old VMs or containers where they are.
     */
    public LabActionResult start(Room room, String target, String remoteServerId, boolean fresh) {
        Lab environment = requireEnvironment(room);
        currentUser.requireCanRun(room);
        Copy copy = resolve(room, target);
        LabTracker tracker = copy.tracker().orElse(null);
        RemoteServer stranded = deployedOn(tracker);
        if (stranded != null && !EnvironmentAvailabilityService.online(stranded)) {
            return startElsewhere(environment, copy, tracker, stranded, remoteServerId, fresh);
        }
        // A deployed copy resumes where it is; a new one gets a server with room, held until the start is done
        RemoteServer deployed = deployedOn(tracker);
        Placement placement = deployed != null ? null : availability.reserve(environment, requested(remoteServerId));
        RemoteServer server = deployed != null ? deployed : placement.server();
        if (server == null) {
            String why = placement.problem();
            return new LabActionResult(false, tracker, why != null ? why : "No " + serverKind(environment)
                    + " is online and taking new labs for " + environment.getName() + ". Check the servers.");
        }
        LabActionResult result = null;
        try {
            result = startOn(environment, copy, tracker, room, server);
            return result;
        } finally {
            availability.release(placement, result != null && result.isSuccessful(), vmIds(result));
        }
    }

    private LabActionResult startOn(Lab environment, Copy copy, LabTracker tracker, Room room, RemoteServer server) {
        if (tracker == null) {
            tracker = labTrackerService.createLabTracker(LabTracker.builder()
                    .labStarted(environment)
                    .labOwner(copy.team())
                    .roomId(SHARED.equals(copy.target()) ? room.getId() : null)
                    .solo(copy.solo() ? Boolean.TRUE : null)
                    .labStatus(LabStatus.NONE)
                    .build());
        }
        return labService.startLab(environment.getId(), currentUser.id(), tracker.getId(), server);
    }

    public LabActionResult pause(Room room, String target) {
        LabTracker tracker = requireCopy(room, target);
        return labService.pauseLab(tracker.getLabStarted().getId(), currentUser.id(), tracker.getId(), null);
    }

    public LabActionResult stop(Room room, String target) {
        LabTracker tracker = requireCopy(room, target);
        return labService.stopLab(tracker.getLabStarted().getId(), currentUser.id(), tracker.getId(), null);
    }

    /**
     * Destroys a copy and starts it again from its image or templates on the same server, as one action.
     * Scores and answers are untouched; whatever was changed inside the copy is lost.
     */
    public LabActionResult rebuild(Room room, String target) {
        Lab environment = requireEnvironment(room);
        currentUser.requireCanRun(room);
        Copy copy = resolve(room, target);
        String label = label(copy);
        LabTracker tracker = copy.tracker().orElse(null);
        RemoteServer server = deployedOn(tracker);
        if (server == null) {
            return new LabActionResult(false, tracker, label + " is not deployed, so there is nothing to rebuild. Start it instead.");
        }
        if (labActionGuard.isBusy(tracker.getId())) {
            return new LabActionResult(false, tracker, "Another action is already running for this lab");
        }
        // Checked before anything is torn down, so a copy is never left destroyed
        if (!EnvironmentAvailabilityService.online(server)) {
            return new LabActionResult(false, tracker, label + " is on " + server.getName()
                    + ", which is offline, so it cannot be rebuilt there. Bring it back, or start a fresh copy elsewhere.");
        }
        if (RemoteServerService.takesNoNewLabs(server)) {
            return new LabActionResult(false, tracker, server.getName() + " takes no new labs, so " + label
                    + " could not start again there. Allow new labs on it first.");
        }
        LabActionResult stopped = labService.stopLab(environment.getId(), currentUser.id(), tracker.getId(), null);
        if (!stopped.isSuccessful()) {
            return new LabActionResult(false, stopped.getLabTracker() != null ? stopped.getLabTracker() : tracker,
                    "Could not take " + label + " down: " + outputOf(stopped));
        }
        LabActionResult started = start(room, copy.target(), server.getId(), false);
        if (started.isSuccessful()) {
            auditService.record("LAB_REBUILT", "LAB_TRACKER", tracker.getId(), environment.getName(),
                    copy.team() != null ? copy.team().getId() : null, label + " on " + server.getName());
        } else {
            started.setOutput(label + " was taken down but did not start again on " + server.getName() + ": "
                    + outputOf(started) + ". Start it again from its row.");
        }
        events.publishEvent(new RoomActivityEvent(room.getId()));
        return started;
    }

    private static String label(Copy copy) {
        return copy.team() != null ? copy.team().getName() + "'s copy" : copy.solo() ? "The solo copy" : "The shared copy";
    }

    private static String outputOf(LabActionResult result) {
        return result.getOutput() == null || result.getOutput().isBlank() ? "no reason given" : result.getOutput().trim();
    }

    private LabTracker requireCopy(Room room, String target) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        return resolve(room, target).tracker()
                .orElseThrow(() -> new ResourceNotFoundException("That copy of " + room.getName() + " is not running"));
    }

    /** "shared" (the default for a shared environment), "solo", or "team:" and a team's id. */
    Copy resolve(Room room, String target) {
        Lab environment = room.getEnvironment();
        String key = target == null || target.isBlank() ? null : target.trim();
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            if (key != null && !SHARED.equals(key)) {
                throw new IllegalArgumentException(room.getName() + " runs one shared copy");
            }
            return new Copy(SHARED, null, false, labTrackerService.findSharedCopy(room.getId(), environment));
        }
        if (key == null) {
            throw new IllegalArgumentException("Pick a copy of " + room.getName() + ": a team's or the solo copy");
        }
        if (SOLO.equals(key)) {
            return new Copy(SOLO, null, true, labTrackerService.findSoloCopy(environment));
        }
        if (key.startsWith(TEAM)) {
            String teamId = key.substring(TEAM.length());
            Team team = teamRepository.findById(teamId)
                    .orElseThrow(() -> new ResourceNotFoundException("Team " + teamId + " not found"));
            if (!teamResolver.playsIn(room, team)) {
                throw new IllegalArgumentException(team.getName() + " is not a team in " + room.getName());
            }
            return new Copy(key, team, false, labTrackerService.findTeamCopy(environment, team));
        }
        throw new IllegalArgumentException("Unknown copy " + key);
    }

    private static Lab requireEnvironment(Room room) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            throw new IllegalArgumentException(room.getName() + " has no environment to run");
        }
        return room.getEnvironment();
    }

    private static List<Integer> vmIds(LabActionResult result) {
        LabTracker started = result != null ? result.getLabTracker() : null;
        return started != null && started.getVms() != null ? started.getVms().stream().map(vm -> vm.getVmid()).toList() : List.of();
    }

    /** The server an admin asked for, or null to let placement pick. */
    private RemoteServer requested(String remoteServerId) {
        return remoteServerId != null && !remoteServerId.isBlank() ? remoteServerService.findServerById(remoteServerId) : null;
    }

    private LabActionResult startElsewhere(Lab environment, Copy copy, LabTracker tracker, RemoteServer offline,
                                           String remoteServerId, boolean fresh) {
        String label = label(copy);
        RemoteServer requested = requested(remoteServerId);
        if (!fresh) {
            RemoteServer elsewhere = requested != null ? requested : availability.placement(environment).orElse(null);
            if (elsewhere == null || elsewhere.getId().equals(offline.getId())) {
                return nowhereElse(environment, label, offline, tracker);
            }
            return new LabActionResult(false, tracker, label + " is on " + offline.getName() + ", which is offline. Bring "
                    + offline.getName() + " back, or start a fresh copy on " + elsewhere.getName() + ".");
        }
        Placement placement = requested != null && requested.getId().equals(offline.getId()) ? null
                : availability.reserve(environment, requested);
        LabActionResult result = null;
        try {
            if (placement == null || placement.server() == null) {
                String why = placement != null ? placement.problem() : null;
                return why == null ? nowhereElse(environment, label, offline, tracker)
                        : new LabActionResult(false, tracker, label + " is on " + offline.getName()
                        + ", which is offline, and a fresh copy cannot start elsewhere. " + why);
            }
            result = labService.moveLab(tracker.getId(), placement.server(), true, true);
            return result;
        } finally {
            availability.release(placement, result != null && result.isSuccessful(), vmIds(result));
        }
    }

    private LabActionResult nowhereElse(Lab environment, String label, RemoteServer offline, LabTracker tracker) {
        return new LabActionResult(false, tracker, label + " is on " + offline.getName()
                + ", which is offline, and no other " + serverKind(environment) + " can run " + environment.getName()
                + ". Bring " + offline.getName() + " back, then start it again.");
    }

    /** The server a copy is deployed on: where it resumes. Null when it has nothing deployed. */
    static RemoteServer deployedOn(LabTracker tracker) {
        return tracker != null && tracker.getRemoteServer() != null && tracker.getLabStatus() != null
                && !NOT_DEPLOYED.contains(tracker.getLabStatus()) ? tracker.getRemoteServer() : null;
    }

    private static String serverKind(Lab environment) {
        return EnvironmentAvailabilityService.onProxmox(environment) ? "Proxmox node" : "Docker host";
    }
}
