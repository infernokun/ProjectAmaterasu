package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Notification;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.NotificationRepository;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.cron.CopyLifetimeJanitor;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Outcome;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Ticket;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyStarter;
import com.infernokun.amaterasu.utils.AESUtil;
import com.infernokun.amaterasu.utils.PlayerLogins;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Labs with a copy per team or player, for players without a team: only staff act on copies; a player who joins a
 * started lab gets their own brought up, through the running limit and the waiting line.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PlayerCopiesIntegrationTest extends IntegrationSupport {
    private static final String VM_PASSWORD = "h7tq-x2mv-9pkd-c4rn";

    @MockitoBean LabActionService labActionService;
    @Autowired AESUtil aesUtil;
    @Autowired PlayerCopyLine line;
    @Autowired PlayerCopyStarter starter;
    @Autowired PlayerCopyWaitRepository waits;
    @Autowired CopyLifetimeJanitor janitor;
    @Autowired NotificationRepository notificationRepository;

    private Lab box;
    private User facilitator;

    @BeforeEach
    void setUp() {
        server(ServerType.PROXMOX, true);
        // The environment's capacity does not limit player copies; maxPlayerCopies does
        box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.VIRTUAL_MACHINE).capacity(1)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003))).build());
        facilitator = user(Role.FACILITATOR, null);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(160).name("box").status("running")
                    .role("bastion").ciuser("analyst").accessAddress("10.0.0.80").build())));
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

    private Room lab(Integer maxCopies) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("## Situation\nA disk image.")
                .environment(box).environmentMode(EnvironmentMode.PER_PLAYER).maxPlayerCopies(maxCopies)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private void startLab(Room room) throws Exception {
        act(room, "lab/start", null, token(facilitator));
    }

    private JsonNode joinLab(Room room, String token) throws Exception {
        return act(room, "join", null, token);
    }

    private String path(Room room, String action) {
        return "/api/room/" + room.getId() + "/environment/" + action;
    }

    private JsonNode environment(Room room, String token) throws Exception {
        return data(call(get("/api/room/" + room.getId() + "/environment"), token).andExpect(status().isOk()).andReturn());
    }

    private JsonNode act(Room room, String action, Object body, String token) throws Exception {
        return data(send(post(path(room, action)), body, token).andExpect(status().isOk()).andReturn());
    }

    private LabTracker copyOf(User player) {
        List<LabTracker> copies = labTrackerRepository.findByLabStarted(box).stream()
                .filter(tracker -> player.getId().equals(tracker.getOwnerUserId()) && tracker.getLabStatus() != LabStatus.DELETED)
                .toList();
        assertThat(copies).as("one copy per player").hasSizeLessThanOrEqualTo(1);
        return copies.isEmpty() ? null : copies.getFirst();
    }

    private void seat(User user, Room room, RoomUserStatus status) {
        RoomUser seat = join(user, room);
        seat.setRoomUserStatus(status);
        roomUserRepository.save(seat);
    }

    @Test
    void playersNeverActOnCopiesAndJoinOnceTheLabIsStarted() throws Exception {
        Room room = lab(null);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        String anaToken = token(ana);
        String boToken = token(bo);

        JsonNode before = environment(room, anaToken);
        assertThat(before.get("mode").asText()).isEqualTo("PER_PLAYER");
        assertThat(before.get("ownedCopies").asBoolean()).isTrue();
        assertThat(before.get("canControl").asBoolean()).isFalse();
        assertThat(before.get("labState").asText()).isEqualTo("STOPPED");
        assertThat(before.get("note").asText()).isEqualTo("Waiting for your instructor to start this lab.");
        assertThat(before.get("labRun").isNull()).isTrue();

        // Players start, pause, stop and rebuild nothing, their own copy included, nor the lab
        String own = "player:" + ana.getId();
        for (String action : List.of("start", "pause", "stop", "rebuild")) {
            send(post(path(room, action)), null, anaToken).andExpect(status().isForbidden());
            send(post(path(room, action)), Map.of("target", own), anaToken).andExpect(status().isForbidden());
        }
        for (String action : List.of("lab/start", "lab/pause", "lab/stop")) {
            send(post(path(room, action)), Map.of("everyone", true), anaToken).andExpect(status().isForbidden());
        }

        // Joining before the lab is started is refused
        JsonNode early = joinLab(room, anaToken);
        assertThat(early.get("successful").asBoolean()).isFalse();
        assertThat(early.get("message").asText()).isEqualTo("Waiting for your instructor to start this lab.");
        assertThat(copyOf(ana)).isNull();

        startLab(room);
        JsonNode joined = joinLab(room, anaToken);
        JsonNode mine = joined.get("environment");
        assertThat(mine.get("labState").asText()).isEqualTo("RUNNING");
        assertThat(mine.get("labStartedAt").isNull()).isFalse();
        assertThat(mine.get("status").asText()).isEqualTo("RUNNING");
        assertThat(mine.get("copyLabel").asText()).isEqualTo("Your copy");
        assertThat(mine.get("note").isNull()).isTrue();
        LabTracker copy = copyOf(ana);
        assertThat(copy.getLabOwner()).isNull();
        assertThat(copy.getRoomId()).isNull();
        assertThat(mine.get("trackerId").asText()).isEqualTo(copy.getId());
        assertThat(mine.get("tracker").get("idlePauseMinutes").asInt()).isEqualTo(CopyLifetimes.PLAYER_COPY_IDLE_MINUTES);
        // Joining again changes nothing
        assertThat(joinLab(room, anaToken).get("environment").get("trackerId").asText()).isEqualTo(copy.getId());
        assertThat(copyOf(ana).getId()).isEqualTo(copy.getId());

        // Bo has none until he joins, and cannot use Ana's
        assertThat(environment(room, boToken).get("trackerId").isNull()).isTrue();
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), boToken).andExpect(status().isForbidden());
        JsonNode login = data(call(get("/api/lab-tracker/" + copy.getId() + "/access"), anaToken).andExpect(status().isOk()).andReturn());
        assertThat(login.get("password").asText()).isEqualTo(VM_PASSWORD);
        assertThat(login.get("personal").asBoolean()).isFalse();
        call(get("/api/lab-tracker/logs/" + copy.getId() + "/" + copy.getRemoteServer().getId() + "/all"), anaToken)
                .andExpect(status().isForbidden());

        // A paused copy resumes when its player comes back
        String facilitatorToken = token(facilitator);
        act(room, "pause", Map.of("target", own), facilitatorToken);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.PAUSED);
        assertThat(joinLab(room, anaToken).get("environment").get("status").asText()).isEqualTo("RUNNING");
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);

        // Staff see every player's copy and act on any; a facilitator of another lab does not
        joinLab(room, boToken);
        JsonNode staff = environment(room, facilitatorToken);
        assertThat(staff.get("canControl").asBoolean()).isTrue();
        assertThat(staff.get("labRun").get("state").asText()).isEqualTo("RUNNING");
        List<String> targets = new ArrayList<>();
        staff.get("copies").forEach(row -> targets.add(row.get("target").asText()));
        // Every site team's copy is listed too, made or not
        assertThat(targets).filteredOn(target -> target.startsWith("player:")).containsExactlyInAnyOrder(own, "player:" + bo.getId());
        send(post(path(room, "pause")), Map.of("target", "player:" + bo.getId()), token(user(Role.FACILITATOR, null)))
                .andExpect(status().isForbidden());
        assertThat(act(room, "pause", Map.of("target", "player:" + bo.getId()), facilitatorToken).get("successful").asBoolean()).isTrue();
        assertThat(act(room, "rebuild", Map.of("target", own), facilitatorToken).get("successful").asBoolean()).isTrue();
        act(room, "stop", Map.of("target", "player:" + bo.getId()), admin());
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.STOPPED);
    }

    @Test
    void removedAndBannedPlayersGetNothing() throws Exception {
        Room room = lab(null);
        User kicked = user(Role.MEMBER, null);
        User banned = user(Role.MEMBER, null);
        startLab(room);
        joinLab(room, token(kicked));
        LabTracker copy = copyOf(kicked);
        seat(kicked, room, RoomUserStatus.KICKED);
        seat(banned, room, RoomUserStatus.BANNED);

        for (User out : List.of(kicked, banned)) {
            String token = token(out);
            send(post(path(room, "join")), null, token).andExpect(status().isForbidden());
            assertThat(environment(room, token).get("note").asText()).contains("removed");
        }
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(kicked)).andExpect(status().isForbidden());
        assertThat(copyOf(banned)).isNull();
    }

    @Test
    void joinsPastTheLimitWaitInLineAndStartWhenASlotFrees() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        String anaToken = token(ana);
        String boToken = token(bo);
        String cyToken = token(cy);
        String staff = token(facilitator);
        startLab(room);

        joinLab(room, anaToken);
        JsonNode queued = joinLab(room, boToken);
        assertThat(queued.get("successful").asBoolean()).isTrue();
        assertThat(queued.get("message").asText()).contains("1st in line");
        assertThat(joinLab(room, cyToken).get("message").asText()).contains("2nd in line");
        // Joining again keeps the place and makes nothing
        assertThat(joinLab(room, boToken).get("message").asText()).contains("1st in line");
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(2);
        assertThat(copyOf(bo)).isNull();

        JsonNode boView = environment(room, boToken);
        assertThat(boView.get("linePosition").asInt()).isEqualTo(1);
        assertThat(boView.get("lineLength").asInt()).isEqualTo(2);
        assertThat(boView.get("copyLimit").asInt()).isEqualTo(1);
        assertThat(boView.get("copiesRunning").asInt()).isEqualTo(1);
        assertThat(boView.get("line").size()).isZero();
        JsonNode staffView = environment(room, staff);
        assertThat(staffView.get("line").get(0).get("label").asText()).isEqualTo(bo.getUsername());
        assertThat(staffView.get("line").get(1).get("target").asText()).isEqualTo("player:" + cy.getId());
        // Staff starting someone else's copy do not queue it; it is refused while full
        send(post(path(room, "start")), Map.of("target", "player:" + cy.getId()), staff).andExpect(status().isBadRequest());

        // Ana's copy pauses: the slot goes to Bo, who is told
        act(room, "pause", Map.of("target", "player:" + ana.getId()), staff);
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(environment(room, boToken).get("linePosition").isNull()).isTrue();
        assertThat(environment(room, cyToken).get("linePosition").asInt()).isEqualTo(1);
        List<Notification> told = notificationRepository.findAll().stream()
                .filter(n -> bo.getId().equals(n.getRecipientId()) && PlayerCopyStarter.COPY_READY.equals(n.getType())).toList();
        assertThat(told).hasSize(1);
        assertThat(told.getFirst().getLink()).isEqualTo("/labs/" + room.getId());

        // Ana coming back now waits behind Cy
        assertThat(joinLab(room, anaToken).get("message").asText()).contains("2nd in line");
        act(room, "stop", Map.of("target", "player:" + bo.getId()), staff);
        assertThat(copyOf(cy).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(environment(room, anaToken).get("linePosition").asInt()).isEqualTo(1);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.PAUSED);

        // A higher limit lets the line move
        send(put("/api/room/" + room.getId()), Map.of("maxPlayerCopies", 2), admin()).andExpect(status().isOk());
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
    }

    @Test
    void theLineOnlyMovesWhileTheLabIsStarted() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        startLab(room);
        joinLab(room, token(ana));
        joinLab(room, token(bo));
        act(room, "lab/pause", null, token(facilitator));
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.PAUSED);
        starter.drainAll();
        assertThat(copyOf(bo)).isNull();
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(1);
    }

    @Test
    void playersLeaveTheLineAndStaffTakeOthersOut() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        startLab(room);
        joinLab(room, token(ana));
        joinLab(room, token(bo));
        joinLab(room, token(cy));

        JsonNode left = act(room, "leave-line", null, token(bo));
        assertThat(left.get("environment").get("linePosition").isNull()).isTrue();
        assertThat(environment(room, token(cy)).get("linePosition").asInt()).isEqualTo(1);
        assertThat(act(room, "leave-line", null, token(bo)).get("message").asText()).isEqualTo("Not in line");
        send(post(path(room, "leave-line")), Map.of("target", "player:" + cy.getId()), token(bo)).andExpect(status().isForbidden());
        act(room, "leave-line", Map.of("target", "player:" + cy.getId()), token(facilitator));
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();

        act(room, "pause", Map.of("target", "player:" + ana.getId()), token(facilitator));
        assertThat(copyOf(bo)).isNull();
        assertThat(copyOf(cy)).isNull();
    }

    @Test
    void someoneRemovedWhileWaitingLosesTheirPlace() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        startLab(room);
        joinLab(room, token(ana));
        joinLab(room, token(bo));
        joinLab(room, token(cy));
        seat(bo, room, RoomUserStatus.KICKED);

        act(room, "pause", Map.of("target", "player:" + ana.getId()), token(facilitator));

        assertThat(copyOf(bo)).isNull();
        assertThat(copyOf(cy).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
    }

    @Test
    void concurrentJoinsMakeOneCopyEach() throws Exception {
        Room room = lab(null);
        startLab(room);
        List<User> players = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            User player = user(Role.MEMBER, null);
            players.add(player);
            tokens.add(token(player));
        }
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(9);
        try {
            List<Future<Integer>> calls = new ArrayList<>();
            for (String token : tokens) {
                for (int i = 0; i < 3; i++) {
                    calls.add(pool.submit(() -> {
                        go.await();
                        return send(post(path(room, "join")), null, token).andReturn().getResponse().getStatus();
                    }));
                }
            }
            go.countDown();
            for (Future<Integer> call : calls) {
                assertThat(call.get()).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
        for (User player : players) {
            assertThat(copyOf(player).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        }
    }

    @Test
    void concurrentAdmissionsNeverPassTheLimitNorMakeTwoCopies() throws Exception {
        Room room = lab(2);
        List<User> players = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            players.add(user(Role.MEMBER, null));
        }
        // Every player asks twice at the same moment
        List<Callable<Ticket>> asks = new ArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        for (User player : players) {
            for (int i = 0; i < 2; i++) {
                asks.add(() -> {
                    go.await();
                    return line.admit(room, Owner.player(player.getId()), player.getId(), true);
                });
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(asks.size());
        List<Future<Ticket>> answers = new ArrayList<>();
        try {
            asks.forEach(ask -> answers.add(pool.submit(ask)));
            go.countDown();
            List<Ticket> tickets = new ArrayList<>();
            for (Future<Ticket> answer : answers) {
                tickets.add(answer.get());
            }
            assertThat(tickets.stream().filter(t -> t.outcome() == Outcome.ADMITTED)).hasSize(2);
            assertThat(line.running(box)).isEqualTo(2);
            assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(4);
            for (User player : players) {
                copyOf(player);
            }

            // Both slots free at once: two drains, still two admitted
            tickets.stream().filter(t -> t.outcome() == Outcome.ADMITTED).forEach(t -> line.release(t.tracker().getId()));
            Callable<PlayerCopyLine.Admitted> drain = () -> line.admitNext(room, wait -> true,
                    wait -> Owner.player(wait.getUserId()));
            List<PlayerCopyLine.Admitted> admitted = new ArrayList<>();
            for (Future<PlayerCopyLine.Admitted> answer : pool.invokeAll(List.of(drain, drain, drain, drain))) {
                if (answer.get() != null) {
                    admitted.add(answer.get());
                }
            }
            assertThat(admitted).hasSize(2);
            assertThat(admitted.stream().map(a -> a.ticket().tracker().getOwnerUserId()).distinct()).hasSize(2);
            // Their places are kept until their starts begin, but they no longer count as waiting
            assertThat(line.line(room)).hasSize(2);
            admitted.forEach(a -> line.release(a.ticket().tracker().getId()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lifetimesAndTheDefaultIdlePauseApplyAndFreeTheSlot() throws Exception {
        box.setCopyLifetimeMinutes(60);
        labRepository.save(box);
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        startLab(room);
        joinLab(room, token(ana));
        joinLab(room, token(bo));
        LabTracker copy = copyOf(ana);
        assertThat(copy.getExpiresAt()).isAfter(Instant.now().plus(Duration.ofMinutes(59)));

        // Idle past the default: the janitor pauses it and Bo's copy starts
        copy.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(CopyLifetimes.PLAYER_COPY_IDLE_MINUTES + 1)));
        labTrackerRepository.save(copy);
        janitor.pauseDueCopies();

        LabTracker paused = copyOf(ana);
        assertThat(paused.getLabStatus()).isEqualTo(LabStatus.PAUSED);
        assertThat(paused.getAutoPauseReason()).isEqualTo("Paused after 30 m idle");
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(environment(room, token(ana)).get("note").asText()).contains("Resume your copy");
    }

    @Test
    void theEditorSetsTheModeTheLimitAndTheSchedule() throws Exception {
        String creator = token(user(Role.CREATOR, null));
        JsonNode made = data(send(post("/api/room"), Map.of("name", unique("lab"), "scenario", "## Situation\nGo",
                "environmentMode", "PER_PLAYER", "environmentId", box.getId(), "maxPlayerCopies", 6,
                "autoRun", false, "pauseStopsAnswers", false), creator)
                .andExpect(status().isCreated()).andReturn());
        assertThat(made.get("environmentMode").asText()).isEqualTo("PER_PLAYER");
        assertThat(made.get("maxPlayerCopies").asInt()).isEqualTo(6);
        assertThat(made.get("autoRun").asBoolean()).isFalse();
        assertThat(made.get("pauseStopsAnswers").asBoolean()).isFalse();
        assertThat(made.has("labState")).isFalse();
        String id = made.get("id").asText();
        JsonNode cleared = data(send(put("/api/room/" + id), Map.of("maxPlayerCopies", 0, "autoRun", true), creator)
                .andExpect(status().isOk()).andReturn());
        assertThat(cleared.get("maxPlayerCopies").isNull()).isTrue();
        assertThat(cleared.get("autoRun").asBoolean()).isTrue();
        assertThat(cleared.get("pauseStopsAnswers").asBoolean()).isFalse();
        send(put("/api/room/" + id), Map.of("maxPlayerCopies", 100000), creator).andExpect(status().isBadRequest());
        assertThat(data(send(put("/api/room/" + id), Map.of("pauseStopsAnswers", true), creator).andExpect(status().isOk())
                .andReturn()).get("pauseStopsAnswers").asBoolean()).isTrue();
        // PER_TEAM and PER_PLAYER are one mode now: switching keeps the stored one
        JsonNode same = data(send(put("/api/room/" + id), Map.of("environmentMode", "PER_TEAM"), creator)
                .andExpect(status().isOk()).andReturn());
        assertThat(same.get("environmentMode").asText()).isEqualTo("PER_PLAYER");
    }

    @Test
    void aPlayersCopyNeverGetsManagedLogins() {
        LabTracker copy = LabTracker.builder().labStarted(box).ownerUserId("u1").build();
        assertThat(copy.isPlayerCopy()).isTrue();
        assertThat(PlayerLogins.on(copy)).isFalse();
        assertThat(PlayerLogins.team(copy)).isFalse();
        assertThat(starter).isNotNull();
    }
}
