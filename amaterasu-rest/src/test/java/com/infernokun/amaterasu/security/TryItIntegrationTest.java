package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.FlagType;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.TestTickRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.CheckResult;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.cron.CopyLifetimeJanitor;
import com.infernokun.amaterasu.services.entity.ctf.LabTestService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Try it: authors' private test copies of a lab, and ticks for questions answered in them. */
@SpringBootTest
@AutoConfigureMockMvc
class TryItIntegrationTest extends IntegrationSupport {
    private static final String VM_PASSWORD = "t3st-c0py-pw";

    @MockitoBean LabActionService labActionService;
    @MockitoBean AgentDockerClient agent;
    @Autowired AESUtil aesUtil;
    @Autowired LabTestService labTestService;
    @Autowired CopyLifetimeJanitor janitor;
    @Autowired CTFAnswerRepository answers;
    @Autowired TestTickRepository ticks;

    private Lab box;
    private User author;
    private User facilitator;

    @BeforeEach
    void setUp() {
        server(ServerType.PROXMOX, true);
        // A draft environment that is built: authors try it before anyone publishes it
        box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.VIRTUAL_MACHINE).capacity(1)
                .ready(true).published(false).vmIds(new ArrayList<>(List.of(9003))).build());
        author = user(Role.CREATOR, null);
        facilitator = user(Role.FACILITATOR, null);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(180).name("box").status("running")
                    .role(ProxmoxVM.BASTION).ciuser("analyst").accessAddress("10.0.0.81").build())));
            tracker.setAccessPassword(aesUtil.encrypt(VM_PASSWORD));
            return new LabActionResult(true, tracker, "started");
        });
        when(labActionService.pauseLab(any(), any())).thenAnswer(call -> new LabActionResult(true, call.getArgument(0), "paused"));
        when(labActionService.teardownLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>());
            return new LabActionResult(true, tracker, "torn down");
        });
    }

    private Room lab(EnvironmentMode mode, boolean published) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("## Situation\nA disk image.")
                .surroundTag("AMA{x}").environment(mode == EnvironmentMode.NONE ? null : box).environmentMode(mode)
                .published(published).maxPlayerCopies(mode.ownsCopies() ? 1 : null)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private CTFEntity flagQuestion(Room room, String title, Flag... flags) {
        CTFEntity question = challenge(room, title, null, ctfEntityRepository.findByRoomId(room.getId()).size());
        for (Flag flag : flags) {
            flag.setCtfEntity(question);
        }
        question.setFlags(new ArrayList<>(List.of(flags)));
        return ctfEntityRepository.save(question);
    }

    private static Flag flag(String text, boolean caseSensitive, boolean wrapped, FlagType type) {
        Flag flag = new Flag();
        flag.setFlag(text);
        flag.setCaseSensitive(caseSensitive);
        flag.setSurroundWithTag(wrapped);
        flag.setType(type);
        return flag;
    }

    private String tryPath(Room room, String action) {
        return "/api/room/" + room.getId() + "/try" + (action.isEmpty() ? "" : "/" + action);
    }

    private JsonNode view(Room room, String token) throws Exception {
        return data(call(get(tryPath(room, "")), token).andExpect(status().isOk()).andReturn());
    }

    private JsonNode start(Room room, String token) throws Exception {
        return data(call(post(tryPath(room, "start")), token).andExpect(status().isOk()).andReturn());
    }

    private MvcResult answer(Room room, CTFEntity question, String answer, String token) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("questionId", question.getId()));
        if (answer != null) {
            body.put("answer", answer);
        }
        return send(post(tryPath(room, "answer")), body, token).andReturn();
    }

    private LabTracker testCopyOf(Room room, User who) {
        return labTrackerRepository.findByTestRoomId(room.getId()).stream()
                .filter(tracker -> who.getId().equals(tracker.getTesterUserId()) && tracker.getLabStatus() != LabStatus.DELETED)
                .findFirst().orElse(null);
    }

    private JsonNode environment(Room room, String token) throws Exception {
        return data(call(get("/api/room/" + room.getId() + "/environment"), token).andExpect(status().isOk()).andReturn());
    }

    private JsonNode act(Room room, String action, Object body, String token) throws Exception {
        return data(send(post("/api/room/" + room.getId() + "/environment/" + action), body, token)
                .andExpect(status().isOk()).andReturn());
    }

    @Test
    void authorsStartATestCopyOfADraftAndMembersCannot() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, false);
        String member = token(user(Role.MEMBER, null));
        String staff = token(facilitator);

        for (String token : List.of(member, staff)) {
            call(get(tryPath(room, "")), token).andExpect(status().isForbidden());
            call(post(tryPath(room, "start")), token).andExpect(status().isForbidden());
            call(post(tryPath(room, "stop")), token).andExpect(status().isForbidden());
            send(post(tryPath(room, "answer")), Map.of("questionId", "x", "answer", "y"), token).andExpect(status().isForbidden());
        }

        String mine = token(author);
        JsonNode before = view(room, mine);
        assertThat(before.get("needsCopy").asBoolean()).isTrue();
        assertThat(before.get("blocked").isNull()).isTrue();
        assertThat(before.get("copy").isNull()).isTrue();

        // A draft lab, a draft environment, and a stopped lab: the test copy starts anyway
        JsonNode started = start(room, mine);
        assertThat(started.get("successful").asBoolean()).as(started.toString()).isTrue();
        JsonNode copy = started.get("view").get("copy");
        assertThat(copy.get("status").asText()).isEqualTo("RUNNING");
        assertThat(copy.get("target").asText()).isEqualTo("test:" + author.getId());
        assertThat(copy.get("login").get("username").asText()).isEqualTo("analyst");
        assertThat(copy.get("login").get("password").asText()).isEqualTo(VM_PASSWORD);
        assertThat(copy.get("login").get("address").asText()).isEqualTo("10.0.0.81");
        assertThat(copy.get("login").get("port").asInt()).isEqualTo(22);
        LabTracker tracker = testCopyOf(room, author);
        assertThat(tracker.isTestCopy()).isTrue();
        assertThat(tracker.isPlayerCopy() || tracker.isTeamCopy() || tracker.isShared() || tracker.isSolo()).isFalse();
        // Its own built-in login, like a player's own copy
        JsonNode access = data(call(get("/api/lab-tracker/" + tracker.getId() + "/access"), mine).andExpect(status().isOk()).andReturn());
        assertThat(access.get("password").asText()).isEqualTo(VM_PASSWORD);
        call(get("/api/lab-tracker/" + tracker.getId() + "/access"), member).andExpect(status().isForbidden());

        // Starting again keeps the same copy
        assertThat(start(room, mine).get("view").get("copy").get("trackerId").asText()).isEqualTo(tracker.getId());

        // Another author gets their own
        User other = user(Role.CREATOR, null);
        start(room, token(other));
        assertThat(testCopyOf(room, other).getId()).isNotEqualTo(tracker.getId());

        // A lab without a built environment says so
        box.setReady(false);
        labRepository.save(box);
        call(post(tryPath(room, "stop")), mine).andExpect(status().isOk());
        assertThat(view(room, mine).get("blocked").asText()).isEqualTo("The environment is not ready yet. Check it on a server first");
        call(post(tryPath(room, "start")), mine).andExpect(status().isBadRequest());
    }

    @Test
    void testCopiesStayOutOfPlayerViewsCountsAndStandings() throws Exception {
        box.setPublished(true);
        labRepository.save(box);
        Room room = lab(EnvironmentMode.PER_PLAYER, true);
        String staff = token(facilitator);
        act(room, "lab/start", null, staff);

        String mine = token(author);
        assertThat(start(room, mine).get("successful").asBoolean()).isTrue();
        LabTracker test = testCopyOf(room, author);
        CTFEntity question = flagQuestion(room, "Who logged in", flag("analyst", true, false, FlagType.STATIC));
        assertThat(data(answer(room, question, "analyst", mine)).get("correct").asBoolean()).isTrue();

        // The lab allows one copy at once; the test copy does not take it
        User player = user(Role.MEMBER, null);
        String playerToken = token(player);
        JsonNode joined = act(room, "join", null, playerToken);
        assertThat(joined.get("environment").get("status").asText()).isEqualTo("RUNNING");

        JsonNode staffView = environment(room, staff);
        assertThat(staffView.get("copiesRunning").asInt()).isEqualTo(1);
        List<String> targets = new ArrayList<>();
        staffView.get("copies").forEach(copy -> targets.add(copy.get("target").asText()));
        assertThat(targets).containsExactly("player:" + player.getId());
        assertThat(staffView.get("testCopies")).hasSize(1);
        assertThat(staffView.get("testCopies").get(0).get("label").asText()).isEqualTo("Test copy · " + author.getUsername());
        assertThat(staffView.get("testCopies").get(0).get("trackerId").asText()).isEqualTo(test.getId());
        assertThat(staffView.get("labRun").get("session").get("players").asInt()).isEqualTo(1);
        // Players get nothing of it
        assertThat(environment(room, playerToken).get("testCopies")).isEmpty();
        call(get("/api/lab-tracker/" + test.getId()), playerToken).andExpect(status().isForbidden());

        // Not in the author's own copies, nor the staff overview of every team's
        JsonNode own = data(call(get("/api/lab-tracker?mine=true"), mine).andExpect(status().isOk()).andReturn());
        own.forEach(copy -> assertThat(copy.get("id").asText()).isNotEqualTo(test.getId()));
        JsonNode overview = data(call(get("/api/lab-tracker/overview"), staff).andExpect(status().isOk()).andReturn());
        overview.forEach(copy -> assertThat(copy.get("id").asText()).isNotEqualTo(test.getId()));

        // No seat, answer or points for the author
        assertThat(roomUserRepository.findByRoomId(room.getId())).noneMatch(seat -> seat.getUser().getId().equals(author.getId()));
        assertThat(answers.findByCtfEntityId(question.getId())).isEmpty();
        JsonNode board = data(call(get("/api/room/scoreboard/" + room.getId() + "/users"), staff).andExpect(status().isOk()).andReturn());
        board.forEach(row -> assertThat(row.toString()).doesNotContain(author.getUsername()));

        // Staff see it and may stop it from the copies list, but never start, pause or rebuild it there
        String target = "test:" + author.getId();
        send(post("/api/room/" + room.getId() + "/environment/pause"), Map.of("target", target), staff).andExpect(status().isBadRequest());
        send(post("/api/room/" + room.getId() + "/environment/start"), Map.of("target", target), staff).andExpect(status().isBadRequest());
        send(post("/api/room/" + room.getId() + "/environment/rebuild"), Map.of("target", target), staff).andExpect(status().isBadRequest());
        act(room, "stop", Map.of("target", target), staff);
        assertThat(labTrackerRepository.findById(test.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.STOPPED);
        assertThat(environment(room, staff).get("testCopies")).isEmpty();
    }

    @Test
    void stoppingOrPausingTheLabLeavesTestCopiesAlone() throws Exception {
        box.setPublished(true);
        labRepository.save(box);
        Room room = lab(EnvironmentMode.SHARED, true);
        String staff = token(facilitator);
        act(room, "lab/start", null, staff);
        start(room, token(author));
        LabTracker test = testCopyOf(room, author);
        LabTracker shared = labTrackerRepository.findByRoomId(room.getId()).getFirst();
        assertThat(shared.getLabStatus()).isEqualTo(LabStatus.ACTIVE);

        act(room, "lab/pause", null, staff);
        assertThat(labTrackerRepository.findById(test.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        act(room, "lab/stop", null, staff);
        assertThat(labTrackerRepository.findById(test.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(labTrackerRepository.findById(shared.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.STOPPED);

        // The automatic pauses never reach it either
        LabTracker stored = labTrackerRepository.findById(test.getId()).orElseThrow();
        stored.setLastActivityAt(Instant.now().minus(Duration.ofDays(1)));
        labTrackerRepository.save(stored);
        janitor.pauseDueCopies();
        assertThat(labTrackerRepository.findById(test.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);

        // Deleting the lab removes it
        call(delete("/api/room/" + room.getId()), admin()).andExpect(status().isOk());
        assertThat(labTrackerRepository.findById(test.getId())).isEmpty();
    }

    @Test
    void aTestCopyStopsWhenItsLifetimeRunsOut() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, false);
        Instant before = Instant.now();
        start(room, token(author));
        LabTracker test = testCopyOf(room, author);
        // No lifetime on the environment: two hours
        assertThat(test.getExpiresAt()).isBetween(before.plus(Duration.ofMinutes(CopyLifetimes.TEST_COPY_MINUTES)),
                Instant.now().plus(Duration.ofMinutes(CopyLifetimes.TEST_COPY_MINUTES)));

        labTestService.stopDue(Instant.now());
        assertThat(labTrackerRepository.findById(test.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);

        labTestService.stopDue(test.getExpiresAt().plusSeconds(1));
        LabTracker after = labTrackerRepository.findById(test.getId()).orElseThrow();
        assertThat(after.getLabStatus()).isEqualTo(LabStatus.STOPPED);
        verify(labActionService).teardownLab(any(), any());

        // The environment's own lifetime when it has one
        box.setCopyLifetimeMinutes(45);
        labRepository.save(box);
        Instant again = Instant.now();
        start(room, token(author));
        Instant expires = labTrackerRepository.findById(test.getId()).orElseThrow().getExpiresAt();
        assertThat(expires).isBetween(again.plus(Duration.ofMinutes(45)), Instant.now().plus(Duration.ofMinutes(45)));
    }

    @Test
    void answersAreCheckedAsAPlayersWithoutScoringAndTicksFollowTheFlag() throws Exception {
        // A lab without an environment ticks questions without a copy
        Room room = lab(EnvironmentMode.NONE, false);
        room.setAnswersPerMinute(1);
        room = roomRepository.save(room);
        CTFEntity wrapped = flagQuestion(room, "Wrapped", flag("s3cret", false, true, FlagType.STATIC),
                flag("backup-[0-9]+", true, false, FlagType.REGEX));
        CTFEntity exact = flagQuestion(room, "Exact", flag("Exact", true, false, FlagType.STATIC));
        String mine = token(author);

        JsonNode before = view(room, mine);
        assertThat(before.get("needsCopy").asBoolean()).isFalse();
        assertThat(before.get("tryable").asInt()).isEqualTo(2);
        assertThat(before.get("answered").asInt()).isZero();

        // Over the lab's rate of one a minute, and none is refused for it
        assertThat(data(answer(room, wrapped, "nope", mine)).get("correct").asBoolean()).isFalse();
        assertThat(data(answer(room, wrapped, "AMA{S3CRET}", mine)).get("correct").asBoolean()).isTrue();
        assertThat(data(answer(room, wrapped, "S3CRET", mine)).get("correct").asBoolean()).isTrue();
        assertThat(data(answer(room, wrapped, "backup-42", mine)).get("correct").asBoolean()).isTrue();
        assertThat(data(answer(room, exact, "exact", mine)).get("correct").asBoolean()).isFalse();
        JsonNode right = data(answer(room, exact, "Exact", mine));
        assertThat(right.get("correct").asBoolean()).isTrue();
        assertThat(right.get("question").get("ticked").asBoolean()).isTrue();
        assertThat(right.get("question").get("tickedBy").asText()).isEqualTo(author.getUsername());

        JsonNode after = view(room, mine);
        assertThat(after.get("answered").asInt()).isEqualTo(2);
        assertThat(answers.findByCtfEntityId(wrapped.getId())).isEmpty();
        assertThat(answers.findByCtfEntityId(exact.getId())).isEmpty();
        assertThat(roomUserRepository.findByRoomId(room.getId())).isEmpty();

        // A changed flag: the tick no longer counts
        CTFEntity stored = ctfEntityRepository.findByIdWithFlags(exact.getId()).orElseThrow();
        stored.getFlags().getFirst().setFlag("Exact2");
        ctfEntityRepository.save(stored);
        JsonNode changed = view(room, mine);
        assertThat(changed.get("answered").asInt()).isEqualTo(1);
        JsonNode row = changed.get("questions").get(1);
        assertThat(row.get("id").asText()).isEqualTo(exact.getId());
        assertThat(row.get("ticked").asBoolean()).isFalse();
        // So does a new flag wrapper on a wrapped flag
        room.setSurroundTag("FLAG{x}");
        roomRepository.save(room);
        assertThat(view(room, mine).get("answered").asInt()).isZero();
        assertThat(ticks.findByRoomId(room.getId())).hasSize(2);
    }

    @Test
    void aLabWithAnEnvironmentNeedsTheTestCopyRunning() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, false);
        CTFEntity question = flagQuestion(room, "Who logged in", flag("analyst", true, false, FlagType.STATIC));
        CTFEntity check = challenge(room, "Fix it", null, 1);
        check.setCtfType(CTFType.CHECK);
        check.setCheckId("fixed");
        ctfEntityRepository.save(check);
        String mine = token(author);

        MvcResult refused = answer(room, question, "analyst", mine);
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(refused.getResponse().getContentAsString()).contains("Start your test copy first");

        // A VM environment has no checker for check questions; they are left out of the count
        JsonNode view = view(room, mine);
        assertThat(view.get("tryable").asInt()).isEqualTo(1);
        JsonNode checkRow = view.get("questions").get(1);
        assertThat(checkRow.get("tryable").asBoolean()).isFalse();
        assertThat(checkRow.get("why").asText()).startsWith("Can't be tried here yet");
    }

    @Test
    void checkQuestionsRunTheLabsCheckerInTheTestCopy() throws Exception {
        Lab apis = labRepository.save(Lab.builder().name(unique("apis")).labType(LabType.DOCKER_COMPOSE).capacity(5)
                .ready(true).published(false).build());
        RemoteServer host = server(ServerType.DOCKER_HOST, true);
        host.setDockerConnection(DockerConnection.AGENT);
        host = remoteServerRepository.save(host);
        Room room = roomRepository.save(Room.builder().name(unique("lab")).scenario("## APIs").environment(apis)
                .environmentMode(EnvironmentMode.SHARED).published(false).build());
        CTFEntity check = challenge(room, "Fix the config", null, 0);
        check.setCtfType(CTFType.CHECK);
        check.setCheckId("fixed-config");
        check = ctfEntityRepository.save(check);
        LabTracker test = labTrackerRepository.save(LabTracker.builder().labStarted(apis).labStatus(LabStatus.ACTIVE)
                .remoteServer(host).testRoomId(room.getId()).testerUserId(author.getId())
                .expiresAt(Instant.now().plus(Duration.ofHours(1))).build());
        String mine = token(author);

        when(agent.runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt()))
                .thenReturn(new CheckResult(false, "Still broken", "", 80));
        assertThat(data(answer(room, check, null, mine)).get("correct").asBoolean()).isFalse();
        when(agent.runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt()))
                .thenReturn(new CheckResult(true, "Config fixed", "", 80));
        JsonNode passed = data(answer(room, check, null, mine));
        assertThat(passed.get("correct").asBoolean()).isTrue();
        assertThat(passed.get("message").asText()).isEqualTo("Config fixed");
        verify(agent, org.mockito.Mockito.atLeastOnce()).runCheck(any(LabTracker.class), any(), eq("fixed-config"), isNull(),
                eq(author.getUsername()), eq(""), anyInt());
        assertThat(answers.findByCtfEntityId(check.getId())).isEmpty();
        assertThat(view(room, mine).get("answered").asInt()).isEqualTo(1);

        // The login and the browser terminal: the bastion only, as its user, as a player of their own copy gets it
        test.setServices(new ArrayList<>(List.of(service("bastion"), service("shop"))));
        test.setDockerBastion(new DockerBastion("bastion", "192.168.20.12", 22005, "10.200.4.0/24", "player"));
        test.setAccessPassword(aesUtil.encrypt(VM_PASSWORD));
        labTrackerRepository.save(test);
        JsonNode copy = view(room, mine).get("copy");
        assertThat(copy.get("terminal").asBoolean()).isTrue();
        assertThat(copy.get("bastionService").asText()).isEqualTo("bastion");
        assertThat(copy.get("login").get("username").asText()).isEqualTo("player");
        assertThat(copy.get("login").get("port").asInt()).isEqualTo(22005);
        assertThat(copy.get("login").get("password").asText()).isEqualTo(VM_PASSWORD);
        String terminal = "/api/lab-tracker/" + test.getId() + "/services/";
        JsonNode session = data(call(post(terminal + "bastion/terminal"), mine).andExpect(status().isOk()).andReturn());
        assertThat(session.get("user").asText()).isEqualTo("player");
        call(post(terminal + "shop/terminal"), mine).andExpect(status().isForbidden());
        call(post(terminal + "bastion/terminal"), token(user(Role.MEMBER, null))).andExpect(status().isForbidden());
    }

    private static DockerServiceInfo service(String name) {
        DockerServiceInfo info = new DockerServiceInfo();
        info.setName("copy-" + name + "-1");
        info.setService(name);
        info.setState("running");
        return info;
    }
}
