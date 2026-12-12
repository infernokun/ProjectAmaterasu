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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class HubDirectorySyncTest {
    private UserRepository users;
    private TeamRepository teams;
    private FakeDirectory directory;
    private HubDirectorySync sync;
    private final Map<String, User> accounts = new LinkedHashMap<>();
    private final List<Team> siteTeams = new ArrayList<>();

    /** lldap in memory: ids lower case, emails and group names unique. */
    static class FakeDirectory extends HubLdapClient {
        final Map<String, DirectoryUser> entries = new LinkedHashMap<>();
        final Map<String, String> passwords = new HashMap<>();
        final Map<Integer, String> groupNames = new LinkedHashMap<>();
        final Map<Integer, Set<String>> members = new HashMap<>();
        int passwordSets;
        boolean down;
        boolean groupsDown;
        private int nextGroup = 1;

        FakeDirectory() {
            super(null, "http://hub-ldap:17170", "ldap://hub-ldap:3890", "dc=event,dc=internal", "admin-secret");
            entries.put("admin", new DirectoryUser("admin", "", "Administrator", Set.of("lldap_admin")));
            int admins = createGroup("lldap_admin");
            members.get(admins).add("admin");
        }

        private void up() {
            if (down) {
                throw new HubLdapException("Could not reach lldap");
            }
        }

        private DirectoryUser withGroups(DirectoryUser entry) {
            Set<String> groups = new TreeSet<>();
            members.forEach((group, ids) -> {
                if (ids.contains(entry.id())) {
                    groups.add(groupNames.get(group));
                }
            });
            return new DirectoryUser(entry.id(), entry.email(), entry.displayName(), groups);
        }

        Set<String> groupsOf(String id) {
            return withGroups(entries.get(id)).groups();
        }

        @Override
        public Optional<DirectoryUser> user(String id) {
            up();
            return Optional.ofNullable(entries.get(id)).map(this::withGroups);
        }

        @Override
        public List<DirectoryUser> users() {
            up();
            return entries.values().stream().map(this::withGroups).toList();
        }

        @Override
        public List<DirectoryGroup> groups() {
            up();
            List<DirectoryGroup> out = new ArrayList<>();
            groupNames.forEach((id, name) -> out.add(new DirectoryGroup(id, name, Set.copyOf(members.get(id)))));
            return out;
        }

        private void emailFree(String id, String email) {
            if (entries.values().stream().anyMatch(other -> !other.id().equals(id) && other.email().equalsIgnoreCase(email))) {
                throw new HubLdapException("UNIQUE constraint failed: users.lowercase_email");
            }
        }

        @Override
        public void createUser(String id, String email, String displayName) {
            up();
            if (entries.containsKey(id)) {
                throw new HubLdapException("UNIQUE constraint failed: users.user_id");
            }
            emailFree(id, email);
            entries.put(id, new DirectoryUser(id, email, displayName, Set.of()));
        }

        @Override
        public void updateUser(String id, String email, String displayName) {
            up();
            emailFree(id, email);
            entries.put(id, new DirectoryUser(id, email, displayName, Set.of()));
        }

        @Override
        public void deleteUser(String id) {
            up();
            entries.remove(id);
            passwords.remove(id);
            members.values().forEach(ids -> ids.remove(id));
        }

        @Override
        public int createGroup(String name) {
            up();
            int id = nextGroup++;
            groupNames.put(id, name);
            members.put(id, new LinkedHashSet<>());
            return id;
        }

        @Override
        public void deleteGroup(int groupId) {
            up();
            groupNames.remove(groupId);
            members.remove(groupId);
        }

        @Override
        public void addToGroup(String id, int groupId) {
            up();
            if (groupsDown) {
                throw new HubLdapException("lldap answered HTTP 500");
            }
            if (!members.get(groupId).add(id)) {
                throw new HubLdapException("UNIQUE constraint failed: memberships.user_id, memberships.group_id");
            }
        }

        @Override
        public void removeFromGroup(String id, int groupId) {
            up();
            members.get(groupId).remove(id);
        }

        @Override
        public void setPassword(String id, String password) {
            up();
            passwords.put(id, password);
            passwordSets++;
        }

        @Override
        public boolean canBind(String id, String password) {
            up();
            return password.equals(passwords.get(id));
        }
    }

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        teams = mock(TeamRepository.class);
        when(users.findById(anyString())).thenAnswer(call -> Optional.ofNullable(accounts.get(call.<String>getArgument(0))));
        when(users.findAll()).thenAnswer(call -> new ArrayList<>(accounts.values()));
        when(teams.findByLabIdIsNullOrderByNameAsc()).thenAnswer(call -> new ArrayList<>(siteTeams));
        directory = new FakeDirectory();
        sync = new HubDirectorySync(users, teams, directory, "event.internal", Runnable::run);
    }

    private User account(String username, Role role, Team team) {
        User user = new User(username, "{bcrypt}");
        user.setId("id-" + username);
        user.setRole(role);
        user.setTeam(team);
        accounts.put(user.getId(), user);
        return user;
    }

    private Team team(String name) {
        Team team = Team.builder().name(name).build();
        team.setId("team-id-" + name);
        siteTeams.add(team);
        return team;
    }

    private void signIn(User user, String password) {
        sync.onSync(HubSyncEvent.withPassword(user.getId(), password));
    }

    @Test
    void signInMakesTheUserWithPasswordAndGroups() {
        Team red = team("Red Team!");
        User ana = account("Ana", Role.MEMBER, red);
        ana.setDisplayName("Ana Lopez");

        signIn(ana, "correct-horse");

        DirectoryUser entry = directory.entries.get("ana");
        assertThat(entry.email()).isEqualTo("ana@event.internal");
        assertThat(entry.displayName()).isEqualTo("Ana Lopez");
        assertThat(directory.passwords).containsEntry("ana", "correct-horse");
        assertThat(directory.groupsOf("ana")).containsExactlyInAnyOrder("players", "team-red-team");
    }

    @Test
    void aWorkingPasswordIsNotSetAgain() {
        User ana = account("ana", Role.MEMBER, null);
        signIn(ana, "correct-horse");
        signIn(ana, "correct-horse");
        assertThat(directory.passwordSets).isEqualTo(1);

        signIn(ana, "battery-staple");
        assertThat(directory.passwordSets).isEqualTo(2);
        assertThat(directory.passwords).containsEntry("ana", "battery-staple");
    }

    @Test
    void staffGetTheStaffGroupAndLoseItWithTheRole() {
        User fay = account("fay", Role.FACILITATOR, null);
        signIn(fay, "correct-horse");
        assertThat(directory.groupsOf("fay")).containsExactlyInAnyOrder("players", "event-staff");

        fay.setRole(Role.MEMBER);
        sync.onSync(HubSyncEvent.of(fay.getId()));
        assertThat(directory.groupsOf("fay")).containsExactly("players");
        assertThat(HubDirectorySync.groups(account("tam", Role.TEAM_ADMIN, null))).containsExactly("players");
    }

    @Test
    void teamMovesFollowTheAccount() {
        Team red = team("Red");
        Team blue = team("Blue");
        User ana = account("ana", Role.MEMBER, red);
        signIn(ana, "correct-horse");

        ana.setTeam(blue);
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        assertThat(directory.groupsOf("ana")).containsExactlyInAnyOrder("players", "team-blue");

        ana.setTeam(null);
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        assertThat(directory.groupsOf("ana")).containsExactly("players");
    }

    @Test
    void labTeamsAreNotDirectoryGroups() {
        Team labTeam = Team.builder().name("Lab crew").labId("room-1").build();
        assertThat(HubDirectorySync.teamGroup(labTeam)).isNull();
        assertThat(HubDirectorySync.teamGroup(Team.builder().name("チーム").build())).isNull();
        assertThat(HubDirectorySync.slug("  Red -- Team 2 ")).isEqualTo("red-team-2");
    }

    @Test
    void withoutAPasswordNobodyIsMade() {
        User ana = account("ana", Role.MEMBER, null);
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        sync.reconcile();
        assertThat(directory.entries).doesNotContainKey("ana");
    }

    @Test
    void disabledAndDeletedAccountsAreRemoved() {
        User ana = account("ana", Role.MEMBER, null);
        User ben = account("ben", Role.MEMBER, null);
        signIn(ana, "correct-horse");
        signIn(ben, "correct-horse");

        ana.setDisabled(true);
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        assertThat(directory.entries).doesNotContainKey("ana");

        accounts.remove(ben.getId());
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ben.getId()));
        assertThat(directory.entries).doesNotContainKey("ben");
        assertThat(directory.entries).containsKey("admin");
    }

    @Test
    void reconcileFixesGroupsAndRemovesStrangersButLeavesOthersAlone() {
        Team red = team("Red");
        User ana = account("ana", Role.MEMBER, null);
        signIn(ana, "correct-horse");
        // Changed while the directory was not listening
        ana.setTeam(red);
        ana.setRole(Role.ADMIN);
        ana.setDisplayName("Ana L");
        // A player whose account is gone, and accounts the sync does not own
        directory.createUser("ghost", "ghost@event.internal", "ghost");
        directory.addToGroup("ghost", directory.groups().stream().filter(g -> g.name().equals("players")).findFirst().orElseThrow().id());
        directory.createUser("hub-bind", "hub-bind@event.internal", "bind");
        directory.createUser("manual", "manual@event.internal", "manual");
        int stale = directory.createGroup("team-old");

        sync.reconcile();

        assertThat(directory.entries).containsKeys("ana", "admin", "hub-bind", "manual").doesNotContainKey("ghost");
        assertThat(directory.groupsOf("ana")).containsExactlyInAnyOrder("players", "event-staff", "team-red");
        assertThat(directory.entries.get("ana").displayName()).isEqualTo("Ana L");
        assertThat(directory.groupNames).doesNotContainKey(stale).containsValue("lldap_admin");
        assertThat(directory.groupsOf("admin")).containsExactly("lldap_admin");
    }

    @Test
    void anEntryItDoesNotManageIsNeverTakenOver() {
        directory.createUser("ops", "ops@example.org", "Operations");
        int admins = directory.groups().stream().filter(g -> g.name().equals("lldap_admin")).findFirst().orElseThrow().id();
        directory.addToGroup("ops", admins);
        directory.setPassword("ops", "their-own");
        User ops = account("ops", Role.MEMBER, null);
        ops.setDisplayName("Not Ops");

        signIn(ops, "player-password");
        sync.onAccessChanged(PlayerAccessChangedEvent.of(ops.getId()));
        sync.reconcile();

        assertThat(directory.passwords).containsEntry("ops", "their-own");
        assertThat(directory.entries.get("ops").email()).isEqualTo("ops@example.org");
        assertThat(directory.entries.get("ops").displayName()).isEqualTo("Operations");
        assertThat(directory.groupsOf("ops")).containsExactly("lldap_admin");
    }

    @Test
    void anEntryThatCouldNotBeMarkedAsManagedIsUndone() {
        User ana = account("ana", Role.MEMBER, null);
        directory.groupsDown = true;
        signIn(ana, "correct-horse");
        assertThat(directory.entries).doesNotContainKey("ana");

        directory.groupsDown = false;
        signIn(ana, "correct-horse");
        assertThat(directory.groupsOf("ana")).containsExactly("players");
        assertThat(directory.passwords).containsEntry("ana", "correct-horse");
    }

    @Test
    void reservedAndUnusableNamesAreSkipped() {
        User admin = account("admin", Role.ADMIN, null);
        User spaced = account("bad name", Role.MEMBER, null);
        signIn(admin, "correct-horse");
        signIn(spaced, "correct-horse");
        assertThat(directory.passwords).isEmpty();
        assertThat(directory.entries).containsOnlyKeys("admin");
        assertThat(sync.directoryId("Amaterasu_Admin")).isEqualTo("amaterasu_admin");
        assertThat(sync.directoryId("hub-bind")).isNull();
        assertThat(sync.directoryId("ana,ou=x")).isNull();
    }

    @Test
    void aTakenEmailFallsBackToTheMadeUpOne() {
        User ana = account("ana", Role.MEMBER, null);
        ana.setEmail("shared@example.org");
        User ben = account("ben", Role.MEMBER, null);
        ben.setEmail("Shared@example.org");
        signIn(ana, "correct-horse");
        signIn(ben, "correct-horse");
        assertThat(directory.entries.get("ana").email()).isEqualTo("shared@example.org");
        assertThat(directory.entries.get("ben").email()).isEqualTo("ben@event.internal");
        sync.reconcile();
        assertThat(directory.entries.get("ben").email()).isEqualTo("ben@event.internal");
    }

    @Test
    void aDirectoryThatIsDownFailsNothing() {
        User ana = account("ana", Role.MEMBER, null);
        directory.down = true;
        assertThatCode(() -> {
            signIn(ana, "correct-horse");
            sync.onAccessChanged(PlayerAccessChangedEvent.all());
            sync.scheduled();
        }).doesNotThrowAnyException();

        directory.down = false;
        signIn(ana, "correct-horse");
        sync.retryDue(Instant.now().plus(Duration.ofMinutes(1)));
        assertThat(directory.passwords).containsEntry("ana", "correct-horse");
    }

    @Test
    void aPasswordSyncThatFailsIsTriedAgainLater() {
        User ana = account("ana", Role.MEMBER, null);
        directory.down = true;
        signIn(ana, "correct-horse");
        assertThat(sync.retriesWaiting()).isEqualTo(1);
        // Not before it is due, and not while the directory is still down
        sync.retryDue(Instant.now());
        sync.retryDue(Instant.now().plus(Duration.ofMinutes(1)));
        assertThat(directory.entries).doesNotContainKey("ana");
        assertThat(sync.retriesWaiting()).isEqualTo(1);

        directory.down = false;
        sync.retryDue(Instant.now().plus(Duration.ofMinutes(10)));
        assertThat(directory.passwords).containsEntry("ana", "correct-horse");
        assertThat(sync.retriesWaiting()).isZero();
    }

    @Test
    void retriesGiveUpAndKeepOnlyTheNewestPassword() {
        User ana = account("ana", Role.MEMBER, null);
        directory.down = true;
        signIn(ana, "old-password");
        signIn(ana, "new-password");
        Instant later = Instant.now();
        for (int i = 0; i < HubDirectorySync.RETRIES + 2; i++) {
            later = later.plus(Duration.ofHours(1));
            sync.retryDue(later);
        }
        assertThat(sync.retriesWaiting()).isZero();

        signIn(ana, "old-password");
        signIn(ana, "new-password");
        directory.down = false;
        sync.retryDue(later.plus(Duration.ofHours(1)));
        assertThat(directory.passwords).containsEntry("ana", "new-password");
    }

    @Test
    void turnedOffItNeverCallsTheDirectory() {
        HubLdapClient client = mock(HubLdapClient.class);
        HubDirectorySync off = new HubDirectorySync(users, teams, client, "event.internal", null);
        User ana = account("ana", Role.MEMBER, null);
        off.onSync(HubSyncEvent.withPassword(ana.getId(), "correct-horse"));
        off.onAccessChanged(PlayerAccessChangedEvent.of(ana.getId()));
        off.onAccessChanged(PlayerAccessChangedEvent.all());
        off.scheduled();
        verifyNoInteractions(client);
    }

    @Test
    void anEmptyAdminPasswordTurnsItOff() {
        HubLdapClient client = new HubLdapClient(null, "http://hub-ldap:17170", "ldap://hub-ldap:3890", "dc=event,dc=internal", "");
        HubDirectorySync off = new HubDirectorySync(users, teams, client, true, "event.internal");
        assertThat(off.enabled()).isFalse();
        off.close();
    }

    @Test
    void aNameTheDirectoryHoldsButDoesNotManageIsTaken() {
        directory.entries.put("carol", new DirectoryUser("carol", "carol@example.org", "Carol", Set.of()));
        User dan = account("dan", Role.MEMBER, null);
        signIn(dan, "correct-horse");

        assertThat(sync.takenInDirectory("Carol")).isTrue();
        assertThat(sync.takenInDirectory("admin")).isTrue();
        assertThat(sync.takenInDirectory("dan")).isFalse();
        assertThat(sync.takenInDirectory("erin")).isFalse();
    }

    @Test
    void anUnreachableDirectoryOrATurnedOffSyncTakesNoName() {
        directory.entries.put("carol", new DirectoryUser("carol", "carol@example.org", "Carol", Set.of()));
        HubLdapClient client = mock(HubLdapClient.class);
        assertThat(new HubDirectorySync(users, teams, client, "event.internal", null).takenInDirectory("carol")).isFalse();
        verifyNoInteractions(client);

        directory.down = true;
        assertThat(sync.takenInDirectory("carol")).isFalse();
        directory.down = false;
        // Not asked again while the directory counts as down
        assertThat(sync.takenInDirectory("carol")).isFalse();
    }

    @Test
    void theEventNeverShowsThePassword() {
        assertThat(HubSyncEvent.withPassword("id-ana", "correct-horse").toString()).doesNotContain("correct-horse");
    }
}
