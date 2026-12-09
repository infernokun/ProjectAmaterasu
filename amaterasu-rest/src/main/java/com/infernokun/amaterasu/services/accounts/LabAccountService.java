package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.exceptions.ResourceInUseException;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.lab.LabAccount;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.LabAccountState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.lab.LabAccountRepository;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.utils.AESUtil;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Each player's own login on a shared copy, so players on one copy cannot read each other's files. A login is made
 * the first time the player asks for access, made again with the same name and password when the copy is deployed
 * fresh, locked when the player can no longer use the copy (team move, removal, ban) and unlocked when they can
 * again, and removed when they start over. Staff keep the copy's shared login. Passwords are never logged.
 */
@Service
public class LabAccountService {
    private static final Logger LOGGER = LoggerFactory.getLogger(LabAccountService.class);
    /** The group a team copy's logins share, with its folder /srv/team. */
    public static final String TEAM_GROUP = "team";
    static final String PREFIX = "p-";
    static final int MAX_NAME = 32;
    public static final String CREATED = "PLAYER_LOGIN_CREATED";
    public static final String LOCKED = "PLAYER_LOGIN_LOCKED";
    public static final String UNLOCKED = "PLAYER_LOGIN_UNLOCKED";
    public static final String REMOVED = "PLAYER_LOGIN_REMOVED";
    private static final int STRIPES = 64;

    private final LabAccountRepository repository;
    private final LabTrackerRepository trackers;
    private final UserRepository users;
    private final List<CopyAccounts> backends;
    private final CurrentUser currentUser;
    private final AESUtil aesUtil;
    private final AuditService auditService;
    private final TransactionTemplate readOnly;
    private final ExecutorService executor;
    private final Object[] accountLocks = stripes();
    private final Object[] trackerLocks = stripes();

    public LabAccountService(LabAccountRepository repository, LabTrackerRepository trackers, UserRepository users,
                             List<CopyAccounts> backends, CurrentUser currentUser, AESUtil aesUtil,
                             AuditService auditService, PlatformTransactionManager transactionManager,
                             @Value("${amaterasu.accounts.async:true}") boolean async) {
        this.repository = repository;
        this.trackers = trackers;
        this.users = users;
        this.backends = backends;
        this.currentUser = currentUser;
        this.aesUtil = aesUtil;
        this.auditService = auditService;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.readOnly.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.executor = async ? Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "lab-accounts");
            thread.setDaemon(true);
            return thread;
        }) : null;
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** A player's login on a copy. */
    public record Login(String username, String password) {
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
     * The implementation that makes players' logins on this copy, when it gives them their own. A mixed copy whose
     * containers and VMs both take logins gets both, with the same name and password.
     */
    public Optional<CopyAccounts> backendFor(LabTracker tracker) {
        if (tracker.isPlayerCopy()) {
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
    }

    public boolean appliesTo(LabTracker tracker) {
        return backendFor(tracker).isPresent();
    }

    /**
     * The player's own login on the copy, made (or made again after a fresh deployment, an unlock or a start over)
     * when needed. The caller has already checked that the player may use the copy. Repeated and concurrent calls
     * for one player and copy make the login once.
     */
    public Login ensure(LabTracker tracker, User user) {
        CopyAccounts backend = backendFor(tracker)
                .orElseThrow(() -> new IllegalStateException("Players share this copy's login"));
        synchronized (lockFor(tracker.getId(), user.getId())) {
            LabAccount account = repository.findByTrackerIdAndUserId(tracker.getId(), user.getId()).orElse(null);
            if (account != null && account.getState() == LabAccountState.ACTIVE && account.isApplied()
                    && Objects.equals(account.getGeneration(), tracker.currentGeneration())) {
                return login(account);
            }
            if (!backend.running(tracker)) {
                if (account != null && account.getState() != LabAccountState.REMOVED) {
                    // Made again with these details once the copy runs
                    return login(account);
                }
                throw new ResourceInUseException("Your own login is made once the lab is running. Try again when it is up.");
            }
            boolean created = account == null || account.getState() == LabAccountState.REMOVED;
            boolean wasLocked = account != null && account.getState() == LabAccountState.LOCKED;
            if (account == null) {
                account = reserve(tracker, user, backend.maxNameLength(tracker));
            } else if (account.getState() == LabAccountState.REMOVED) {
                if (!account.isApplied() && Objects.equals(account.getGeneration(), tracker.currentGeneration())) {
                    // The old home is still in the copy: a start over gets a fresh one
                    backend.apply(tracker, CopyAccounts.Action.REMOVE, account.getUsername(), null, null);
                }
                account.setPassword(aesUtil.encrypt(ProxmoxService.newPassword()));
            }
            account = provision(account, tracker, backend);
            if (created) {
                audit(CREATED, account, tracker, user.getUsername(), "Made on first access");
            } else if (wasLocked) {
                audit(UNLOCKED, account, tracker, user.getUsername(), "Can use the copy again");
            }
            return login(account);
        }
    }

    /** A new row with a free name, saved before anything runs in the copy so the name stays this player's. */
    private LabAccount reserve(LabTracker tracker, User user, int maxName) {
        synchronized (trackerLocks[Math.floorMod(tracker.getId().hashCode(), STRIPES)]) {
            for (int attempt = 0; attempt < 3; attempt++) {
                String username = freeName(tracker.getId(), user.getUsername(), maxName);
                try {
                    return repository.saveAndFlush(LabAccount.builder()
                            .trackerId(tracker.getId())
                            .userId(user.getId())
                            .username(username)
                            .password(aesUtil.encrypt(ProxmoxService.newPassword()))
                            .generation(tracker.currentGeneration())
                            .state(LabAccountState.ACTIVE)
                            .applied(false)
                            .build());
                } catch (DataIntegrityViolationException e) {
                    // Another instance took the name or made this player's row first
                    Optional<LabAccount> mine = repository.findByTrackerIdAndUserId(tracker.getId(), user.getId());
                    if (mine.isPresent()) {
                        return mine.get();
                    }
                }
            }
            throw new IllegalStateException("Could not pick a login name for " + user.getUsername());
        }
    }

    private String freeName(String trackerId, String playerName, int maxName) {
        String base = loginName(playerName, maxName);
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
        String cleaned = (playerName == null ? "" : playerName).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-").replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
        if (cleaned.isEmpty()) {
            cleaned = "player";
        }
        String name = PREFIX + cleaned;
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
        backend.apply(tracker, CopyAccounts.Action.ADD, account.getUsername(), aesUtil.decrypt(account.getPassword()), group);
        account.setApplied(true);
        return repository.save(account);
    }

    /** Teammates share a group and its folder; the solo and shared copies have none. */
    static String groupFor(LabTracker tracker) {
        return tracker.getLabOwner() != null && !tracker.isShared() && !tracker.isSolo() ? TEAM_GROUP : null;
    }

    private Login login(LabAccount account) {
        return new Login(account.getUsername(), aesUtil.decrypt(account.getPassword()));
    }

    // --- Access changes ------------------------------------------------------------------------------------------

    @TransactionalEventListener(fallbackExecution = true)
    public void onAccessChanged(PlayerAccessChangedEvent event) {
        later(event.everyone() ? ignored -> sweep() : ignored -> event.userIds().forEach(this::reconcile));
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onCopyStarted(CopyStartedEvent event) {
        later(ignored -> sync(event.trackerId()));
    }

    private void later(Consumer<Void> job) {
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
        userIds.forEach(this::reconcile);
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

    /** The copy and the player as they are now, read in one transaction. */
    private Seen look(LabAccount account) {
        return readOnly.execute(status -> {
            LabTracker tracker = trackers.findById(account.getTrackerId()).orElse(null);
            User user = users.findById(account.getUserId()).orElse(null);
            boolean plays = tracker != null && user != null && currentUser.playsIn(user, tracker);
            return new Seen(tracker, user, plays);
        });
    }

    private void reconcile(LabAccount snapshot) {
        synchronized (lockFor(snapshot.getTrackerId(), snapshot.getUserId())) {
            LabAccount account = repository.findById(snapshot.getId()).orElse(null);
            if (account == null || account.getState() == LabAccountState.REMOVED) {
                return;
            }
            Seen seen = look(account);
            if (seen.tracker() == null || seen.tracker().getLabStatus() == LabStatus.DELETED || seen.user() == null) {
                repository.delete(account);
                return;
            }
            if (account.getState() == LabAccountState.ACTIVE && !seen.plays()) {
                lock(account, seen.tracker(), seen.user().getUsername());
            } else if (account.getState() == LabAccountState.LOCKED && seen.plays()) {
                unlock(account, seen.tracker(), seen.user().getUsername());
            }
        }
    }

    private void lock(LabAccount account, LabTracker tracker, String player) {
        account.setState(LabAccountState.LOCKED);
        account.setLockedAt(LocalDateTime.now());
        account.setApplied(false);
        Applied applied = apply(repository.save(account), tracker, CopyAccounts.Action.LOCK);
        audit(LOCKED, applied.account(), tracker, player, "Can no longer use the copy; " + applied.outcome());
    }

    private void unlock(LabAccount account, LabTracker tracker, String player) {
        account.setState(LabAccountState.ACTIVE);
        account.setLockedAt(null);
        account.setApplied(false);
        account = repository.save(account);
        String outcome;
        Optional<CopyAccounts> backend = backendFor(tracker);
        if (backend.isPresent() && backend.get().running(tracker)) {
            try {
                provision(account, tracker, backend.get());
                outcome = "unlocked in the copy";
            } catch (CopyAccounts.Failed e) {
                outcome = "made again on next access (" + e.getMessage() + ")";
            }
        } else {
            outcome = "made again on next access";
        }
        audit(UNLOCKED, account, tracker, player, "Can use the copy again; " + outcome);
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
        Optional<CopyAccounts> backend = backendFor(tracker);
        if (backend.isEmpty() || !backend.get().running(tracker)) {
            return new Applied(account, "done in the copy when it runs again");
        }
        try {
            backend.get().apply(tracker, action, account.getUsername(), null, null);
            account.setApplied(true);
            return new Applied(repository.save(account), action == CopyAccounts.Action.LOCK
                    ? "locked and signed out in the copy" : "removed from the copy");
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
        synchronized (lockFor(snapshot.getTrackerId(), snapshot.getUserId())) {
            LabAccount account = repository.findById(snapshot.getId()).orElse(null);
            if (account == null) {
                return;
            }
            Seen seen = look(account);
            if (seen.tracker() == null || seen.tracker().getLabStatus() == LabStatus.DELETED || seen.user() == null) {
                repository.delete(account);
                return;
            }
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
                        unlock(account, tracker, seen.user().getUsername());
                    } else if (current && !account.isApplied()) {
                        apply(account, tracker, CopyAccounts.Action.LOCK);
                    }
                }
                case ACTIVE -> {
                    if (!seen.plays()) {
                        lock(account, tracker, seen.user().getUsername());
                    } else if (!current || !account.isApplied()) {
                        backendFor(tracker).filter(backend -> backend.running(tracker))
                                .ifPresent(backend -> provision(account, tracker, backend));
                    }
                }
            }
        }
    }

    private void audit(String action, LabAccount account, LabTracker tracker, String player, String detail) {
        String lab = tracker.getLabStarted() != null ? tracker.getLabStarted().getName() : tracker.getId();
        auditService.record(action, "LAB_TRACKER", tracker.getId(), lab,
                tracker.getLabOwner() != null ? tracker.getLabOwner().getId() : null,
                account.getUsername() + " (" + player + "): " + detail);
    }
}
