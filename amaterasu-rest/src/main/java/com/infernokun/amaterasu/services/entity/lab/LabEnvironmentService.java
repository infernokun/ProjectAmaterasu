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
import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Credit;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Ticket;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView.WaitingPlayer;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Runs a lab's environment from the lab page. Admins and the lab's facilitators start and stop every
 * copy: the shared one, each team's, the solo copy players without a team share, and each player's own.
 * Players only see the copy they work in; in a per-player lab they start, pause, stop and rebuild their own.
 */
@Service
@RequiredArgsConstructor
public class LabEnvironmentService {
    public static final String SHARED = "shared";
    public static final String SOLO = "solo";
    public static final String TEAM = "team:";
    public static final String PLAYER = "player:";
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
    private final PlayerCopyLine line;

    /** One copy of a lab's environment: the shared one, a team's, the solo copy, or a player's own. */
    record Copy(String target, Team team, boolean solo, User player, Optional<LabTracker> tracker) {
        Copy(String target, Team team, boolean solo, Optional<LabTracker> tracker) {
            this(target, team, solo, null, tracker);
        }
    }

    /** A player copy's slot was given back without its status changing, such as a start that failed early. */
    public record PlayerSlotFreedEvent(String environmentId) {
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
            case PER_PLAYER -> viewer == null || viewer.getId() == null ? Optional.empty()
                    : labTrackerService.findPlayerCopy(environment, viewer.getId());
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
            case PER_PLAYER -> user == null || user.getId() == null ? Optional.empty() : Optional.of(PLAYER + user.getId());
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
        boolean perPlayer = mode == EnvironmentMode.PER_PLAYER;
        boolean out = perPlayer && viewer != null && viewer.getId() != null && currentUser.isOut(viewer, room);
        boolean ownCopy = perPlayer && published && viewer != null && viewer.getId() != null && !out;
        String note = null;
        if (!published) {
            note = environment.getName() + " is still a draft. Its authors publish it before it can start.";
        } else if (out) {
            note = "You were removed from this lab, so you cannot run a copy here.";
        } else if (ownCopy) {
            note = status == EnvironmentStatus.PAUSED && tracker != null ? tracker.getAutoPauseReason() : null;
        } else if (!canRun && status == EnvironmentStatus.PAUSED) {
            note = tracker != null && tracker.getAutoPauseReason() != null
                    ? tracker.getAutoPauseReason() + ". An admin resumes this environment." : PAUSED;
        } else if (!canRun && (status == EnvironmentStatus.NOT_RUNNING || status == EnvironmentStatus.FAILED)) {
            note = NOT_RUNNING;
        }
        Team team = teamResolver.teamOf(room, viewer);
        String copyLabel = mode == EnvironmentMode.SHARED ? "Shared copy" : perPlayer ? "Your copy"
                : team != null ? team.getName() + "'s copy" : "Solo copy";
        int running = mode == EnvironmentMode.SHARED ? (EnvironmentStatuses.isUp(tracker) ? 1 : 0)
                : perPlayer ? line.running(environment)
                : (int) labTrackerService.findByLabStarted(environment).stream()
                .filter(copy -> !copy.isShared() && !copy.isPlayerCopy() && EnvironmentStatuses.isUp(copy))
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
        Integer position = null;
        int waiting = 0;
        List<WaitingPlayer> waitingPlayers = List.of();
        if (perPlayer) {
            List<com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait> waits = line.line(room);
            waiting = waits.size();
            for (int i = 0; i < waits.size() && viewer != null; i++) {
                if (waits.get(i).getUserId().equals(viewer.getId())) {
                    position = i + 1;
                }
            }
            if (canRun && withCopies) {
                waitingPlayers = waits.stream().map(wait -> new WaitingPlayer(wait.getUserId(),
                        userRepository.findById(wait.getUserId()).map(User::getUsername).orElse("Removed player"),
                        wait.getJoinedAt())).toList();
            }
        }
        return new EnvironmentView(environment.getId(), environment.getName(), environment.getLabType(), mode,
                status, tracker != null ? tracker.getId() : null, tracker, copyLabel, canRun && published, note,
                running, copies, startsOn, cannotStart, servers, ownCopy, perPlayer ? room.playerCopyLimit() : null,
                position, waiting, waitingPlayers);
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
        if (room.effectiveMode() == EnvironmentMode.PER_PLAYER) {
            return labTrackerService.findPlayerCopies(environment).stream()
                    .map(tracker -> {
                        User player = userRepository.findById(tracker.getOwnerUserId()).orElse(null);
                        Copy copy = new Copy(PLAYER + tracker.getOwnerUserId(), null, false, player, Optional.of(tracker));
                        return view(copy, playerName(player), 1, placement);
                    })
                    .sorted(Comparator.comparing(EnvironmentCopy::label, String.CASE_INSENSITIVE_ORDER))
                    .toList();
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
        if (copy.player() != null) {
            return Optional.of(view(copy, playerName(copy.player()), 1, null));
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
                on != null ? on.getName() : null, online, on != null ? on.getName() : placement, freshOn,
                copy.player() != null ? copy.player().getId() : null);
    }

    private static String playerName(User player) {
        return player != null && player.getUsername() != null ? player.getUsername() : "Removed player";
    }

    public LabTracker withPending(LabTracker tracker) {
        String action = labActionGuard.actionFor(tracker.getId());
        // Admitted from the line, between the slot and the start itself
        tracker.setPendingAction(action == null && line.starting(tracker.getId()) ? LabActionGuard.STARTING : action);
        return tracker;
    }

    /**
     * Starts, or resumes, one copy. A first start creates it. A copy whose server is offline only starts
     * again with fresh: a new copy on another server, leaving the old VMs or containers where they are.
     */
    public LabActionResult start(Room room, String target, String remoteServerId, boolean fresh) {
        Lab environment = requireEnvironment(room);
        requireCanRunUnlessPerPlayer(room);
        Copy copy = resolve(room, target);
        if (copy.player() != null) {
            requireCanAct(room, copy, true);
            return startPlayerCopy(room, copy, remoteServerId, fresh);
        }
        return run(room, environment, copy, copy.tracker().orElse(null), remoteServerId, fresh, currentUser.id(), true, null);
    }

    /**
     * A player copy takes a slot first. With none free, the player's own start puts them in line and their copy
     * starts once one frees up; a start by staff for someone else is refused instead.
     */
    private LabActionResult startPlayerCopy(Room room, Copy copy, String remoteServerId, boolean fresh) {
        boolean own = copy.player().getId().equals(currentUser.id());
        Ticket ticket = line.admit(room, copy.player().getId(), own);
        String label = own ? "Your copy" : label(copy);
        switch (ticket.outcome()) {
            case BUSY -> {
                return new LabActionResult(false, ticket.tracker(), label + " is already starting or busy with another action");
            }
            case RUNNING -> {
                return new LabActionResult(true, ticket.tracker(), label + " is already running");
            }
            case FULL -> {
                return new LabActionResult(false, ticket.tracker(), "All " + ticket.limit() + " copies of " + room.getName()
                        + " are in use. Pause one, or raise the lab's limit.");
            }
            case WAITING -> {
                events.publishEvent(new RoomActivityEvent(room.getId()));
                return new LabActionResult(true, ticket.tracker(), "All " + ticket.limit() + " copies are in use. You are "
                        + ordinal(ticket.position()) + " in line; your copy starts when one frees up.");
            }
            default -> {
                return launchAdmitted(room, copy, ticket.tracker(), remoteServerId, fresh, currentUser.id(), true);
            }
        }
    }

    /**
     * Starts the copy of a player admitted from the line. No request is behind it, so no caller is checked; the
     * player is recorded as who started it.
     */
    public LabActionResult startFromLine(Room room, Ticket ticket) {
        LabTracker tracker = ticket.tracker();
        User player = userRepository.findById(tracker.getOwnerUserId()).orElse(null);
        Copy copy = new Copy(PLAYER + tracker.getOwnerUserId(), null, false, player, Optional.of(tracker));
        return launchAdmitted(room, copy, tracker, null, false, tracker.getOwnerUserId(), false);
    }

    /** Runs an admitted start and gives the slot back after it, to the next in line when it failed. */
    private LabActionResult launchAdmitted(Room room, Copy copy, LabTracker tracker, String remoteServerId, boolean fresh,
                                           String actorId, boolean checked) {
        LabActionResult result = null;
        try {
            result = run(room, room.getEnvironment(), copy, tracker, remoteServerId, fresh, actorId, checked, null);
            return result;
        } finally {
            line.release(tracker.getId());
            if (result == null || !result.isSuccessful()) {
                events.publishEvent(new PlayerSlotFreedEvent(room.getEnvironment().getId()));
            }
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
    }

    /** Takes the player, or with a target and staff rights anyone, out of the lab's waiting line. */
    public LabActionResult leaveLine(Room room, String target) {
        requireEnvironment(room);
        if (room.effectiveMode() != EnvironmentMode.PER_PLAYER) {
            throw new IllegalArgumentException(room.getName() + " has no waiting line");
        }
        Copy copy = resolve(room, target);
        if (!copy.player().getId().equals(currentUser.id())) {
            currentUser.requireCanRun(room);
        }
        boolean left = line.leave(room, copy.player().getId());
        if (left) {
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
        return new LabActionResult(true, copy.tracker().orElse(null), left ? "Left the line" : "Not in line");
    }

    static String ordinal(int n) {
        int tens = n % 100;
        String suffix = tens >= 11 && tens <= 13 ? "th" : switch (n % 10) {
            case 1 -> "st";
            case 2 -> "nd";
            case 3 -> "rd";
            default -> "th";
        };
        return n + suffix;
    }

    private LabActionResult run(Room room, Lab environment, Copy copy, LabTracker tracker, String remoteServerId,
                                boolean fresh, String actorId, boolean checked, Credit credit) {
        RemoteServer stranded = deployedOn(tracker);
        if (stranded != null && !EnvironmentAvailabilityService.online(stranded)) {
            return startElsewhere(environment, copy, tracker, stranded, remoteServerId, fresh);
        }
        // A deployed copy resumes where it is; a new one gets a server with room, held until the start is done
        RemoteServer deployed = deployedOn(tracker);
        Placement placement = deployed != null ? null : availability.reserve(environment, requested(remoteServerId), credit);
        RemoteServer server = deployed != null ? deployed : placement.server();
        if (server == null) {
            String why = placement.problem();
            return new LabActionResult(false, tracker, why != null ? why : "No " + serverKind(environment)
                    + " is online and taking new labs for " + environment.getName() + ". Check the servers.");
        }
        LabActionResult result = null;
        try {
            result = startOn(environment, copy, tracker, room, server, actorId, checked);
            return result;
        } finally {
            availability.release(placement, result != null && result.isSuccessful(), vmIds(result));
        }
    }

    private LabActionResult startOn(Lab environment, Copy copy, LabTracker tracker, Room room, RemoteServer server,
                                    String actorId, boolean checked) {
        if (tracker == null) {
            tracker = labTrackerService.createLabTracker(LabTracker.builder()
                    .labStarted(environment)
                    .labOwner(copy.team())
                    .roomId(SHARED.equals(copy.target()) ? room.getId() : null)
                    .solo(copy.solo() ? Boolean.TRUE : null)
                    .ownerUserId(copy.player() != null ? copy.player().getId() : null)
                    .labStatus(LabStatus.NONE)
                    .build());
        }
        return checked ? labService.startLab(environment.getId(), actorId, tracker.getId(), server)
                : labService.startLab(environment.getId(), actorId, tracker.getId(), server, false);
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
        requireCanRunUnlessPerPlayer(room);
        Copy copy = resolve(room, target);
        requireCanAct(room, copy, true);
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
        if (copy.player() == null) {
            return rebuildOn(room, environment, copy, tracker, server, label);
        }
        // A player copy keeps its slot through the rebuild; a paused one needs a free slot first
        if (EnvironmentStatuses.isUp(tracker)) {
            line.hold(tracker);
        } else {
            Ticket ticket = line.admit(room, copy.player().getId(), false);
            if (ticket.outcome() != PlayerCopyLine.Outcome.ADMITTED) {
                return new LabActionResult(false, tracker, ticket.outcome() == PlayerCopyLine.Outcome.BUSY
                        ? "Another action is already running for this copy"
                        : "All " + ticket.limit() + " copies of " + room.getName() + " are in use, so " + label
                        + " cannot start again now. Try again when one frees up.");
            }
        }
        LabActionResult result = null;
        try {
            result = rebuildOn(room, environment, copy, tracker, server, label);
            return result;
        } finally {
            line.release(tracker.getId());
            if (result == null || !result.isSuccessful()) {
                events.publishEvent(new PlayerSlotFreedEvent(environment.getId()));
            }
        }
    }

    private LabActionResult rebuildOn(Room room, Lab environment, Copy copy, LabTracker tracker, RemoteServer server,
                                      String label) {
        // The server's numbers still count this copy until they are read again; its restart gets that back
        Credit credit = availability.credit(environment, server, tracker);
        String noRoom = availability.whyNoRoom(environment, server, credit);
        if (noRoom != null) {
            return new LabActionResult(false, tracker, label + " was left as it was: " + noRoom);
        }
        LabActionResult stopped = labService.stopLab(environment.getId(), currentUser.id(), tracker.getId(), null);
        if (!stopped.isSuccessful()) {
            return new LabActionResult(false, stopped.getLabTracker() != null ? stopped.getLabTracker() : tracker,
                    "Could not take " + label + " down: " + outputOf(stopped));
        }
        availability.tornDown(credit);
        Copy again = resolve(room, copy.target());
        LabActionResult started = run(room, environment, again, again.tracker().orElse(null), server.getId(), false,
                currentUser.id(), true, credit);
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
        if (copy.player() != null) {
            return playerName(copy.player()) + "'s copy";
        }
        return copy.team() != null ? copy.team().getName() + "'s copy" : copy.solo() ? "The solo copy" : "The shared copy";
    }

    private static String outputOf(LabActionResult result) {
        return result.getOutput() == null || result.getOutput().isBlank() ? "no reason given" : result.getOutput().trim();
    }

    private LabTracker requireCopy(Room room, String target) {
        requireEnvironment(room);
        requireCanRunUnlessPerPlayer(room);
        Copy copy = resolve(room, target);
        requireCanAct(room, copy, false);
        return copy.tracker()
                .orElseThrow(() -> new ResourceNotFoundException("That copy of " + room.getName() + " is not running"));
    }

    /** Outside per-player labs, only those who run the lab act on its copies. */
    private void requireCanRunUnlessPerPlayer(Room room) {
        if (room.effectiveMode() != EnvironmentMode.PER_PLAYER) {
            currentUser.requireCanRun(room);
        }
    }

    /**
     * Those who run the lab act on every copy. In a per-player lab a player acts on their own copy only, unless they
     * were removed or banned; a start also needs the lab open.
     */
    void requireCanAct(Room room, Copy copy, boolean starting) {
        // Other labs already required canRun
        if (room.effectiveMode() != EnvironmentMode.PER_PLAYER || currentUser.canRun(room)) {
            return;
        }
        if (copy.player() == null || !copy.player().getId().equals(currentUser.id())) {
            throw new AccessDeniedException("You can only run your own copy of " + room.getName());
        }
        currentUser.requireCanSee(room);
        if (currentUser.isOut(copy.player(), room)) {
            throw new AccessDeniedException("You were removed from " + room.getName() + ", so you cannot run a copy there");
        }
        if (starting && room.phaseAt(Instant.now()) != LabPhase.OPEN) {
            throw new IllegalStateException(room.getName() + " is not open, so copies do not start now");
        }
    }

    /**
     * "shared" (the default for a shared environment), "solo", "team:" and a team's id, or "player:" and a user's id
     * (the caller's own copy by default in a per-player lab).
     */
    Copy resolve(Room room, String target) {
        Lab environment = room.getEnvironment();
        String key = target == null || target.isBlank() ? null : target.trim();
        if (room.effectiveMode() == EnvironmentMode.PER_PLAYER) {
            if (key != null && !key.startsWith(PLAYER)) {
                throw new IllegalArgumentException(room.getName() + " gives each player their own copy");
            }
            String userId = key == null ? currentUser.id() : key.substring(PLAYER.length());
            User player = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("Player " + userId + " not found"));
            return new Copy(PLAYER + userId, null, false, player, labTrackerService.findPlayerCopy(environment, userId));
        }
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
