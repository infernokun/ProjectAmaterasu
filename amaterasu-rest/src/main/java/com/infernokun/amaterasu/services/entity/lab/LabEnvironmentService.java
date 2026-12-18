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
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Credit;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Ticket;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView.WaitingCopy;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabRunView;
import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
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
 * Runs a lab's environment. Admins and the lab's facilitators start, pause, stop and rebuild every copy: the shared
 * one, each team's and each player's own. Players never do: once staff start the lab, a player who joins it gets the
 * copy they work in brought up (their team's, or their own without a team, through the lab's running limit and
 * waiting line; or the shared copy), and they may only leave the line.
 */
@Service
@RequiredArgsConstructor
public class LabEnvironmentService {
    public static final String SHARED = "shared";
    public static final String SOLO = "solo";
    public static final String TEAM = "team:";
    public static final String PLAYER = "player:";
    /** An author's test copy, for staff: "test:" and the author's id. */
    public static final String TEST = "test:";
    static final String WAITING = "Waiting for your instructor to start this lab.";
    static final String LAB_PAUSED = "Your instructor paused this lab.";
    static final String COPY_FAILED = "Your copy could not start. Your instructor can start it again.";
    static final String NO_ROOM = "The lab's servers have no room for your copy right now.";
    public static final String JOINED = "LAB_JOINED";
    private static final Set<LabStatus> NOT_DEPLOYED = Set.of(LabStatus.STOPPED, LabStatus.DELETED, LabStatus.NONE);
    private static final Comparator<LabTracker> NEWEST = Comparator.comparing(LabTracker::getUpdatedAt,
            Comparator.nullsFirst(Comparator.naturalOrder()));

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
    private final CopyLaunches launches;
    private final LabSessionService sessions;
    private final SecurityOnionDatasets securityOnion;
    private final RoomRepository roomRepository;
    private final LabRunJobs jobs;

    /** One copy of a lab's environment: the shared one, a team's, the old solo copy, or a player's own. */
    record Copy(String target, Team team, boolean solo, User player, Optional<LabTracker> tracker) {
        Copy(String target, Team team, boolean solo, Optional<LabTracker> tracker) {
            this(target, team, solo, null, tracker);
        }

        Owner owner() {
            if (team != null) {
                return Owner.team(team);
            }
            return target.startsWith(PLAYER) ? Owner.player(target.substring(PLAYER.length())) : Owner.shared();
        }

        boolean owned() {
            return team != null || target.startsWith(PLAYER);
        }
    }

    /** A team or player copy's slot was given back without its status changing, such as a start that failed early. */
    public record PlayerSlotFreedEvent(String environmentId) {
    }

    /** Whose copy the user works in: the shared one, their team's, or their own without a team. */
    public Optional<Owner> ownerFor(Room room, User user) {
        EnvironmentMode mode = room.effectiveMode();
        if (mode == EnvironmentMode.NONE) {
            return Optional.empty();
        }
        if (mode == EnvironmentMode.SHARED) {
            return Optional.of(Owner.shared());
        }
        Team team = teamResolver.teamOf(room, user);
        if (team != null) {
            return Optional.of(Owner.team(team));
        }
        return user == null || user.getId() == null ? Optional.empty() : Optional.of(Owner.player(user.getId()));
    }

    /** The copy the viewer works in: the lab's shared one, their team's, or their own. */
    public Optional<LabTracker> copyFor(Room room, User viewer) {
        return ownerFor(room, viewer).flatMap(owner -> line.find(room, owner));
    }

    /** The target of the copy the user works in ("shared", "team:" or "player:" and an id); empty without one. */
    public Optional<String> copyTargetFor(Room room, User user) {
        return ownerFor(room, user).map(Owner::target);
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
        Optional<Owner> owner = ownerFor(room, viewer);
        boolean joined = !canRun && sessions.joined(room, viewer);
        // A player sees their copy only once they joined this session
        LabTracker tracker = canRun || joined ? owner.flatMap(o -> line.find(room, o)).map(this::withPending).orElse(null) : null;
        EnvironmentStatus status = EnvironmentStatuses.of(tracker);
        boolean published = LabService.isPublished(environment);
        boolean owned = mode.ownsCopies();
        boolean out = viewer != null && viewer.getId() != null && !canRun && currentUser.isOut(viewer, room);
        LabRunState state = room.runState();
        String note = null;
        if (!published) {
            note = canRun ? environment.getName() + " is still a draft. Its authors publish it before it can start."
                    : "This lab isn't ready yet.";
        } else if (out) {
            note = "You were removed from this lab, so you cannot use its copies.";
        } else if (!canRun) {
            note = playerNote(state, status, tracker);
        }
        Team team = owned ? teamResolver.teamOf(room, viewer) : null;
        String copyLabel = !owned ? "Shared copy" : team != null ? team.getName() + "'s copy" : "Your copy";
        int running = !owned ? (EnvironmentStatuses.isUp(tracker) ? 1 : 0) : line.running(environment);
        // Where copies are and where a new one would start, for those who start them
        String startsOn = null;
        String cannotStart = null;
        List<ServerAvailability> servers = List.of();
        EnvironmentAvailabilityService.Estimate capacity = null;
        if (canRun && published && withCopies) {
            // One look at placement gives both where a copy would start and why none can
            Placement preview = availability.preview(environment);
            startsOn = preview.server() != null ? preview.server().getName() : null;
            cannotStart = startsOn == null ? preview.problem() : null;
            servers = availability.forEnvironment(environment);
            capacity = availability.estimate(environment);
        }
        List<EnvironmentCopy> copies = canRun && withCopies ? copies(room, startsOn) : List.of();
        Integer position = null;
        int waiting = 0;
        List<WaitingCopy> waitingCopies = List.of();
        if (owned) {
            List<PlayerCopyWait> waits = line.line(room);
            waiting = waits.size();
            String mine = owner.map(Owner::target).orElse(null);
            for (int i = 0; i < waits.size() && mine != null; i++) {
                if (mine.equals(PlayerCopyLine.targetOf(waits.get(i)))) {
                    position = i + 1;
                }
            }
            if (canRun && withCopies) {
                waitingCopies = waits.stream().map(this::waitingCopy).toList();
            }
        }
        LabRunView run = canRun && withCopies ? runView(room) : null;
        List<EnvironmentCopy> testCopies = canRun && withCopies ? testCopies(room) : List.of();
        return new EnvironmentView(environment.getId(), environment.getName(), environment.getLabType(), mode,
                status, tracker != null ? tracker.getId() : null, tracker, copyLabel, canRun && published, note,
                running, copies, startsOn, cannotStart, servers, owned, owned ? room.playerCopyLimit() : null,
                position, waiting, waitingCopies, state, room.getLabStartedAt(), run, joined, capacity, testCopies);
    }

    /** Authors' test copies of the lab that are deployed, apart from the players' copies and never counted with them. */
    public List<EnvironmentCopy> testCopies(Room room) {
        List<LabTracker> deployed = testTrackers(room);
        Map<String, User> authors = new java.util.HashMap<>();
        userRepository.findAllById(deployed.stream().map(LabTracker::getTesterUserId).distinct().toList())
                .forEach(user -> authors.put(user.getId(), user));
        return deployed.stream()
                .map(tracker -> new Copy(TEST + tracker.getTesterUserId(), null, false, authors.get(tracker.getTesterUserId()),
                        Optional.of(tracker)))
                .map(copy -> view(copy, testLabel(copy.player()), 1, null))
                .sorted(Comparator.comparing(EnvironmentCopy::label, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /** The trackers of the lab's test copies that are deployed. */
    public List<LabTracker> testTrackers(Room room) {
        return labTrackerService.findTestCopies(room.getId()).stream().filter(tracker -> deployedOn(tracker) != null).toList();
    }

    public static String testLabel(User author) {
        return "Test copy · " + (author != null && author.getUsername() != null ? author.getUsername() : "Removed author");
    }

    /** What a player waits for, or why their copy is not up; null when nothing needs saying. */
    private static String playerNote(LabRunState state, EnvironmentStatus status, LabTracker tracker) {
        if (state == LabRunState.STOPPED) {
            return WAITING;
        }
        if (state == LabRunState.PAUSED) {
            return LAB_PAUSED;
        }
        if (status == EnvironmentStatus.FAILED) {
            return COPY_FAILED;
        }
        if (status == EnvironmentStatus.PAUSED && tracker != null && tracker.getAutoPauseReason() != null) {
            return tracker.getAutoPauseReason() + ". Resume your copy to carry on.";
        }
        return null;
    }

    private WaitingCopy waitingCopy(PlayerCopyWait wait) {
        String target = PlayerCopyLine.targetOf(wait);
        if (target.startsWith(TEAM)) {
            String teamId = target.substring(TEAM.length());
            String name = teamRepository.findById(teamId).map(Team::getName).orElse("Removed team");
            return new WaitingCopy(target, name, wait.getUserId(), teamId, wait.getJoinedAt());
        }
        String userId = target.substring(PLAYER.length());
        return new WaitingCopy(target, userRepository.findById(userId).map(User::getUsername).orElse("Removed player"),
                userId, null, wait.getJoinedAt());
    }

    /** The lab's run for those who run it: state, schedule, what a pause does and the open session. */
    public LabRunView runView(Room room) {
        String busy = jobs.current(room.getId()).map(Enum::name).orElse(null);
        LabRunView.Session session = sessions.current(room.getId())
                .map(open -> new LabRunView.Session(open.getId(), open.getNumber() == null ? 0 : open.getNumber(),
                        open.getStartedAt(), open.getStartedBy(), sessions.joinedCount(open)))
                .orElse(null);
        return new LabRunView(room.runState(), room.getLabStateAt(), room.getLabStateBy(), room.runsOnSchedule(),
                room.getOpensAt(), room.getClosesAt(), room.pausesAnswers(), session, securityOnion.status(room),
                busy, busy);
    }

    /** Every copy of the lab's environment: the shared one, or each team's in the lab and each player's own. */
    public List<EnvironmentCopy> copies(Room room) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            return List.of();
        }
        return copies(room, availability.placement(room.getEnvironment()).map(RemoteServer::getName).orElse(null));
    }

    private List<EnvironmentCopy> copies(Room room, String placement) {
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            Copy shared = resolve(room, SHARED);
            return List.of(view(shared, "Shared copy", userRepository.count(), placement));
        }
        Map<String, Long> members = teamResolver.memberCounts(room);
        List<EnvironmentCopy> views = new ArrayList<>();
        for (Copy copy : roomCopies(room)) {
            if (copy.team() != null) {
                views.add(view(copy, copy.team().getName(), members.getOrDefault(copy.team().getId(), 0L), placement));
            } else if (copy.player() != null || copy.target().startsWith(PLAYER)) {
                views.add(view(copy, playerName(copy.player()), 1, placement));
            } else {
                views.add(view(copy, "Old solo copy", 0, placement));
            }
        }
        return views;
    }

    /**
     * The lab's copies, nothing asked of any server: the shared one; or every team's in the lab (made or not), every
     * player's own that exists, and an old solo copy still deployed.
     */
    List<Copy> roomCopies(Room room) {
        Lab environment = room.getEnvironment();
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            return List.of();
        }
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            return List.of(resolve(room, SHARED));
        }
        List<Copy> copies = new ArrayList<>();
        // Every team's copy in one read, the newest per team as findTeamCopy picks it
        Map<String, LabTracker> teamCopies = new java.util.HashMap<>();
        for (LabTracker tracker : labTrackerService.findTeamCopies(environment)) {
            teamCopies.merge(tracker.getLabOwner().getId(), tracker, (a, b) -> NEWEST.compare(a, b) >= 0 ? a : b);
        }
        for (Team team : teamResolver.teamsIn(room)) {
            copies.add(new Copy(TEAM + team.getId(), team, false, Optional.ofNullable(teamCopies.get(team.getId()))));
        }
        List<LabTracker> playerCopies = labTrackerService.findPlayerCopies(environment);
        Map<String, User> players = new java.util.HashMap<>();
        userRepository.findAllById(playerCopies.stream().map(LabTracker::getOwnerUserId).distinct().toList())
                .forEach(user -> players.put(user.getId(), user));
        playerCopies.stream()
                .map(tracker -> new Copy(PLAYER + tracker.getOwnerUserId(), null, false,
                        players.get(tracker.getOwnerUserId()), Optional.of(tracker)))
                .sorted(Comparator.comparing(copy -> playerName(copy.player()), String.CASE_INSENSITIVE_ORDER))
                .forEach(copies::add);
        labTrackerService.findSoloCopy(environment).filter(tracker -> deployedOn(tracker) != null)
                .ifPresent(tracker -> copies.add(new Copy(SOLO, null, true, Optional.of(tracker))));
        return copies;
    }

    /** The trackers of the lab's copies that exist. */
    public List<LabTracker> trackers(Room room) {
        return roomCopies(room).stream().map(Copy::tracker).flatMap(Optional::stream).toList();
    }

    /**
     * One copy as its row shows it, labelled "Shared copy", the team's or the player's name. Placement is not
     * asked for, so no server is called.
     */
    public Optional<EnvironmentCopy> copy(Room room, String target) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            return Optional.empty();
        }
        Copy copy = resolve(room, target);
        if (copy.target().startsWith(TEST)) {
            return Optional.of(view(copy, testLabel(copy.player()), 1, null));
        }
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            return Optional.of(view(copy, "Shared copy", userRepository.count(), null));
        }
        if (copy.player() != null) {
            return Optional.of(view(copy, playerName(copy.player()), 1, null));
        }
        if (copy.team() == null) {
            return Optional.of(view(copy, "Old solo copy", 0, null));
        }
        long members = teamResolver.memberCounts(room).getOrDefault(copy.team().getId(), 0L);
        return Optional.of(view(copy, copy.team().getName(), members, null));
    }

    private EnvironmentCopy view(Copy copy, String label, long members, String placement) {
        LabTracker tracker = copy.tracker().map(this::withPending).orElse(null);
        RemoteServer on = deployedOn(tracker);
        boolean online = on != null && EnvironmentAvailabilityService.online(on);
        String freshOn = on != null && !online && placement != null && !placement.equals(on.getName()) ? placement : null;
        String userId = copy.player() != null ? copy.player().getId()
                : copy.target().startsWith(PLAYER) ? copy.target().substring(PLAYER.length())
                : copy.target().startsWith(TEST) ? copy.target().substring(TEST.length()) : null;
        return new EnvironmentCopy(copy.target(), label, copy.team() != null ? copy.team().getId() : null, copy.solo(),
                (int) members, EnvironmentStatuses.of(tracker), tracker != null ? tracker.getId() : null, tracker,
                on != null ? on.getName() : null, online, on != null ? on.getName() : placement, freshOn, userId);
    }

    private static String playerName(User player) {
        return player != null && player.getUsername() != null ? player.getUsername() : "Removed player";
    }

    public LabTracker withPending(LabTracker tracker) {
        String action = labActionGuard.actionFor(tracker.getId());
        // Admitted, between the slot and the start itself
        tracker.setPendingAction(action == null && line.starting(tracker.getId()) ? LabActionGuard.STARTING : action);
        return tracker;
    }

    // --- Joining -----------------------------------------------------------------------------------------------------

    /**
     * The caller joins the running lab: they are added to its session and the copy they work in comes up (their
     * team's, their own, or the shared one), through the running limit and line for team and player copies; a paused
     * one resumes. Joining again resumes it the same way. A stopped or paused lab is refused, and so are removed and
     * banned players.
     */
    public LabActionResult join(Room room) {
        if (room.effectiveMode() == EnvironmentMode.NONE) {
            return new LabActionResult(true, null, room.getName() + " has no environment");
        }
        currentUser.requireCanSee(room);
        User user = currentUser.user();
        if (currentUser.isOut(user, room)) {
            throw new AccessDeniedException("You were removed from " + room.getName() + ", so you cannot join it");
        }
        if (room.runState() != LabRunState.RUNNING) {
            return new LabActionResult(false, null, room.runState() == LabRunState.PAUSED ? LAB_PAUSED : WAITING);
        }
        if (!LabService.isPublished(room.getEnvironment()) || !user.isEnabled()) {
            return new LabActionResult(false, null, "This lab's environment cannot start now");
        }
        Team team = room.effectiveMode().ownsCopies() ? teamResolver.teamOf(room, user) : null;
        LabSessionService.Joined joined = sessions.joinOpen(room, user, team);
        if (joined == LabSessionService.Joined.CLOSED) {
            return new LabActionResult(false, null, WAITING);
        }
        if (joined == LabSessionService.Joined.ADDED) {
            auditService.record(JOINED, "ROOM", room.getId(), room.getName(), team != null ? team.getId() : null, null);
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
        return bringUp(room, user);
    }

    /** Brings up the copy a player who joined works in, with no request behind it; the start runs in the background. */
    public LabActionResult bringUp(Room room, User user) {
        LabTracker current = copyFor(room, user).orElse(null);
        if (room.runState() != LabRunState.RUNNING) {
            return new LabActionResult(true, current, room.runState() == LabRunState.PAUSED ? LAB_PAUSED : WAITING);
        }
        if (!LabService.isPublished(room.getEnvironment()) || !user.isEnabled()) {
            return new LabActionResult(false, current, "This lab's environment cannot start now");
        }
        Owner owner = ownerFor(room, user).orElseThrow(() -> new IllegalArgumentException("No copy to bring up"));
        // A failed copy waits for staff, so every page load does not try it again
        if (current != null && current.getLabStatus() == LabStatus.FAILED && deployedOn(current) != null) {
            return new LabActionResult(false, current, COPY_FAILED);
        }
        // The session this start is for: one ended before it runs does not start it
        String sessionId = owner.isShared() ? null : sessionOf(room);
        Ticket ticket = line.admit(room, owner, user.getId(), !owner.isShared());
        return switch (ticket.outcome()) {
            case RUNNING -> new LabActionResult(true, ticket.tracker(), "Your copy is running");
            case BUSY -> new LabActionResult(true, ticket.tracker(), "Your copy is starting");
            case WAITING, FULL -> {
                events.publishEvent(new RoomActivityEvent(room.getId()));
                yield new LabActionResult(true, ticket.tracker(), atCap(ticket)
                        ? "All " + ticket.limit() + " copies are in use. You are " + ordinal(ticket.position())
                        + " in line; your copy starts when one frees up."
                        : NO_ROOM + " You are " + ordinal(ticket.position()) + " in line; your copy starts when room frees up.");
            }
            case ADMITTED -> {
                try {
                    launches.run(room.getEnvironmentId(), serverOf(ticket),
                            () -> launchAdmitted(room, owner, ticket, null, user.getId(), false, sessionId));
                } catch (RuntimeException e) {
                    line.abandon(ticket);
                    throw e;
                }
                yield new LabActionResult(true, ticket.tracker(), "Your copy is starting");
            }
        };
    }

    /** The copy waits for the lab's cap on copies, not for room on the servers. */
    static boolean atCap(Ticket ticket) {
        return !ticket.noRoom() && ticket.limit() != null && ticket.running() >= ticket.limit();
    }

    /** What bringing one copy up came to. */
    public enum Ensured { READY, STARTED, WAITING, BUSY, FAILED }

    public record EnsureResult(Ensured outcome, String message) {
    }

    /**
     * Brings one copy up and waits for it, such as the shared copy when the lab starts: through the limit and line for
     * team and player copies; a failed one is tried again. {@code actorId} is recorded as who started it.
     */
    public EnsureResult ensure(Room room, Owner owner, String actorId) {
        Ticket ticket = line.admit(room, owner, owner.playerId(), !owner.isShared());
        return switch (ticket.outcome()) {
            case RUNNING -> new EnsureResult(Ensured.READY, null);
            case BUSY -> new EnsureResult(Ensured.BUSY, null);
            case WAITING, FULL -> new EnsureResult(Ensured.WAITING, null);
            case ADMITTED -> {
                LabActionResult result = launchAdmitted(room, owner, ticket, null, actorId, false, null);
                yield result.isSuccessful() ? new EnsureResult(Ensured.STARTED, null)
                        : new EnsureResult(Ensured.FAILED, label(copyOf(room, owner, ticket.tracker())) + ": " + outputOf(result));
            }
        };
    }

    private Copy copyOf(Room room, Owner owner, LabTracker tracker) {
        User player = owner.playerId() == null ? null : userRepository.findById(owner.playerId()).orElse(null);
        return new Copy(owner.target(), owner.team(), false, player, Optional.ofNullable(tracker));
    }

    // --- Staff actions -----------------------------------------------------------------------------------------------

    /**
     * Starts, or resumes, one copy. A first start creates it. A copy whose server is offline only starts
     * again with fresh: a new copy on another server, leaving the old VMs or containers where they are.
     */
    public LabActionResult start(Room room, String target, String remoteServerId, boolean fresh) {
        Lab environment = requireEnvironment(room);
        currentUser.requireCanRun(room);
        requireNotTest(target, "started");
        Copy copy = resolve(room, target);
        LabTracker tracker = copy.tracker().orElse(null);
        RemoteServer stranded = deployedOn(tracker);
        if (!fresh && (stranded == null || EnvironmentAvailabilityService.online(stranded))) {
            if (copy.owned()) {
                return startOwned(room, copy, remoteServerId);
            }
            if (SHARED.equals(copy.target())) {
                return startSharedCopy(room, copy, remoteServerId);
            }
        }
        return run(room, environment, copy, tracker, remoteServerId, fresh, currentUser.id(), true, null, null);
    }

    /** The shared copy is admitted like the lab's own start of it, so the two never make two shared copies. */
    private LabActionResult startSharedCopy(Room room, Copy copy, String remoteServerId) {
        Ticket ticket = line.admit(room, Owner.shared(), null, false);
        String label = label(copy);
        return switch (ticket.outcome()) {
            case BUSY -> new LabActionResult(false, ticket.tracker(), label + " is already starting or busy with another action");
            case RUNNING -> new LabActionResult(true, ticket.tracker(), label + " is already running");
            case FULL, WAITING -> new LabActionResult(false, ticket.tracker(), label + " cannot start now");
            case ADMITTED -> launchAdmitted(room, Owner.shared(), ticket, remoteServerId, currentUser.id(), true, null);
        };
    }

    /** A team or player copy takes a slot first; with none free, a start by staff is refused. */
    private LabActionResult startOwned(Room room, Copy copy, String remoteServerId) {
        Ticket ticket = line.admit(room, copy.owner(), null, false);
        String label = label(copy);
        return switch (ticket.outcome()) {
            case BUSY -> new LabActionResult(false, ticket.tracker(), label + " is already starting or busy with another action");
            case RUNNING -> new LabActionResult(true, ticket.tracker(), label + " is already running");
            case FULL, WAITING -> new LabActionResult(false, ticket.tracker(), "All " + ticket.limit() + " copies of "
                    + room.getName() + " are in use. Pause one, or raise the lab's limit.");
            case ADMITTED -> launchAdmitted(room, copy.owner(), ticket, remoteServerId, currentUser.id(), true, null);
        };
    }

    /**
     * Starts the copy admitted from the line. No request is behind it, so no caller is checked; the player who
     * queued it is recorded as who started it.
     */
    public LabActionResult startFromLine(Room room, PlayerCopyLine.Admitted admitted, String sessionId) {
        return launchAdmitted(room, admitted.owner(), admitted.ticket(), null,
                admitted.queuedBy() != null ? admitted.queuedBy() : AuditService.SYSTEM, false, sessionId);
    }

    /** The id of the lab's open session, or null. */
    public String sessionOf(Room room) {
        return sessions.current(room.getId()).map(com.infernokun.amaterasu.models.entities.lab.LabSession::getId).orElse(null);
    }

    /** Where an admitted copy will start, when known already: the server held for it, or the one it is on. */
    public static String serverOf(Ticket ticket) {
        RemoteServer server = ticket.placement() != null && ticket.placement().server() != null
                ? ticket.placement().server() : deployedOn(ticket.tracker());
        return server != null ? server.getId() : null;
    }

    /**
     * Runs an admitted start and gives the slot, and any memory held for it, back after it; to the next in line when it
     * failed. Starts the lab's run asked for ({@code checked} false: an arrival, the line, the shared copy at Start)
     * only go ahead while the lab runs and, given a {@code sessionId}, in that session; a copy that came up after the
     * lab was paused or stopped goes the same way. A staff start ({@code checked}) may run in a stopped lab, and is
     * paused or stopped once up only when the lab was paused or stopped while it started.
     */
    private LabActionResult launchAdmitted(Room room, Owner owner, Ticket ticket, String remoteServerId, String actorId,
                                           boolean checked, String sessionId) {
        LabTracker tracker = ticket.tracker();
        Placement held = ticket.placement();
        LabActionResult result = null;
        try {
            Copy copy = copyOf(room, owner, tracker);
            Instant stateAt = checked ? roomRepository.findById(room.getId()).map(Room::getLabStateAt).orElse(null) : null;
            LabRunState state = checked ? LabRunState.RUNNING : runState(room);
            if (state != LabRunState.RUNNING) {
                result = new LabActionResult(false, tracker, state == LabRunState.PAUSED ? LAB_PAUSED : WAITING);
                return result;
            }
            if (sessionId != null && !sessionId.equals(sessionOf(room))) {
                // Joined a session that has ended; the player joins the new one afresh
                result = new LabActionResult(false, tracker, WAITING);
                return result;
            }
            line.startBegins(room, owner.target(), held);
            Placement placement = held;
            held = null;
            result = run(room, room.getEnvironment(), copy, tracker, remoteServerId, false, actorId, checked, null, placement);
            if (result.isSuccessful() && (!checked || labChanged(room, stateAt))) {
                result = settle(room, tracker, result, owner, sessionId);
            }
            return result;
        } catch (RuntimeException e) {
            result = new LabActionResult(false, tracker, e.getMessage());
            return result;
        } finally {
            availability.release(held, false, null);
            line.release(tracker.getId());
            if (!owner.isShared() && (result == null || !result.isSuccessful())) {
                events.publishEvent(new PlayerSlotFreedEvent(room.getEnvironment().getId()));
            }
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
    }

    /** The lab's state now, read again: it may have changed while a start waited or ran. */
    private LabRunState runState(Room room) {
        return roomRepository.findById(room.getId()).map(Room::runState).orElse(LabRunState.STOPPED);
    }

    private boolean labChanged(Room room, Instant stateAt) {
        return !java.util.Objects.equals(stateAt, roomRepository.findById(room.getId()).map(Room::getLabStateAt).orElse(null));
    }

    /**
     * A copy that came up after its lab was paused or stopped is paused or stopped too: Pause and Stop only reach the
     * copies the database showed when they ran, which a start in progress had not reached yet. One started for a
     * session that ended meanwhile is stopped unless someone it is for joined the new session.
     */
    private LabActionResult settle(Room room, LabTracker tracker, LabActionResult started, Owner owner, String sessionId) {
        LabRunState state = runState(room);
        LabTracker up = started.getLabTracker() != null ? started.getLabTracker() : tracker;
        if (state == LabRunState.RUNNING) {
            if (sessionId == null || sessionId.equals(sessionOf(room)) || joinedNow(room, owner)) {
                return started;
            }
            LabActionResult undone = stopCopy(up, AuditService.SYSTEM);
            return new LabActionResult(false, undone.getLabTracker() != null ? undone.getLabTracker() : up, WAITING);
        }
        LabActionResult undone = state == LabRunState.PAUSED ? pauseCopy(up, AuditService.SYSTEM) : stopCopy(up, AuditService.SYSTEM);
        return new LabActionResult(false, undone.getLabTracker() != null ? undone.getLabTracker() : up,
                state == LabRunState.PAUSED ? LAB_PAUSED : WAITING);
    }

    /** Whether the copy's player, or someone on its team, joined the lab's open session. */
    private boolean joinedNow(Room room, Owner owner) {
        if (owner.team() != null) {
            return teamResolver.members(room, owner.team()).stream().anyMatch(member -> sessions.joined(room, member));
        }
        return owner.playerId() != null && userRepository.findById(owner.playerId())
                .map(player -> sessions.joined(room, player)).orElse(false);
    }

    /** Takes the caller's copy, or with a target and staff rights any copy, out of the lab's waiting line. */
    public LabActionResult leaveLine(Room room, String target) {
        requireEnvironment(room);
        if (!room.effectiveMode().ownsCopies()) {
            throw new IllegalArgumentException(room.getName() + " has no waiting line");
        }
        String mine = copyTargetFor(room, currentUser.user()).orElse(null);
        String key = target == null || target.isBlank() ? mine : target.trim();
        if (key == null) {
            throw new IllegalArgumentException("Pick a copy to take out of line");
        }
        if (!key.equals(mine)) {
            currentUser.requireCanRun(room);
        }
        boolean left = line.leave(room, key);
        if (left) {
            events.publishEvent(new RoomActivityEvent(room.getId()));
        }
        return new LabActionResult(true, null, left ? "Left the line" : "Not in line");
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

    /** {@code reserved}: memory already held for the copy when it was admitted, which this start now owns. */
    private LabActionResult run(Room room, Lab environment, Copy copy, LabTracker tracker, String remoteServerId,
                                boolean fresh, String actorId, boolean checked, Credit credit, Placement reserved) {
        RemoteServer stranded = deployedOn(tracker);
        if (stranded != null && !EnvironmentAvailabilityService.online(stranded)) {
            availability.release(reserved, false, null);
            return startElsewhere(environment, copy, tracker, stranded, remoteServerId, fresh);
        }
        // A deployed copy resumes where it is: a paused or failed one (whose VMs may be shut down, or which a VM node
        // deploys again when it is incomplete) only with room there; a new one gets a server with room. Either holds the
        // memory until the start is done
        RemoteServer deployed = deployedOn(tracker);
        Placement placement = reserved != null ? reserved
                : deployed == null ? availability.reserve(environment, requested(remoteServerId), credit)
                : needsRoomToResume(tracker) ? availability.reserveOn(environment, deployed, tracker) : null;
        if (deployed != null && placement != null && placement.server() == null) {
            return new LabActionResult(false, tracker, label(copy) + " cannot resume on " + deployed.getName()
                    + " now: " + placement.problem());
        }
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
                    .ownerUserId(copy.target().startsWith(PLAYER) ? copy.target().substring(PLAYER.length()) : null)
                    .labStatus(LabStatus.NONE)
                    .build());
        }
        return checked ? labService.startLab(environment.getId(), actorId, tracker.getId(), server)
                : labService.startLab(environment.getId(), actorId, tracker.getId(), server, false);
    }

    public LabActionResult pause(Room room, String target) {
        requireNotTest(target, "paused");
        LabTracker tracker = requireCopy(room, target);
        return labService.pauseLab(tracker.getLabStarted().getId(), currentUser.id(), tracker.getId(), null);
    }

    public LabActionResult stop(Room room, String target) {
        LabTracker tracker = requireCopy(room, target);
        return labService.stopLab(tracker.getLabStarted().getId(), currentUser.id(), tracker.getId(), null);
    }

    /** Pauses one copy without a caller, for Pause lab; {@code actorId} is recorded. */
    public LabActionResult pauseCopy(LabTracker tracker, String actorId) {
        return labService.pauseLab(tracker.getLabStarted().getId(), actorId, tracker.getId(), null, false);
    }

    /** Stops one copy without a caller, for Stop lab and copies nobody owns any more. */
    public LabActionResult stopCopy(LabTracker tracker, String actorId) {
        return labService.stopLab(tracker.getLabStarted().getId(), actorId, tracker.getId(), null, false);
    }

    /**
     * Destroys a copy and starts it again from its image or templates on the same server, as one action.
     * Scores and answers are untouched; whatever was changed inside the copy is lost.
     */
    public LabActionResult rebuild(Room room, String target) {
        Lab environment = requireEnvironment(room);
        currentUser.requireCanRun(room);
        requireNotTest(target, "rebuilt");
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
        if (!copy.owned()) {
            return rebuildOn(room, environment, copy, tracker, server, label);
        }
        // A team or player copy keeps its slot through the rebuild; a paused one needs a free slot first
        if (EnvironmentStatuses.isUp(tracker)) {
            line.hold(tracker);
        } else {
            Ticket ticket = line.admit(room, copy.owner(), null, false);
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
                currentUser.id(), true, credit, null);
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

    /** Staff only stop authors' test copies; their authors start them from the lab editor. */
    private static void requireNotTest(String target, String verb) {
        if (target != null && target.trim().startsWith(TEST)) {
            throw new IllegalArgumentException("Test copies are not " + verb + " here. Their authors use Try it in the lab editor");
        }
    }

    private static String label(Copy copy) {
        if (copy.target().startsWith(TEST)) {
            return testLabel(copy.player());
        }
        if (copy.player() != null || copy.target().startsWith(PLAYER)) {
            return playerName(copy.player()) + "'s copy";
        }
        return copy.team() != null ? copy.team().getName() + "'s copy" : copy.solo() ? "The solo copy" : "The shared copy";
    }

    private static String outputOf(LabActionResult result) {
        return result.getOutput() == null || result.getOutput().isBlank() ? "no reason given" : result.getOutput().trim();
    }

    private LabTracker requireCopy(Room room, String target) {
        requireEnvironment(room);
        currentUser.requireCanRun(room);
        Copy copy = resolve(room, target);
        return copy.tracker()
                .orElseThrow(() -> new ResourceNotFoundException("That copy of " + room.getName() + " is not running"));
    }

    /**
     * "shared" (the default for a shared environment), "team:" and a team's id, "player:" and a user's id, or the
     * old "solo"; in a lab with a copy per team or player the caller's own copy by default.
     */
    Copy resolve(Room room, String target) {
        Lab environment = room.getEnvironment();
        String key = target == null || target.isBlank() ? null : target.trim();
        if (key != null && key.startsWith(TEST)) {
            String userId = key.substring(TEST.length());
            return new Copy(key, null, false, userRepository.findById(userId).orElse(null),
                    labTrackerService.findTestCopy(room.getId(), userId));
        }
        if (room.effectiveMode() == EnvironmentMode.SHARED) {
            if (key != null && !SHARED.equals(key)) {
                throw new IllegalArgumentException(room.getName() + " runs one shared copy");
            }
            return new Copy(SHARED, null, false, labTrackerService.findSharedCopy(room.getId(), environment));
        }
        if (key == null) {
            key = copyTargetFor(room, currentUser.user())
                    .orElseThrow(() -> new IllegalArgumentException("Pick a copy of " + room.getName()));
        }
        if (SOLO.equals(key)) {
            return new Copy(SOLO, null, true, labTrackerService.findSoloCopy(environment));
        }
        if (key.startsWith(PLAYER)) {
            String userId = key.substring(PLAYER.length());
            User player = userRepository.findById(userId).orElse(null);
            Optional<LabTracker> tracker = labTrackerService.findPlayerCopy(environment, userId);
            if (player == null && tracker.isEmpty()) {
                throw new ResourceNotFoundException("Player " + userId + " not found");
            }
            return new Copy(PLAYER + userId, null, false, player, tracker);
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

    /** A deployed copy whose start may claim memory again: paused (shut down), or failed (possibly deployed anew). */
    static boolean needsRoomToResume(LabTracker tracker) {
        return tracker != null && (tracker.getLabStatus() == LabStatus.PAUSED || tracker.getLabStatus() == LabStatus.FAILED);
    }

    /** The server a copy is deployed on: where it resumes. Null when it has nothing deployed. */
    public static RemoteServer deployedOn(LabTracker tracker) {
        return tracker != null && tracker.getRemoteServer() != null && tracker.getLabStatus() != null
                && !NOT_DEPLOYED.contains(tracker.getLabStatus()) ? tracker.getRemoteServer() : null;
    }

    private static String serverKind(Lab environment) {
        return EnvironmentAvailabilityService.onProxmox(environment) ? "Proxmox node" : "Docker host";
    }
}
