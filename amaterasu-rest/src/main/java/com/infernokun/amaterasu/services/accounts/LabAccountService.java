package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.exceptions.ResourceInUseException;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.LabAccount;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.LabAccountState;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.lab.LabAccountRepository;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.LabSessionService;
import com.infernokun.amaterasu.utils.AESUtil;
import com.infernokun.amaterasu.websocket.LabTrackerChangedEvent;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Each player's own login on a shared copy, so players on one copy cannot read each other's files. A login is made
 * the first time a player who joined the lab's session asks for access, and made again with the same name and
 * password when the copy is deployed fresh during a session they joined (a rebuild), or at their next access after
 * they join a later one (a Stop tears the copy, and the logins in it, down). It is locked when the player can no
 * longer use the copy (team move, removal, ban) and unlocked when they can again, and removed when they start over.
 * A team's copy has one login for all its members instead ("t-" and the team's name); when a member leaves (moved,
 * removed, banned, disabled) its password changes and its sessions end. Staff keep the copy's shared login.
 * Passwords are never logged.
 */
@Service
public class LabAccountService {
    private static final Logger LOGGER = LoggerFactory.getLogger(LabAccountService.class);
    /** The group a team copy's logins share, with its folder /srv/team. */
    public static final String TEAM_GROUP = "team";
    static final String PREFIX = "p-";
    static final String TEAM_PREFIX = "t-";
    /** The userId of a team login's row: this and the team's id. */
    public static final String TEAM_KEY = "team:";
    static final int MAX_NAME = 32;
    public static final String CREATED = "PLAYER_LOGIN_CREATED";
    public static final String LOCKED = "PLAYER_LOGIN_LOCKED";
    public static final String UNLOCKED = "PLAYER_LOGIN_UNLOCKED";
    public static final String REMOVED = "PLAYER_LOGIN_REMOVED";
    public static final String TEAM_CREATED = "TEAM_LOGIN_CREATED";
    public static final String TEAM_ROTATED = "TEAM_LOGIN_ROTATED";
    private static final int STRIPES = 64;
    /** Need not join a session for a login of their own. */
    static final Set<Role> STAFF = EnumSet.of(Role.ADMIN, Role.CREATOR, Role.FACILITATOR);
    static final String JOIN_FIRST = "Join the lab to get your login.";

    private final LabAccountRepository repository;
    private final LabTrackerRepository trackers;
    private final UserRepository users;
    private final List<CopyAccounts> backends;
    private final CurrentUser currentUser;
    private final TeamResolver teamResolver;
    private final RoomRepository rooms;
    private final ApplicationEventPublisher events;
    private final AESUtil aesUtil;
    private final AuditService auditService;
    private final LabSessionService sessions;
    private final TransactionTemplate readOnly;
    private final ExecutorService executor;
    /** Locks and unlocks run here, so they never wait behind logins being made after a start. */
    private final ExecutorService accessExecutor;
    private final Object[] accountLocks = stripes();
    /** Logins made on only the machines that were up, by row id, and what was still starting then. */
    private final Map<String, String> partial = new ConcurrentHashMap<>();
    private final Object[] trackerLocks = stripes();

    public LabAccountService(LabAccountRepository repository, LabTrackerRepository trackers, UserRepository users,
                             List<CopyAccounts> backends, CurrentUser currentUser, TeamResolver teamResolver,
                             RoomRepository rooms, ApplicationEventPublisher events, AESUtil aesUtil,
                             AuditService auditService, PlatformTransactionManager transactionManager,
                             LabSessionService sessions,
                             @Value("${amaterasu.accounts.async:true}") boolean async) {
        this.repository = repository;
        this.trackers = trackers;
        this.users = users;
        this.backends = backends;
        this.currentUser = currentUser;
        this.teamResolver = teamResolver;
        this.rooms = rooms;
        this.events = events;
        this.aesUtil = aesUtil;
        this.auditService = auditService;
        this.sessions = sessions;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.readOnly.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.executor = async ? Executors.newFixedThreadPool(2, daemon("lab-accounts")) : null;
        this.accessExecutor = async ? Executors.newSingleThreadExecutor(daemon("lab-accounts-access")) : null;
    }

    private static ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
            accessExecutor.shutdownNow();
        }
    }

    /** A player's login on a copy; {@code waiting} says which machines do not have it yet, or is null. */
    public record Login(String username, String password, String waiting) {
        public Login(String username, String password) {
            this(username, password, null);
        }
    }

    private static Object[] stripes() {
        Object[] locks = new Object[STRIPES];
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object lockFor(String trackerId, String userId) {
        return accountLocks[Math.floorMod(Objects.hash(trackerId, userId), STRIPES)];
    }

    /**
     * The implementation that makes managed logins on this copy: shared and team copies. A mixed copy whose
     * containers and VMs both take logins gets both, with the same name and password.
     */
    public Optional<CopyAccounts> backendFor(LabTracker tracker) {
        if (!tracker.isShared() && !tracker.isTeamCopy()) {
            return Optional.empty();
        }
        List<CopyAccounts> found = backends.stream().filter(backend -> backend.supports(tracker)).toList();
        return found.isEmpty() ? Optional.empty() : Optional.of(found.size() == 1 ? found.getFirst() : new All(found));
    }

    /** Every implementation that takes the copy, as one: each runs the action, and any failure fails it. */
    private record All(List<CopyAccounts> parts) implements CopyAccounts {
        @Override
        public boolean supports(LabTracker tracker) {
            return parts.stream().allMatch(part -> part.supports(tracker));
        }

        @Override
        public boolean running(LabTracker tracker) {
            return parts.stream().allMatch(part -> part.running(tracker));
        }

        @Override
        public boolean anyRunning(LabTracker tracker) {
            return parts.stream().anyMatch(part -> part.anyRunning(tracker));
        }

        @Override
        public String notReady(LabTracker tracker) {
            List<String> waiting = parts.stream().map(part -> part.notReady(tracker)).filter(Objects::nonNull).toList();
            return waiting.isEmpty() ? null : String.join(", ", waiting);
        }

        @Override
        public int maxNameLength(LabTracker tracker) {
            return parts.stream().mapToInt(part -> part.maxNameLength(tracker)).min().orElse(MAX_NAME);
        }

        @Override
        public void apply(LabTracker tracker, Action action, String username, String password, String group) {
            List<String> failed = new ArrayList<>();
            for (CopyAccounts part : parts) {
                try {
                    part.apply(tracker, action, username, password, group);
                } catch (Failed e) {
                    failed.add(e.getMessage());
                }
            }
            if (!failed.isEmpty()) {
                throw new Failed(String.join("; ", failed));
            }
        }

        @Override
        public boolean applyReady(LabTracker tracker, Action action, String username, String password, String group) {
            boolean complete = true;
            List<String> failed = new ArrayList<>();
            for (CopyAccounts part : parts) {
                if (!part.anyRunning(tracker)) {
                    complete = false;
                    continue;
                }
                try {
                    complete &= part.applyReady(tracker, action, username, password, group);
                } catch (Failed e) {
                    failed.add(e.getMessage());
                }
            }
            if (!failed.isEmpty()) {
                throw new Failed(String.join("; ", failed));
            }
            return complete;
        }
    }

    public boolean appliesTo(LabTracker tracker) {
        return backendFor(tracker).isPresent();
    }

    /**
     * The player's own login on the copy, made (or made again after a fresh deployment, an unlock or a start over)
     * when needed. The caller has already checked that the player may see the copy; here they must also have joined
     * the session of a lab running it (staff need not), and still play in it. Repeated and concurrent calls for one
     * player and copy make the login once.
     */
    public Login ensure(LabTracker tracker, User user) {
        Joined joined = joined(tracker, user);
        if (joined == Joined.NO) {
            throw new ResourceInUseException(JOIN_FIRST);
        }
        boolean make = joined == Joined.RUNNING;
        if (tracker.isTeamCopy()) {
            Team team = tracker.getLabOwner();
            return ensure(tracker, TEAM_KEY + team.getId(), team.getName(), TEAM_PREFIX, () -> memberIds(tracker), null, make);
        }
        return ensure(tracker, user.getId(), user.getUsername(), PREFIX, null, user, make);
    }

    /** Whether a lab running the copy has the player in its open session; RUNNING when one of those is not paused. */
    enum Joined { RUNNING, PAUSED, NO }

    Joined joined(LabTracker tracker, User user) {
        if (user.getRole() != null && STAFF.contains(user.getRole())) {
            return Joined.RUNNING;
        }
        Joined joined = readOnly.execute(status -> {
            Joined best = Joined.NO;
            for (Room room : roomsUsing(tracker)) {
                if (room.runState() == LabRunState.STOPPED || !sessions.joined(room, user)) {
                    continue;
                }
                if (room.isRunning()) {
                    return Joined.RUNNING;
                }
                best = Joined.PAUSED;
            }
            return best;
        });
        return joined == null ? Joined.NO : joined;
    }

    /** The lab of a shared copy, or every lab with a copy per team or player running the copy's environment. */
    private List<Room> roomsUsing(LabTracker tracker) {
        if (tracker.isShared()) {
            return tracker.getRoomId() == null ? List.of() : rooms.findById(tracker.getRoomId()).map(List::of).orElse(List.of());
        }
        String environmentId = tracker.getLabStarted() != null ? tracker.getLabStarted().getId() : null;
        return environmentId == null ? List.of() : rooms.findAll().stream()
                .filter(room -> room.effectiveMode().ownsCopies() && environmentId.equals(room.getEnvironmentId()))
                .toList();
    }

    private boolean joinedRunning(LabTracker tracker, User user) {
        return user != null && joined(tracker, user) == Joined.RUNNING;
    }

    private Login ensure(LabTracker tracker, String key, String who, String prefix,
                         java.util.function.Supplier<Set<String>> members, User player, boolean make) {
        CopyAccounts backend = backendFor(tracker)
                .orElseThrow(() -> new IllegalStateException("Players share this copy's login"));
        synchronized (lockFor(tracker.getId(), key)) {
            if (player != null && !stillPlays(tracker, player)) {
                // Banned or moved while this request waited
                throw new AccessDeniedException("Access denied");
            }
            LabAccount account = repository.findByTrackerIdAndUserId(tracker.getId(), key).orElse(null);
            if (account != null && account.getState() == LabAccountState.ACTIVE && account.isApplied()
                    && Objects.equals(account.getGeneration(), tracker.currentGeneration())) {
                return login(account);
            }
            // A start over's old home leaves every machine before the fresh one is made
            boolean oldHome = account != null && account.getState() == LabAccountState.REMOVED && !account.isApplied()
                    && Objects.equals(account.getGeneration(), tracker.currentGeneration());
            if (!make || !(oldHome ? backend.running(tracker) : backend.anyRunning(tracker))) {
                if (account != null && account.getState() != LabAccountState.REMOVED) {
                    // Made again with these details once the copy runs
                    return login(account);
                }
                String notReady = CopyLifetimes.running(tracker) ? backend.notReady(tracker) : null;
                throw new ResourceInUseException(notReady != null
                        ? "Your own login is made once the lab's machines are up: " + notReady + ". Try again in a minute."
                        : "Your own login is made once the lab is running. Try again when it is up.");
            }
            if (waitingSame(account, tracker, backend)) {
                return login(account, tracker, backend);
            }
            boolean created = account == null || account.getState() == LabAccountState.REMOVED;
            boolean wasLocked = account != null && account.getState() == LabAccountState.LOCKED;
            if (account == null) {
                account = reserve(tracker, key, who, prefix, backend.maxNameLength(tracker));
                if (members != null) {
                    account.setMembers(join(members.get()));
                }
            } else if (account.getState() == LabAccountState.REMOVED) {
                if (oldHome) {
                    // The old home is still in the copy: a start over gets a fresh one
                    backend.apply(tracker, CopyAccounts.Action.REMOVE, account.getUsername(), null, null);
                }
                account.setPassword(aesUtil.encrypt(ProxmoxService.newPassword()));
            }
            account = provision(account, tracker, backend);
            if (created) {
                audit(members != null ? TEAM_CREATED : CREATED, account, tracker, who, "Made on first access");
            } else if (wasLocked) {
                audit(UNLOCKED, account, tracker, who, "Can use the copy again");
            }
            return login(account, tracker, backend);
        }
    }

    /** A new row with a free name, saved before anything runs in the copy so the name stays this player's. */
    private LabAccount reserve(LabTracker tracker, String key, String who, String prefix, int maxName) {
        synchronized (trackerLocks[Math.floorMod(tracker.getId().hashCode(), STRIPES)]) {
            for (int attempt = 0; attempt < 3; attempt++) {
                String username = freeName(tracker.getId(), loginName(prefix, who, maxName), maxName);
                try {
                    return repository.saveAndFlush(LabAccount.builder()
                            .trackerId(tracker.getId())
                            .userId(key)
                            .username(username)
                            .password(aesUtil.encrypt(ProxmoxService.newPassword()))
                            .generation(tracker.currentGeneration())
                            .state(LabAccountState.ACTIVE)
                            .applied(false)
                            .build());
                } catch (DataIntegrityViolationException e) {
                    // Another instance took the name or made this player's row first
                    Optional<LabAccount> mine = repository.findByTrackerIdAndUserId(tracker.getId(), key);
                    if (mine.isPresent()) {
                        return mine.get();
                    }
                }
            }
            throw new IllegalStateException("Could not pick a login name for " + who);
        }
    }

    private String freeName(String trackerId, String base, int maxName) {
        if (!repository.existsByTrackerIdAndUsername(trackerId, base)) {
            return base;
        }
        for (int n = 2; ; n++) {
            String suffix = String.valueOf(n);
            String candidate = base.substring(0, Math.min(base.length(), maxName - suffix.length())) + suffix;
            if (!repository.existsByTrackerIdAndUsername(trackerId, candidate)) {
                return candidate;
            }
        }
    }

    /** "p-" and the player's name in what Linux accepts: lowercase letters, digits, '-' and '_', at most 32. */
    static String loginName(String playerName) {
        return loginName(playerName, MAX_NAME);
    }

    /** As above, at most {@code maxName} long (Windows takes 20). */
    static String loginName(String playerName, int maxName) {
        return loginName(PREFIX, playerName, maxName);
    }

    /** A team login: "t-" and the team's name. */
    static String teamLoginName(String teamName, int maxName) {
        return loginName(TEAM_PREFIX, teamName, maxName);
    }

    private static String loginName(String prefix, String owner, int maxName) {
        String cleaned = (owner == null ? "" : owner).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-").replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
        if (cleaned.isEmpty()) {
            cleaned = TEAM_PREFIX.equals(prefix) ? "team" : "player";
        }
        String name = prefix + cleaned;
        return name.length() > maxName ? name.substring(0, maxName).replaceAll("-$", "") : name;
    }

    /** Makes the login in the copy with its stored name and password; ADD unlocks and resets an existing one. */
    private LabAccount provision(LabAccount account, LabTracker tracker, CopyAccounts backend) {
        String group = groupFor(tracker);
        account.setGroupName(group);
        account.setState(LabAccountState.ACTIVE);
        account.setLockedAt(null);
        account.setGeneration(tracker.currentGeneration());
        account.setApplied(false);
        account.setUpdatedAt(LocalDateTime.now());
        account = repository.save(account);
        boolean complete = backend.applyReady(tracker, CopyAccounts.Action.ADD, account.getUsername(),
                aesUtil.decrypt(account.getPassword()), group);
        // Not applied until every machine has it: a later access, the sweep or the copy's ready event adds the rest
        account.setApplied(complete);
        if (complete) {
            partial.remove(account.getId());
        } else {
            partial.put(account.getId(), waitingKey(account, tracker, backend));
        }
        return repository.save(account);
    }

    private static String waitingKey(LabAccount account, LabTracker tracker, CopyAccounts backend) {
        return account.getPassword() + "\n" + backend.notReady(tracker);
    }

    /** Made on the machines that are up, and none of the others has come up since. */
    private boolean waitingSame(LabAccount account, LabTracker tracker, CopyAccounts backend) {
        return account != null && account.getState() == LabAccountState.ACTIVE && !account.isApplied()
                && Objects.equals(account.getGeneration(), tracker.currentGeneration())
                && waitingKey(account, tracker, backend).equals(partial.get(account.getId()));
    }

    /** A team login keeps the team group and its folder; shared copies have none. */
    static String groupFor(LabTracker tracker) {
        return tracker.isTeamCopy() ? TEAM_GROUP : null;
    }

    private Login login(LabAccount account) {
        return new Login(account.getUsername(), aesUtil.decrypt(account.getPassword()));
    }

    private Login login(LabAccount account, LabTracker tracker, CopyAccounts backend) {
        String notReady = account.isApplied() ? null : backend.notReady(tracker);
        return new Login(account.getUsername(), aesUtil.decrypt(account.getPassword()), notReady == null ? null
                : "Your login works on the machines that are up now; " + notReady + " and gets it once ready.");
    }

    /** Read fresh, since a ban or team move may have committed after the caller checked. */
    private boolean stillPlays(LabTracker tracker, User player) {
        if (player.getRole() != null && STAFF.contains(player.getRole())) {
            return true;
        }
        return Boolean.TRUE.equals(readOnly.execute(status -> {
            LabTracker current = trackers.findById(tracker.getId()).orElse(null);
            User user = users.findById(player.getId()).orElse(null);
            return current != null && user != null && currentUser.playsIn(user, current);
        }));
    }

    // --- Access changes ------------------------------------------------------------------------------------------

    @TransactionalEventListener(fallbackExecution = true)
    public void onAccessChanged(PlayerAccessChangedEvent event) {
        later(accessExecutor, event.everyone() ? ignored -> sweep() : ignored -> {
            event.userIds().forEach(this::reconcile);
            reconcileTeams();
        });
    }

    /** Every team login matches its team's members now. */
    public void reconcileTeams() {
        for (LabAccount account : repository.findByUserIdStartingWith(TEAM_KEY)) {
            try {
                reconcileTeam(account.getId());
            } catch (RuntimeException e) {
                LOGGER.warn("Could not update team login {} on {}: {}", account.getUsername(), account.getTrackerId(), e.getMessage());
            }
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onCopyStarted(CopyStartedEvent event) {
        later(executor, ignored -> sync(event.trackerId()));
    }

    private void later(ExecutorService executor, Consumer<Void> job) {
        Runnable run = () -> {
            try {
                job.accept(null);
            } catch (RuntimeException e) {
                LOGGER.warn("Player login job failed: {}", e.getMessage());
            }
        };
        if (executor != null) {
            executor.execute(run);
            return;
        }
        // Waited for, but on its own thread: listeners run inside the finished transaction, which would swallow writes
        Thread thread = new Thread(run, "lab-accounts");
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Safety net for changes no hook saw: every login matches who may use its copy. */
    @Scheduled(fixedDelayString = "${AMATERASU_ACCOUNTS_SWEEP_MS:300000}", initialDelayString = "${AMATERASU_ACCOUNTS_SWEEP_MS:300000}")
    public void sweep() {
        Set<String> userIds = new LinkedHashSet<>();
        Set<String> trackerIds = new LinkedHashSet<>();
        repository.findAll().forEach(account -> {
            userIds.add(account.getUserId());
            trackerIds.add(account.getTrackerId());
        });
        userIds.stream().filter(id -> !isTeamKey(id)).forEach(this::reconcile);
        reconcileTeams();
        // What waited for a host: a VM still booting at the start, a lock on a paused copy, a failed call
        trackerIds.forEach(this::sync);
    }

    /** Locks the user's logins on copies they can no longer use and unlocks those they can use again. */
    public void reconcile(String userId) {
        for (LabAccount account : repository.findByUserId(userId)) {
            try {
                reconcile(account);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not update login {} on {}: {}", account.getUsername(), account.getTrackerId(), e.getMessage());
            }
        }
    }

    private record Seen(LabTracker tracker, User user, boolean plays) {
    }

    /** The copy and the player as they are now, read in one transaction. Own logins exist on shared copies only. */
    private Seen look(LabAccount account) {
        return readOnly.execute(status -> {
            LabTracker tracker = trackers.findById(account.getTrackerId()).orElse(null);
            User user = users.findById(account.getUserId()).orElse(null);
            boolean plays = tracker != null && user != null && tracker.isShared() && currentUser.playsIn(user, tracker);
            return new Seen(tracker, user, plays);
        });
    }

    private void reconcile(LabAccount snapshot) {
        if (isTeamKey(snapshot.getUserId())) {
            reconcileTeam(snapshot.getId());
            return;
        }
        synchronized (lockFor(snapshot.getTrackerId(), snapshot.getUserId())) {
            LabAccount account = repository.findById(snapshot.getId()).orElse(null);
            if (account == null || account.getState() == LabAccountState.REMOVED) {
                return;
            }
            Seen seen = look(account);
            if (seen.tracker() == null || seen.tracker().getLabStatus() == LabStatus.DELETED) {
                repository.delete(account);
                return;
            }
            if (seen.user() == null) {
                // The account was deleted: its login leaves the copy, now or when the copy next runs
                Applied applied = apply(removing(account), seen.tracker(), CopyAccounts.Action.REMOVE);
                if (applied.account().isApplied()) {
                    repository.delete(applied.account());
                }
                audit(REMOVED, applied.account(), seen.tracker(), applied.account().getUsername(), "Account deleted; " + applied.outcome());
                return;
            }
            if (account.getState() == LabAccountState.ACTIVE && !seen.plays()) {
                lock(account, seen.tracker(), seen.user().getUsername());
            } else if (account.getState() == LabAccountState.LOCKED && seen.plays()) {
                unlock(account, seen.tracker(), seen.user());
            }
        }
    }

    private LabAccount removing(LabAccount account) {
        account.setState(LabAccountState.REMOVED);
        account.setApplied(false);
        return repository.save(account);
    }

    private void lock(LabAccount account, LabTracker tracker, String player) {
        account.setState(LabAccountState.LOCKED);
        account.setLockedAt(LocalDateTime.now());
        account.setApplied(false);
        Applied applied = apply(repository.save(account), tracker, CopyAccounts.Action.LOCK);
        audit(LOCKED, applied.account(), tracker, player, "Can no longer use the copy; " + applied.outcome());
    }

    private void unlock(LabAccount account, LabTracker tracker, User player) {
        account.setState(LabAccountState.ACTIVE);
        account.setLockedAt(null);
        account.setApplied(false);
        account = repository.save(account);
        partial.remove(account.getId());
        String outcome;
        Optional<CopyAccounts> backend = backendFor(tracker);
        if (backend.isPresent() && backend.get().anyRunning(tracker) && joinedRunning(tracker, player)) {
            try {
                outcome = provision(account, tracker, backend.get()).isApplied() ? "unlocked in the copy"
                        : "unlocked on the machines that are up, the others when they start";
            } catch (CopyAccounts.Failed e) {
                outcome = "made again on next access (" + e.getMessage() + ")";
            }
        } else {
            outcome = "made again on next access";
        }
        audit(UNLOCKED, account, tracker, player.getUsername(), "Can use the copy again; " + outcome);
    }

    /** The row after an action, and what happened in the copy. */
    private record Applied(LabAccount account, String outcome) {
    }

    /**
     * Runs a LOCK or REMOVE in the copy when its containers have this login; otherwise there is nothing to do there
     * now (a fresh deployment never had it) or it waits for the copy to start (paused).
     */
    private Applied apply(LabAccount account, LabTracker tracker, CopyAccounts.Action action) {
        if (!Objects.equals(account.getGeneration(), tracker.currentGeneration())) {
            account.setApplied(true);
            return new Applied(repository.save(account), "the copy was deployed fresh since, so it has no such login");
        }
        partial.remove(account.getId());
        Optional<CopyAccounts> backend = backendFor(tracker);
        if (backend.isEmpty() || !backend.get().anyRunning(tracker)) {
            return new Applied(account, "done in the copy when it runs again");
        }
        try {
            // Machines still starting may already have the login: they get the action when they are up
            boolean complete = backend.get().applyReady(tracker, action, account.getUsername(), null, null);
            account.setApplied(complete);
            String done = action == CopyAccounts.Action.LOCK ? "locked and signed out" : "removed";
            return new Applied(repository.save(account), done + (complete ? " in the copy"
                    : " on the machines that are up, the others when they start"));
        } catch (CopyAccounts.Failed e) {
            LOGGER.warn("{} of {} on {} failed: {}", action, account.getUsername(), tracker.getId(), e.getMessage());
            return new Applied(account, "done in the copy when it runs again (" + e.getMessage() + ")");
        }
    }

    /** What starting over did to the player's login on the copy. */
    public record Reset(String username, String outcome) {
    }

    /** Start over: the player's login goes, home and all, and a fresh one is made on their next access. */
    public Optional<Reset> remove(LabTracker tracker, User user) {
        if (tracker == null) {
            return Optional.empty();
        }
        synchronized (lockFor(tracker.getId(), user.getId())) {
            LabAccount account = repository.findByTrackerIdAndUserId(tracker.getId(), user.getId()).orElse(null);
            if (account == null || account.getState() == LabAccountState.REMOVED) {
                return Optional.empty();
            }
            account.setState(LabAccountState.REMOVED);
            account.setApplied(false);
            Applied applied = apply(repository.save(account), tracker, CopyAccounts.Action.REMOVE);
            if (applied.account().isApplied()) {
                repository.delete(applied.account());
            }
            audit(REMOVED, applied.account(), tracker, user.getUsername(), "Start over; " + applied.outcome());
            return Optional.of(new Reset(applied.account().getUsername(), applied.outcome()));
        }
    }

    /** After a start: logins made on an older generation are made again, and pending locks and removals run. */
    public void sync(String trackerId) {
        for (LabAccount snapshot : repository.findByTrackerId(trackerId)) {
            try {
                sync(snapshot);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not bring login {} on {} up to date: {}", snapshot.getUsername(), trackerId, e.getMessage());
            }
        }
    }

    private void sync(LabAccount snapshot) {
        if (isTeamKey(snapshot.getUserId())) {
            syncTeam(snapshot.getId());
            return;
        }
        synchronized (lockFor(snapshot.getTrackerId(), snapshot.getUserId())) {
            LabAccount found = repository.findById(snapshot.getId()).orElse(null);
            if (found == null) {
                return;
            }
            Seen seen = look(found);
            if (seen.tracker() == null || seen.tracker().getLabStatus() == LabStatus.DELETED) {
                repository.delete(found);
                return;
            }
            // The player's account was deleted: the login goes
            LabAccount account = seen.user() == null && found.getState() != LabAccountState.REMOVED ? removing(found) : found;
            LabTracker tracker = seen.tracker();
            boolean current = Objects.equals(account.getGeneration(), tracker.currentGeneration());
            switch (account.getState()) {
                case REMOVED -> {
                    LabAccount after = current && !account.isApplied()
                            ? apply(account, tracker, CopyAccounts.Action.REMOVE).account() : account;
                    if (!current || after.isApplied()) {
                        repository.delete(after);
                    }
                }
                case LOCKED -> {
                    if (seen.plays()) {
                        unlock(account, tracker, seen.user());
                    } else if (current && !account.isApplied()) {
                        apply(account, tracker, CopyAccounts.Action.LOCK);
                    }
                }
                case ACTIVE -> {
                    if (!seen.plays()) {
                        lock(account, tracker, seen.user().getUsername());
                    } else if ((!current || !account.isApplied()) && joinedRunning(tracker, seen.user())) {
                        // Only for a player in the session now; the others get theirs when they join and ask
                        backendFor(tracker).filter(backend -> backend.anyRunning(tracker) && !waitingSame(account, tracker, backend))
                                .ifPresent(backend -> provision(account, tracker, backend));
                    }
                }
            }
        }
    }

    // --- Team logins ----------------------------------------------------------------------------------------------

    static boolean isTeamKey(String userId) {
        return userId != null && userId.startsWith(TEAM_KEY);
    }

    /** Who may use a team's copy now: its members that are enabled and not removed or banned. */
    private Set<String> memberIds(LabTracker tracker) {
        Set<String> ids = readOnly.execute(status -> {
            LabTracker current = trackers.findById(tracker.getId()).orElse(tracker);
            if (current.getLabOwner() == null) {
                return Set.<String>of();
            }
            return teamResolver.members(current.getLabOwner()).stream()
                    .filter(user -> currentUser.playsIn(user, current))
                    .map(User::getId).collect(Collectors.toCollection(java.util.TreeSet::new));
        });
        return ids == null ? Set.of() : ids;
    }

    private static String join(Set<String> ids) {
        return String.join(",", ids);
    }

    private static Set<String> split(String ids) {
        return ids == null || ids.isBlank() ? Set.of()
                : Arrays.stream(ids.split(",")).filter(id -> !id.isBlank()).collect(Collectors.toCollection(java.util.TreeSet::new));
    }

    /**
     * A member left since the login was last given out: a new password, made in the copy at once when it runs (and
     * its open sessions ended), or on its next start. Members who joined only widen the list.
     */
    private void reconcileTeam(String accountId) {
        LabAccount snapshot = repository.findById(accountId).orElse(null);
        if (snapshot == null) {
            return;
        }
        synchronized (lockFor(snapshot.getTrackerId(), snapshot.getUserId())) {
            LabAccount account = repository.findById(accountId).orElse(null);
            if (account == null) {
                return;
            }
            LabTracker tracker = readOnly.execute(status -> trackers.findById(account.getTrackerId()).orElse(null));
            if (tracker == null || tracker.getLabStatus() == LabStatus.DELETED || !tracker.isTeamCopy()) {
                repository.delete(account);
                return;
            }
            Set<String> before = split(account.getMembers());
            Set<String> now = memberIds(tracker);
            Set<String> left = new java.util.TreeSet<>(before);
            left.removeAll(now);
            if (left.isEmpty()) {
                if (!now.equals(before)) {
                    account.setMembers(join(now));
                    repository.save(account);
                }
                return;
            }
            rotate(account, tracker, now, left);
        }
    }

    private void rotate(LabAccount account, LabTracker tracker, Set<String> now, Set<String> left) {
        account.setPassword(aesUtil.encrypt(ProxmoxService.newPassword()));
        account.setMembers(join(now));
        account.setState(LabAccountState.ACTIVE);
        account.setApplied(false);
        account.setUpdatedAt(LocalDateTime.now());
        LabAccount saved = repository.save(account);
        String outcome;
        Optional<CopyAccounts> backend = backendFor(tracker);
        if (!Objects.equals(saved.getGeneration(), tracker.currentGeneration())) {
            outcome = "made with it on the copy's next start";
        } else if (backend.isPresent() && backend.get().running(tracker)) {
            try {
                provision(saved, tracker, backend.get());
                backend.get().apply(tracker, CopyAccounts.Action.KILL, saved.getUsername(), null, null);
                outcome = "changed in the copy and its sessions ended";
            } catch (CopyAccounts.Failed e) {
                LOGGER.warn("Rotating {} on {} failed: {}", saved.getUsername(), tracker.getId(), e.getMessage());
                outcome = "changed in the copy when it runs again (" + e.getMessage() + ")";
            }
        } else {
            outcome = "changed in the copy when it runs again";
        }
        String names = left.stream().map(id -> users.findById(id).map(User::getUsername).orElse(id))
                .sorted(String.CASE_INSENSITIVE_ORDER).collect(Collectors.joining(", "));
        audit(TEAM_ROTATED, saved, tracker, tracker.getLabOwner().getName(), "New password after " + names
                + (left.size() == 1 ? " left the team; " : " left the team; ") + outcome);
        // Members' pages show the new password
        events.publishEvent(new LabTrackerChangedEvent(tracker, false));
        String environmentId = tracker.getLabStarted() != null ? tracker.getLabStarted().getId() : null;
        rooms.findAll().stream().filter(room -> room.effectiveMode().ownsCopies() && environmentId != null
                        && environmentId.equals(room.getEnvironmentId()))
                .forEach(room -> events.publishEvent(new RoomActivityEvent(room.getId())));
    }

    /** After a start: a team login made on an older generation, or not made yet, is made again. */
    private void syncTeam(String accountId) {
        reconcileTeam(accountId);
        LabAccount snapshot = repository.findById(accountId).orElse(null);
        if (snapshot == null) {
            return;
        }
        synchronized (lockFor(snapshot.getTrackerId(), snapshot.getUserId())) {
            LabAccount account = repository.findById(accountId).orElse(null);
            LabTracker tracker = account == null ? null : readOnly.execute(status -> trackers.findById(account.getTrackerId()).orElse(null));
            if (account == null || tracker == null) {
                return;
            }
            boolean current = Objects.equals(account.getGeneration(), tracker.currentGeneration());
            if ((!current || !account.isApplied()) && anyMemberJoined(tracker, split(account.getMembers()))) {
                backendFor(tracker).filter(backend -> backend.anyRunning(tracker) && !waitingSame(account, tracker, backend))
                        .ifPresent(backend -> provision(account, tracker, backend));
            }
        }
    }

    private boolean anyMemberJoined(LabTracker tracker, Set<String> memberIds) {
        return memberIds.stream().map(id -> users.findById(id).orElse(null))
                .anyMatch(member -> joinedRunning(tracker, member));
    }

    private void audit(String action, LabAccount account, LabTracker tracker, String player, String detail) {
        String lab = tracker.getLabStarted() != null ? tracker.getLabStarted().getName() : tracker.getId();
        auditService.record(action, "LAB_TRACKER", tracker.getId(), lab,
                tracker.getLabOwner() != null ? tracker.getLabOwner().getId() : null,
                account.getUsername() + " (" + player + "): " + detail);
    }
}
