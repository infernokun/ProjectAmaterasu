package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.console.ConsoleSessions;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabAccount;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabAccountState;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.repositories.lab.LabAccountRepository;
import com.infernokun.amaterasu.services.accounts.LabAccountService;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.entity.UserService;
import com.infernokun.amaterasu.services.entity.ctf.LabTeamService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Each player's own login on a shared copy: made on first access by a player in the lab's session, kept across fresh
 * deployments, locked when the player loses the copy and unlocked when they get it back, removed on start over.
 * Staff keep the shared login. Players here have joined every running lab's session unless a test says otherwise.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PlayerLoginsIntegrationTest extends IntegrationSupport {
    private static final String SHARED = "a7mq-x3vt-9hwp-r2nd";
    private static final String COMPOSE = """
            services:
              bastion:
                image: amaterasu-labs/log-detective:1.2
                labels:
                  amaterasu.bastion: "true"
                  amaterasu.accounts: "true"
            """;

    /** One account action the agent was asked for; the password as sent, to compare runs. */
    record Call(String trackerId, String action, String username, String password, String group) {
    }

    @MockitoBean AgentDockerClient agent;
    @Autowired AESUtil aesUtil;
    @Autowired LabAccountRepository accounts;
    @Autowired LabAccountService labAccountService;
    @Autowired UserService userService;
    @Autowired LabTeamService labTeamService;
    @Autowired ConsoleSessions consoleSessions;

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private User facilitator;
    private RemoteServer server;
    private Lab lab;
    private Room room;
    private Room other;
    private Team red;
    private Team blue;
    private LabTracker redCopy;
    private LabTracker blueCopy;
    /** Running labs whose session every player joins on getting a token. */
    private final List<Room> running = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(agent.accounts(any(), any(), anyString(), anyString(), nullable(String.class), nullable(String.class)))
                .thenAnswer(call -> {
                    LabTracker tracker = call.getArgument(0);
                    calls.add(new Call(tracker.getId(), call.getArgument(2), call.getArgument(3), call.getArgument(4),
                            call.getArgument(5)));
                    return List.of(new AgentDockerClient.AccountResult("bastion", true, 0, "ok"));
                });
        facilitator = user(Role.FACILITATOR, null);
        lab = lab(LabType.DOCKER_COMPOSE, true);
        lab.setComposeContent(COMPOSE);
        lab = labRepository.save(lab);
        server = server(ServerType.DOCKER_HOST, true);
        server.setDockerConnection(DockerConnection.AGENT);
        server = remoteServerRepository.save(server);
        // Own logins are on shared copies: redCopy is this lab's, blueCopy another lab's
        room = roomRepository.save(Room.builder().name(unique("room")).environment(lab)
                .environmentMode(EnvironmentMode.SHARED).teamMode(TeamMode.SITE).labState(LabRunState.RUNNING)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
        running.add(room);
        other = roomRepository.save(Room.builder().name(unique("room")).environment(lab)
                .environmentMode(EnvironmentMode.SHARED).teamMode(TeamMode.SITE).published(false).build());
        red = team();
        blue = team();
        redCopy = running(sharedCopy(room));
        blueCopy = running(sharedCopy(other));
    }

    private LabTracker sharedCopy(Room of) {
        return labTrackerRepository.save(LabTracker.builder().labStarted(lab).roomId(of.getId())
                .labStatus(LabStatus.ACTIVE).remoteServer(server).build());
    }

    /** A team's copy in a lab with a copy per team or player. */
    private LabTracker teamCopy(Team team) {
        running.add(roomRepository.save(Room.builder().name(unique("room")).environment(lab)
                .environmentMode(EnvironmentMode.PER_TEAM).teamMode(TeamMode.SITE).labState(LabRunState.RUNNING).build()));
        return running(tracker(lab, team, LabStatus.ACTIVE, server));
    }

    @Override
    String token(User user) throws Exception {
        running.forEach(lab -> inSession(roomRepository.findById(lab.getId()).orElseThrow(), user));
        return notJoined(user);
    }

    private String notJoined(User user) throws Exception {
        return super.token(user);
    }

    private LabTracker running(LabTracker tracker) {
        DockerServiceInfo bastion = new DockerServiceInfo();
        bastion.setName("copy-bastion-1");
        bastion.setService("bastion");
        bastion.setState("running");
        tracker.setServices(new ArrayList<>(List.of(bastion)));
        tracker.setDockerBastion(new DockerBastion("bastion", "192.168.20.11", 22004, "10.200.3.0/24", "player"));
        tracker.setAccessPassword(aesUtil.encrypt(SHARED));
        tracker.noteContainers("bastion:first");
        return labTrackerRepository.save(tracker);
    }

    private JsonNode access(LabTracker tracker, String token) throws Exception {
        return data(call(get("/api/lab-tracker/" + tracker.getId() + "/access"), token).andExpect(status().isOk()).andReturn());
    }

    private List<Call> calls(String action) {
        return calls.stream().filter(call -> call.action().equals(action)).toList();
    }

    private LabAccount account(LabTracker tracker, User user) {
        return accounts.findByTrackerIdAndUserId(tracker.getId(), user.getId()).orElseThrow();
    }

    @Test
    void aPlayersOwnLoginIsMadeOnFirstAccessAndKept() throws Exception {
        User ana = user(Role.MEMBER, red);
        String token = token(ana);

        JsonNode first = access(redCopy, token);
        assertThat(first.get("personal").asBoolean()).isTrue();
        assertThat(first.get("username").asText()).isEqualTo("p-" + ana.getUsername().toLowerCase());
        assertThat(first.get("password").asText()).isNotBlank().isNotEqualTo(SHARED);
        assertThat(first.get("port").asInt()).isEqualTo(22004);
        assertThat(calls).containsExactly(new Call(redCopy.getId(), "add", first.get("username").asText(),
                first.get("password").asText(), null));

        JsonNode again = access(redCopy, token);
        assertThat(again.get("username").asText()).isEqualTo(first.get("username").asText());
        assertThat(again.get("password").asText()).isEqualTo(first.get("password").asText());
        assertThat(calls).hasSize(1);
        assertThat(account(redCopy, ana).getPassword()).isNotEqualTo(first.get("password").asText());
        assertThat(events(LabAccountService.CREATED, redCopy.getId())).hasSize(1)
                .allSatisfy(event -> assertThat(event.getDetail()).doesNotContain(first.get("password").asText()));
    }

    @Test
    void playersOnASharedCopyEachGetTheirOwnAndNeverSeeAnothers() throws Exception {
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        JsonNode anas = access(redCopy, token(ana));
        String bobsBody = call(get("/api/lab-tracker/" + redCopy.getId() + "/access"), token(bob))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(bobsBody).doesNotContain(anas.get("password").asText()).doesNotContain(anas.get("username").asText())
                .doesNotContain(SHARED);
        String tracker = call(get("/api/lab-tracker/" + redCopy.getId()), token(bob)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(tracker).contains("\"playerLogins\":true").doesNotContain(anas.get("password").asText())
                .doesNotContain("generation").doesNotContain("containersMark");
        // Nobody reads a login on a copy of a lab they cannot see
        call(get("/api/lab-tracker/" + blueCopy.getId() + "/access"), token(bob)).andExpect(status().isForbidden());
    }

    @Test
    void staffKeepTheSharedLogin() throws Exception {
        for (String token : List.of(admin(), token(facilitator))) {
            JsonNode login = access(redCopy, token);
            assertThat(login.get("username").asText()).isEqualTo("player");
            assertThat(login.get("password").asText()).isEqualTo(SHARED);
            assertThat(login.get("personal").asBoolean()).isFalse();
        }
        assertThat(calls).isEmpty();
    }

    @Test
    void copiesWithoutTheLabelKeepTheSharedLogin() throws Exception {
        lab.setComposeContent("services:\n  bastion:\n    image: b:1\n    labels:\n      amaterasu.bastion: \"true\"\n");
        labRepository.save(lab);
        User ana = user(Role.MEMBER, red);
        JsonNode login = access(redCopy, token(ana));
        assertThat(login.get("username").asText()).isEqualTo("player");
        assertThat(login.get("password").asText()).isEqualTo(SHARED);
        assertThat(login.get("personal").asBoolean()).isFalse();
        assertThat(calls).isEmpty();
        assertThat(call(get("/api/lab-tracker/" + redCopy.getId()), token(ana)).andReturn().getResponse()
                .getContentAsString()).contains("\"playerLogins\":false");
    }

    @Test
    void aFreshDeploymentMakesTheLoginAgainWithTheSameDetails() throws Exception {
        User ana = user(Role.MEMBER, red);
        String token = token(ana);
        JsonNode before = access(redCopy, token);

        LabTracker tracker = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        tracker.noteContainers("bastion:rebuilt");
        labTrackerRepository.save(tracker);
        JsonNode after = access(redCopy, token);

        assertThat(after.get("username").asText()).isEqualTo(before.get("username").asText());
        assertThat(after.get("password").asText()).isEqualTo(before.get("password").asText());
        assertThat(calls("add")).hasSize(2).extracting(Call::password).containsOnly(before.get("password").asText());
        assertThat(account(redCopy, ana).getGeneration()).isEqualTo(tracker.currentGeneration());
    }

    @Test
    void aStartMakesLoginsFromAnOlderGenerationAgain() throws Exception {
        User ana = user(Role.MEMBER, red);
        JsonNode login = access(redCopy, token(ana));
        LabTracker tracker = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        tracker.noteContainers("bastion:rebuilt");
        labTrackerRepository.save(tracker);

        labAccountService.sync(redCopy.getId());

        assertThat(calls("add")).hasSize(2).extracting(Call::password).containsOnly(login.get("password").asText());
        assertThat(account(redCopy, ana).getGeneration()).isEqualTo(tracker.currentGeneration());
    }

    @Test
    void aPlayerWhoHasNotJoinedGetsNoLoginOfTheirOwn() throws Exception {
        User ana = user(Role.MEMBER, red);
        String token = notJoined(ana);
        String body = call(get("/api/lab-tracker/" + redCopy.getId() + "/access"), token).andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("Join the lab").doesNotContain(SHARED);
        call(post("/api/lab-tracker/" + redCopy.getId() + "/services/bastion/terminal"), token)
                .andExpect(status().isConflict());
        assertThat(calls).isEmpty();
        assertThat(accounts.findByTrackerId(redCopy.getId())).isEmpty();
    }

    @Test
    void aPausedLabMakesNoNewLoginButKeepsTheOnesItHas() throws Exception {
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        String anas = token(ana);
        String bobs = token(bob);
        JsonNode login = access(redCopy, anas);
        room.setLabState(LabRunState.PAUSED);
        room = roomRepository.save(room);

        assertThat(access(redCopy, anas).get("password").asText()).isEqualTo(login.get("password").asText());
        call(get("/api/lab-tracker/" + redCopy.getId() + "/access"), bobs).andExpect(status().isConflict());
        assertThat(calls).hasSize(1);
    }

    @Test
    void aNewSessionMakesLoginsOnlyForThoseWhoJoinIt() throws Exception {
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        JsonNode anas = access(redCopy, token(ana));
        access(redCopy, token(bob));
        // Stop and Start: the session ends, the copy is deployed fresh
        labSessionService.end(room, "staff", LabSessionEnd.MANUAL, Instant.now());
        labSessionService.begin(room, "staff", Instant.now());
        LabTracker fresh = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        fresh.noteContainers("bastion:second-session");
        labTrackerRepository.save(fresh);

        labAccountService.sync(redCopy.getId());
        assertThat(calls("add")).hasSize(2);

        inSession(room, ana);
        labAccountService.sync(redCopy.getId());
        assertThat(calls("add")).hasSize(3).last().satisfies(call -> {
            assertThat(call.username()).isEqualTo(anas.get("username").asText());
            assertThat(call.password()).isEqualTo(anas.get("password").asText());
        });
        assertThat(account(redCopy, bob).getGeneration()).isNotEqualTo(fresh.currentGeneration());
    }

    @Test
    void aPlayerBannedWhileTheirRequestWaitedGetsNoLogin() throws Exception {
        User ana = user(Role.MEMBER, red);
        join(ana, room);
        token(ana);
        send(put("/api/room/" + room.getId() + "/manage/players/" + ana.getId() + "/status"),
                Map.of("status", "BANNED", "reason", "Shared answers"), token(facilitator)).andExpect(status().isOk());
        assertThatThrownBy(() -> labAccountService.ensure(redCopy, ana)).isInstanceOf(AccessDeniedException.class);
        assertThat(calls).isEmpty();
    }

    @Test
    void concurrentFirstRequestsMakeOneLogin() throws Exception {
        User ana = user(Role.MEMBER, red);
        token(ana);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<LabAccountService.Login>> logins = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                logins.add(pool.submit(() -> {
                    go.await();
                    return labAccountService.ensure(redCopy, ana);
                }));
            }
            go.countDown();
            List<LabAccountService.Login> got = new ArrayList<>();
            for (Future<LabAccountService.Login> login : logins) {
                got.add(login.get(30, TimeUnit.SECONDS));
            }
            assertThat(got).containsOnly(got.getFirst());
        } finally {
            pool.shutdownNow();
        }
        assertThat(calls("add")).hasSize(1);
        assertThat(accounts.findByTrackerId(redCopy.getId())).hasSize(1);
    }

    @Test
    void namesThatCleanUpTheSameGetANumber() throws Exception {
        String name = unique("Ana.");
        User first = named(name);
        User second = named(name.toLowerCase().replace('.', ' '));
        inSession(room, first, second);
        String expected = "p-" + name.toLowerCase().replace('.', '-');
        assertThat(labAccountService.ensure(redCopy, first).username()).isEqualTo(expected);
        assertThat(labAccountService.ensure(redCopy, second).username()).isEqualTo(expected + "2");
        User longName = user(Role.MEMBER, red);
        longName.setUsername("x".repeat(40));
        inSession(room, longName);
        assertThat(labAccountService.ensure(redCopy, userRepository.save(longName)).username()).hasSize(32).startsWith("p-xxx");
    }

    private User named(String username) {
        User user = new User(username, passwordEncoder.encode(PASSWORD));
        user.setRole(Role.MEMBER);
        user.setTeam(red);
        return userRepository.save(user);
    }

    @Test
    void theOldSoloCopyHasNoManagedLogin() throws Exception {
        LabTracker solo = running(labTrackerRepository.save(LabTracker.builder().labStarted(lab).solo(true)
                .labStatus(LabStatus.ACTIVE).remoteServer(server).build()));
        assertThat(labAccountService.appliesTo(solo)).isFalse();
        assertThat(calls).isEmpty();
    }

    @Test
    void aTeamCopyHasOneLoginForTheTeamInItsGroup() throws Exception {
        LabTracker copy = teamCopy(red);
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        JsonNode anas = access(copy, token(ana));
        JsonNode bobs = access(copy, token(bob));
        assertThat(anas.get("username").asText()).isEqualTo(bobs.get("username").asText())
                .isEqualTo("t-" + red.getName().toLowerCase());
        assertThat(anas.get("password").asText()).isEqualTo(bobs.get("password").asText()).isNotEqualTo(SHARED);
        assertThat(calls).containsExactly(new Call(copy.getId(), "add", anas.get("username").asText(),
                anas.get("password").asText(), LabAccountService.TEAM_GROUP));
        assertThat(accounts.findByTrackerId(copy.getId())).singleElement()
                .satisfies(account -> assertThat(account.getUserId()).isEqualTo(LabAccountService.TEAM_KEY + red.getId()));
        assertThat(events(LabAccountService.TEAM_CREATED, copy.getId())).hasSize(1);
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(user(Role.MEMBER, blue)))
                .andExpect(status().isForbidden());
        // The browser terminal logs members in as the team
        JsonNode session = data(call(post("/api/lab-tracker/" + copy.getId() + "/services/bastion/terminal"), token(bob))
                .andExpect(status().isOk()).andReturn());
        assertThat(session.get("user").asText()).isEqualTo(anas.get("username").asText());
    }

    @Test
    void aSiteTeamMoveChangesTheTeamPasswordAndEndsItsSessions() throws Exception {
        LabTracker copy = teamCopy(red);
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        JsonNode before = access(copy, token(ana));
        String username = before.get("username").asText();

        userService.updateUserTeam(ana.getId(), blue.getId());

        JsonNode after = access(copy, token(bob));
        assertThat(after.get("username").asText()).isEqualTo(username);
        assertThat(after.get("password").asText()).isNotEqualTo(before.get("password").asText());
        assertThat(calls("add")).filteredOn(call -> call.trackerId().equals(copy.getId())).extracting(Call::password)
                .containsExactly(before.get("password").asText(), after.get("password").asText());
        assertThat(calls("kill")).containsExactly(new Call(copy.getId(), "kill", username, null, null));
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(ana)).andExpect(status().isForbidden());
        assertThat(events(LabAccountService.TEAM_ROTATED, copy.getId())).hasSize(1)
                .allSatisfy(event -> assertThat(event.getDetail()).contains(ana.getUsername())
                        .doesNotContain(after.get("password").asText()));
    }

    @Test
    void leavingALabTeamChangesItsPassword() throws Exception {
        room.setTeamMode(TeamMode.LAB);
        room.setEnvironmentMode(EnvironmentMode.PER_TEAM);
        room = roomRepository.save(room);
        Team labTeam = labTeamService.create(room, "Gators", null);
        LabTracker copy = running(tracker(lab, labTeam, LabStatus.ACTIVE, server));
        User ana = user(Role.MEMBER, null);
        User bob = user(Role.MEMBER, null);
        labTeamService.addMembers(room, labTeam.getId(), List.of(ana.getId(), bob.getId()));
        JsonNode before = access(copy, token(ana));
        assertThat(before.get("username").asText()).isEqualTo("t-gators");

        labTeamService.removeMember(room, labTeam.getId(), ana.getId());

        assertThat(access(copy, token(bob)).get("password").asText()).isNotEqualTo(before.get("password").asText());
        assertThat(calls("kill")).extracting(Call::trackerId).containsExactly(copy.getId());
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(ana)).andExpect(status().isForbidden());
    }

    @Test
    void removedAndBannedPlayersAreLockedAndLetBackInUnlocked() throws Exception {
        User ana = user(Role.MEMBER, red);
        join(ana, room);
        String staff = token(facilitator);
        access(redCopy, token(ana));

        for (String out : List.of("KICKED", "BANNED")) {
            send(put("/api/room/" + room.getId() + "/manage/players/" + ana.getId() + "/status"),
                    Map.of("status", out, "reason", "Shared answers"), staff).andExpect(status().isOk());
            assertThat(account(redCopy, ana).getState()).as(out).isEqualTo(LabAccountState.LOCKED);
            assertThat(account(redCopy, ana).isApplied()).isTrue();
            send(put("/api/room/" + room.getId() + "/manage/players/" + ana.getId() + "/status"),
                    Map.of("status", "JOINED", "reason", "Sorted out"), staff).andExpect(status().isOk());
            assertThat(account(redCopy, ana).getState()).as(out).isEqualTo(LabAccountState.ACTIVE);
        }
        assertThat(calls("lock")).hasSize(2);
        assertThat(calls("add")).hasSize(3);
    }

    @Test
    void aLockOnAPausedCopyHappensWhenItStarts() throws Exception {
        User ana = user(Role.MEMBER, red);
        join(ana, room);
        access(redCopy, token(ana));
        LabTracker paused = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        paused.setLabStatus(LabStatus.PAUSED);
        labTrackerRepository.save(paused);

        send(put("/api/room/" + room.getId() + "/manage/players/" + ana.getId() + "/status"),
                Map.of("status", "KICKED", "reason", "Shared answers"), token(facilitator)).andExpect(status().isOk());
        assertThat(calls("lock")).isEmpty();
        assertThat(account(redCopy, ana).isApplied()).isFalse();

        LabTracker resumed = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        resumed.setLabStatus(LabStatus.ACTIVE);
        labTrackerRepository.save(resumed);
        labAccountService.sync(redCopy.getId());
        assertThat(calls("lock")).hasSize(1);
        assertThat(account(redCopy, ana).isApplied()).isTrue();
    }

    @Test
    void startOverRemovesTheLoginAndTheNextAccessMakesAFreshOne() throws Exception {
        User ana = user(Role.MEMBER, red);
        join(ana, room);
        String token = token(ana);
        JsonNode before = access(redCopy, token);

        JsonNode done = data(send(post("/api/room/" + room.getId() + "/manage/start-over"),
                Map.of("userId", ana.getId(), "reason", "Broke the box", "rebuildCopy", false, "confirm", true),
                token(facilitator)).andExpect(status().isOk()).andReturn());
        assertThat(done.get("login").asText()).contains(before.get("username").asText());
        assertThat(calls("remove")).containsExactly(new Call(redCopy.getId(), "remove", before.get("username").asText(), null, null));
        assertThat(accounts.findByTrackerIdAndUserId(redCopy.getId(), ana.getId())).isEmpty();

        JsonNode after = access(redCopy, token);
        assertThat(after.get("username").asText()).isEqualTo(before.get("username").asText());
        assertThat(after.get("password").asText()).isNotEqualTo(before.get("password").asText());
    }

    @Test
    void noLoginIsMadeWhileTheCopyIsNotRunning() throws Exception {
        LabTracker paused = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        paused.setLabStatus(LabStatus.PAUSED);
        labTrackerRepository.save(paused);
        call(get("/api/lab-tracker/" + redCopy.getId() + "/access"), token(user(Role.MEMBER, red)))
                .andExpect(status().isConflict());
        assertThat(calls).isEmpty();
    }

    @Test
    void aFailedAgentCallIsABadGatewayAndTheNextRequestTriesAgain() throws Exception {
        User ana = user(Role.MEMBER, red);
        String token = token(ana);
        doReturn(List.of(new AgentDockerClient.AccountResult("bastion", false, 1, "useradd: cannot lock /etc/passwd")))
                .when(agent).accounts(any(), any(), anyString(), anyString(), nullable(String.class), nullable(String.class));
        String body = call(get("/api/lab-tracker/" + redCopy.getId() + "/access"), token).andExpect(status().isBadGateway())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("cannot lock /etc/passwd");
        assertThat(account(redCopy, ana).isApplied()).isFalse();

        doReturn(List.of(new AgentDockerClient.AccountResult("bastion", true, 0, "ok")))
                .when(agent).accounts(any(), any(), anyString(), anyString(), nullable(String.class), nullable(String.class));
        assertThat(access(redCopy, token).get("personal").asBoolean()).isTrue();
        assertThat(account(redCopy, ana).isApplied()).isTrue();
    }

    @Test
    void theBrowserTerminalLogsPlayersInAsThemselves() throws Exception {
        User ana = user(Role.MEMBER, red);
        JsonNode session = data(call(post("/api/lab-tracker/" + redCopy.getId() + "/services/bastion/terminal"), token(ana))
                .andExpect(status().isOk()).andReturn());
        String username = account(redCopy, ana).getUsername();
        assertThat(session.get("user").asText()).isEqualTo(username);
        assertThat(consoleSessions.claim(session.get("sessionId").asText(), ana.getId()))
                .hasValueSatisfying(pending -> assertThat(pending.terminal().command()).isEqualTo("su - " + username));

        JsonNode staff = data(call(post("/api/lab-tracker/" + redCopy.getId() + "/services/bastion/terminal"), admin())
                .andExpect(status().isOk()).andReturn());
        assertThat(staff.get("user").asText()).isEqualTo("root");
    }

    @Test
    void anEditFromTheClientKeepsTheGeneration() throws Exception {
        LabTracker stored = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        int generation = stored.currentGeneration();
        JsonNode json = data(call(get("/api/lab-tracker/" + redCopy.getId()), admin()).andReturn());
        send(put("/api/lab-tracker/" + redCopy.getId()), json, admin()).andExpect(status().isOk());
        LabTracker after = labTrackerRepository.findById(redCopy.getId()).orElseThrow();
        assertThat(after.currentGeneration()).isEqualTo(generation);
        assertThat(after.getContainersMark()).isEqualTo(stored.getContainersMark());
    }
}
