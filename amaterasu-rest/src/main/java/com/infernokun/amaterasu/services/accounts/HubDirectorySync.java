package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.services.alt.HubLdapClient;
import com.infernokun.amaterasu.services.alt.HubLdapClient.DirectoryGroup;
import com.infernokun.amaterasu.services.alt.HubLdapClient.DirectoryUser;
import com.infernokun.amaterasu.services.alt.HubLdapClient.HubLdapException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Keeps the event directory (lldap, behind the player services) in step with Amaterasu's accounts, so players use the
 * same name and password there. A user is made, and their password set, when Amaterasu has the password in hand:
 * sign in, registration, an admin creating the account or resetting its password, a password change. Groups follow
 * the account: players for all, event-staff for staff, team-&lt;slug&gt; for the site team. Disabled and deleted
 * accounts are removed. A pass every few minutes puts groups right and removes entries Amaterasu no longer has; it
 * cannot set passwords, so accounts that have not signed in since the sync was turned on are not in the directory
 * yet. Everything runs on one background thread; the directory being down never fails a request here.
 */
@Service
public class HubDirectorySync {
    private static final Logger LOGGER = LoggerFactory.getLogger(HubDirectorySync.class);
    public static final String PLAYERS = "players";
    public static final String STAFF = "event-staff";
    public static final String TEAM_PREFIX = "team-";
    /** The directory's own accounts; lldap's own groups are never owned here either. */
    static final Set<String> RESERVED = Set.of("admin", "hub-bind", "hub-admin");
    static final Set<Role> STAFF_ROLES = EnumSet.of(Role.ADMIN, Role.CREATOR, Role.FACILITATOR);
    // lldap takes nearly anything, but the player services put the id in a DN and a login form
    private static final Pattern ID = Pattern.compile("[a-z0-9._-]{1,64}");
    /** A sync that carries a password and fails is tried again this many times, waiting twice as long each time. */
    static final int RETRIES = 8;
    static final Duration FIRST_WAIT = Duration.ofSeconds(30);
    static final Duration MAX_WAIT = Duration.ofMinutes(5);
    /** After lldap did not answer, password syncs wait this long before trying it again, instead of timing out. */
    static final Duration DOWN_FOR = Duration.ofSeconds(30);

    private final UserRepository users;
    private final TeamRepository teams;
    private final HubLdapClient client;
    private final boolean enabled;
    private final String emailDomain;
    private final Executor runner;
    private final AtomicBoolean reconcileQueued = new AtomicBoolean();
    private final Set<String> skipped = ConcurrentHashMap.newKeySet();
    /** The password is held only until the retry runs or runs out. */
    private record Retry(String password, int attempt, Instant due) {
        @Override
        public String toString() {
            return "Retry[attempt=" + attempt + ", due=" + due + "]";
        }
    }
    private final Map<String, Retry> retries = new ConcurrentHashMap<>();
    private volatile Instant downUntil = Instant.EPOCH;

    @Autowired
    public HubDirectorySync(UserRepository users, TeamRepository teams, HubLdapClient client,
                            @Value("${amaterasu.hub-ldap.sync:false}") boolean sync,
                            @Value("${amaterasu.hub-ldap.email-domain:event.internal}") String emailDomain) {
        this(users, teams, client, emailDomain, active(sync, client) ? thread() : null);
    }

    /** Off when runner is null. */
    HubDirectorySync(UserRepository users, TeamRepository teams, HubLdapClient client, String emailDomain,
                     Executor runner) {
        this.users = users;
        this.teams = teams;
        this.client = client;
        this.enabled = runner != null;
        this.emailDomain = emailDomain == null || emailDomain.isBlank() ? "event.internal" : emailDomain.trim();
        this.runner = runner;
        if (enabled) {
            LOGGER.info("Directory sync is on");
        }
    }

    private static boolean active(boolean sync, HubLdapClient client) {
        if (sync && !client.configured()) {
            LOGGER.warn("HUB_LDAP_SYNC is on but HUB_LDAP_ADMIN_PASSWORD is empty; the directory is not kept in step");
        }
        return sync && client.configured();
    }

    private static ExecutorService thread() {
        return Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "hub-ldap-sync");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void close() {
        if (runner instanceof ExecutorService service) {
            service.shutdownNow();
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * Whether the directory already has an entry by this name that it does not manage (made by hand, or one of its
     * own), so a new account must not take the name. False when the sync is off, and when the directory cannot be
     * asked: the sync never adopts such an entry, so the account just stays out of the directory.
     */
    public boolean takenInDirectory(String username) {
        if (!enabled) {
            return false;
        }
        String id = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        if (RESERVED.contains(id)) {
            return true;
        }
        if (!ID.matcher(id).matches() || Instant.now().isBefore(downUntil)) {
            return false;
        }
        try {
            return client.user(id).filter(entry -> !owned(entry)).isPresent();
        } catch (HubLdapException e) {
            if (e.unreachable()) {
                downUntil = Instant.now().plus(DOWN_FOR);
            }
            LOGGER.warn("Could not ask the directory whether {} is free: {}", id, e.getMessage());
            return false;
        }
    }

    // --- Triggers ------------------------------------------------------------------------------------------------

    @TransactionalEventListener(fallbackExecution = true)
    public void onSync(HubSyncEvent event) {
        if (enabled) {
            Instant now = Instant.now();
            event.userIds().forEach(userId -> submit(() -> sync(userId, event.password(), 0, now)));
        }
    }

    /** Password syncs that failed, tried again when due. */
    @Scheduled(fixedDelayString = "${amaterasu.hub-ldap.retry-ms:15000}", initialDelay = 15000)
    public void retryDue() {
        if (enabled) {
            retryDue(Instant.now());
        }
    }

    void retryDue(Instant now) {
        retries.forEach((userId, retry) -> {
            if (!retry.due().isAfter(now) && retries.remove(userId, retry)) {
                submit(() -> sync(userId, retry.password(), retry.attempt(), now));
            }
        });
    }

    int retriesWaiting() {
        return retries.size();
    }

    /**
     * A sync with the password kept for another try when the directory fails it: the password exists only in this
     * event, so a sign in while lldap is down would otherwise leave the player out until they sign in again.
     */
    private void sync(String userId, String password, int attempt, Instant now) {
        if (password == null) {
            sync(userId, null);
            return;
        }
        if (now.isBefore(downUntil)) {
            later(userId, password, attempt, downUntil);
            return;
        }
        try {
            sync(userId, password);
            retries.remove(userId);
        } catch (HubLdapException e) {
            if (e.unreachable()) {
                downUntil = now.plus(DOWN_FOR);
            }
            if (attempt + 1 >= RETRIES) {
                LOGGER.warn("Directory sync of {} gave up after {} tries: {}", userId, RETRIES, e.getMessage());
                retries.remove(userId);
                return;
            }
            Duration wait = FIRST_WAIT.multipliedBy(1L << Math.min(attempt, 10));
            later(userId, password, attempt + 1, now.plus(wait.compareTo(MAX_WAIT) > 0 ? MAX_WAIT : wait));
            LOGGER.warn("Directory sync of {} failed, trying again: {}", userId, e.getMessage());
        }
    }

    private void later(String userId, String password, int attempt, Instant due) {
        // A newer password for the same account replaces an older one waiting
        retries.put(userId, new Retry(password, attempt, due));
    }

    /** Team moves, removals, disables and deletes. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onAccessChanged(PlayerAccessChangedEvent event) {
        if (!enabled) {
            return;
        }
        if (event.everyone()) {
            reconcileSoon();
        } else {
            event.userIds().forEach(userId -> submit(() -> sync(userId, null)));
        }
    }

    @Scheduled(fixedDelayString = "${amaterasu.hub-ldap.reconcile-ms:300000}", initialDelay = 20000)
    public void scheduled() {
        if (enabled) {
            reconcileSoon();
        }
    }

    void reconcileSoon() {
        if (reconcileQueued.compareAndSet(false, true)) {
            submit(() -> {
                reconcileQueued.set(false);
                reconcile();
            });
        }
    }

    private void submit(Runnable job) {
        try {
            runner.execute(() -> {
                try {
                    job.run();
                } catch (RuntimeException e) {
                    LOGGER.warn("Directory sync: {}", e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            // Shutting down
        }
    }

    // --- One account ---------------------------------------------------------------------------------------------

    /** Brings one account's entry in line; the password, when given, is set unless it already works. */
    void sync(String userId, String password) {
        User user = users.findById(userId).orElse(null);
        if (user == null) {
            // Deleted: the full pass removes entries with no account
            reconcile();
            return;
        }
        String id = directoryId(user.getUsername());
        if (id == null) {
            return;
        }
        Optional<DirectoryUser> entry = client.user(id);
        if (!user.isEnabled()) {
            if (entry.isPresent() && owned(entry.get())) {
                client.deleteUser(id);
                LOGGER.info("Directory user {} removed: account disabled", id);
            }
            return;
        }
        if (entry.isPresent() && !owned(entry.get())) {
            // Someone else's entry (made by hand, or a service's): never adopted
            if (skipped.add("foreign:" + id)) {
                LOGGER.warn("Directory sync skips account {}: the directory has an entry by that name it does not manage", id);
            }
            return;
        }
        if (entry.isEmpty() && password == null) {
            // Made at their next sign in, when the password is known
            return;
        }
        if (entry.isEmpty()) {
            DirectoryUser created = create(id, user);
            try {
                // The players group first: it is what marks the entry as managed here
                memberships(created, user, groupIds());
            } catch (HubLdapException e) {
                try {
                    client.deleteUser(id);
                } catch (HubLdapException again) {
                    LOGGER.warn("Directory user {} was made but not marked as managed; remove it by hand: {}", id, again.getMessage());
                }
                throw e;
            }
            client.setPassword(id, password);
            LOGGER.info("Directory password set for {}", id);
            return;
        }
        DirectoryUser current = profile(entry.get(), user);
        if (password != null && !client.canBind(id, password)) {
            client.setPassword(id, password);
            LOGGER.info("Directory password set for {}", id);
        }
        memberships(current, user, groupIds());
    }

    // --- Full pass -----------------------------------------------------------------------------------------------

    /** Groups put right, entries of deleted or disabled accounts removed, team groups of gone teams deleted. */
    synchronized void reconcile() {
        Map<String, User> accounts = new HashMap<>();
        for (User user : users.findAll()) {
            String id = directoryId(user.getUsername());
            if (id != null) {
                accounts.put(id, user);
            }
        }
        Map<String, Integer> ids = groupIds();
        int removed = 0;
        for (DirectoryUser entry : client.users()) {
            if (RESERVED.contains(entry.id()) || !owned(entry)) {
                continue;
            }
            User user = accounts.get(entry.id());
            try {
                if (user == null || !user.isEnabled()) {
                    client.deleteUser(entry.id());
                    removed++;
                    LOGGER.info("Directory user {} removed: {}", entry.id(), user == null ? "no such account" : "account disabled");
                } else {
                    memberships(profile(entry, user), user, ids);
                }
            } catch (HubLdapException e) {
                LOGGER.warn("Directory user {}: {}", entry.id(), e.getMessage());
            }
        }
        Set<String> teamGroups = new HashSet<>();
        for (Team team : teams.findByLabIdIsNullOrderByNameAsc()) {
            String group = teamGroup(team);
            if (group != null) {
                teamGroups.add(group);
            }
        }
        for (Map.Entry<String, Integer> group : ids.entrySet()) {
            if (group.getKey().startsWith(TEAM_PREFIX) && !teamGroups.contains(group.getKey())) {
                try {
                    client.deleteGroup(group.getValue());
                    LOGGER.info("Directory group {} removed: no such team", group.getKey());
                } catch (HubLdapException e) {
                    LOGGER.warn("Directory group {}: {}", group.getKey(), e.getMessage());
                }
            }
        }
        if (removed > 0) {
            LOGGER.info("Directory pass removed {} {}", removed, removed == 1 ? "user" : "users");
        }
    }

    // --- Pieces --------------------------------------------------------------------------------------------------

    private DirectoryUser create(String id, User user) {
        String email = email(user, id);
        String name = displayName(user);
        try {
            client.createUser(id, email, name);
        } catch (HubLdapException e) {
            if (!e.emailTaken() || email.equals(fallbackEmail(id))) {
                throw e;
            }
            email = fallbackEmail(id);
            client.createUser(id, email, name);
        }
        LOGGER.info("Directory user {} created", id);
        return new DirectoryUser(id, email, name, Set.of());
    }

    /** Display name and email as Amaterasu has them; the made-up email stands in when theirs is taken. */
    private DirectoryUser profile(DirectoryUser entry, User user) {
        String email = email(user, entry.id());
        String name = displayName(user);
        boolean emailOk = entry.email().equalsIgnoreCase(email) || entry.email().equalsIgnoreCase(fallbackEmail(entry.id()));
        if (emailOk && entry.displayName().equals(name)) {
            return entry;
        }
        String target = emailOk ? entry.email() : email;
        try {
            client.updateUser(entry.id(), target, name);
        } catch (HubLdapException e) {
            if (!e.emailTaken()) {
                throw e;
            }
            target = fallbackEmail(entry.id());
            client.updateUser(entry.id(), target, name);
        }
        return new DirectoryUser(entry.id(), target, name, entry.groups());
    }

    private void memberships(DirectoryUser entry, User user, Map<String, Integer> ids) {
        Set<String> wanted = groups(user);
        Set<String> has = new HashSet<>();
        for (String group : entry.groups()) {
            String name = group.toLowerCase(Locale.ROOT);
            has.add(name);
            if (ownedGroup(name) && !wanted.contains(name) && ids.containsKey(name)) {
                client.removeFromGroup(entry.id(), ids.get(name));
            }
        }
        for (String group : wanted) {
            if (!has.contains(group)) {
                Integer groupId = ids.get(group);
                if (groupId == null) {
                    groupId = client.createGroup(group);
                    ids.put(group, groupId);
                    LOGGER.info("Directory group {} created", group);
                }
                client.addToGroup(entry.id(), groupId);
            }
        }
    }

    private Map<String, Integer> groupIds() {
        Map<String, Integer> ids = new HashMap<>();
        for (DirectoryGroup group : client.groups()) {
            ids.put(group.name().toLowerCase(Locale.ROOT), group.id());
        }
        return ids;
    }

    /** The groups this account belongs in. */
    static Set<String> groups(User user) {
        Set<String> groups = new LinkedHashSet<>();
        groups.add(PLAYERS);
        if (user.getRole() != null && STAFF_ROLES.contains(user.getRole())) {
            groups.add(STAFF);
        }
        String team = teamGroup(user.getTeam());
        if (team != null) {
            groups.add(team);
        }
        return groups;
    }

    static String teamGroup(Team team) {
        if (team == null || team.isLabTeam() || team.getName() == null) {
            return null;
        }
        String slug = slug(team.getName());
        return slug.isEmpty() ? null : TEAM_PREFIX + slug;
    }

    static String slug(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
    }

    private static boolean owned(DirectoryUser entry) {
        return entry.groups().stream().anyMatch(PLAYERS::equalsIgnoreCase);
    }

    private static boolean ownedGroup(String name) {
        return name.equals(PLAYERS) || name.equals(STAFF) || name.startsWith(TEAM_PREFIX);
    }

    /** The directory's id for a username, or null (logged once) when it cannot be one. */
    String directoryId(String username) {
        String id = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        if (!ID.matcher(id).matches()) {
            if (skipped.add(id)) {
                LOGGER.warn("Directory sync skips account {}: only letters, digits, dots, dashes and underscores", username);
            }
            return null;
        }
        if (RESERVED.contains(id)) {
            if (skipped.add(id)) {
                LOGGER.warn("Directory sync skips account {}: the name is one of the directory's own accounts", id);
            }
            return null;
        }
        return id;
    }

    private String email(User user, String id) {
        String email = user.getEmail();
        return email == null || email.isBlank() ? fallbackEmail(id) : email.trim();
    }

    private String fallbackEmail(String id) {
        return id + "@" + emailDomain;
    }

    private static String displayName(User user) {
        String name = user.getDisplayName();
        return name == null || name.isBlank() ? user.getUsername().trim() : name.trim();
    }
}
