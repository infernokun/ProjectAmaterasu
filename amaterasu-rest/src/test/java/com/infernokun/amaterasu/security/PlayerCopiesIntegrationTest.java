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

/** Labs that give each player their own copy: who acts on which copy, the running limit and the waiting line. */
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
    void playersRunTheirOwnCopyAndNobodyElses() throws Exception {
        Room room = lab(null);
        User ana = user(Role.MEMBER, team());
        User bo = user(Role.MEMBER, null);
        String anaToken = token(ana);
        String boToken = token(bo);

        JsonNode before = environment(room, anaToken);
        assertThat(before.get("mode").asText()).isEqualTo("PER_PLAYER");
        assertThat(before.get("ownCopy").asBoolean()).isTrue();
        assertThat(before.get("canControl").asBoolean()).isFalse();
        assertThat(before.get("status").asText()).isEqualTo("NOT_RUNNING");
        assertThat(before.get("note").isNull()).isTrue();

        JsonNode started = act(room, "start", null, anaToken);
        assertThat(started.get("successful").asBoolean()).isTrue();
        JsonNode mine = started.get("environment");
        assertThat(mine.get("status").asText()).isEqualTo("RUNNING");
        assertThat(mine.get("copyLabel").asText()).isEqualTo("Your copy");
        LabTracker copy = copyOf(ana);
        assertThat(copy.getLabOwner()).isNull();
        assertThat(copy.getRoomId()).isNull();
        assertThat(mine.get("trackerId").asText()).isEqualTo(copy.getId());
        assertThat(mine.get("tracker").get("idlePauseMinutes").asInt()).isEqualTo(CopyLifetimes.PLAYER_COPY_IDLE_MINUTES);
        // Bo has none, and cannot act on Ana's
        assertThat(environment(room, boToken).get("trackerId").isNull()).isTrue();
        String anas = "player:" + ana.getId();
        for (String action : List.of("start", "pause", "stop", "rebuild")) {
            send(post(path(room, action)), Map.of("target", anas), boToken).andExpect(status().isForbidden());
        }
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), boToken).andExpect(status().isForbidden());

        // The owner reads the copy's own login; logs stay with staff
        JsonNode login = data(call(get("/api/lab-tracker/" + copy.getId() + "/access"), anaToken).andExpect(status().isOk()).andReturn());
        assertThat(login.get("password").asText()).isEqualTo(VM_PASSWORD);
        assertThat(login.get("personal").asBoolean()).isFalse();
        call(get("/api/lab-tracker/logs/" + copy.getId() + "/" + copy.getRemoteServer().getId() + "/all"), anaToken)
                .andExpect(status().isForbidden());

        assertThat(act(room, "pause", null, anaToken).get("environment").get("status").asText()).isEqualTo("PAUSED");
        assertThat(act(room, "start", null, anaToken).get("environment").get("status").asText()).isEqualTo("RUNNING");
        assertThat(act(room, "rebuild", null, anaToken).get("successful").asBoolean()).isTrue();
        assertThat(labTrackerRepository.findById(copy.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(act(room, "stop", null, anaToken).get("environment").get("status").asText()).isEqualTo("NOT_RUNNING");
        assertThat(copyOf(ana).getId()).isEqualTo(copy.getId());

        // Staff see every player's copy and act on any; a facilitator of another lab does not
        act(room, "start", null, boToken);
        String facilitatorToken = token(facilitator);
        JsonNode staff = environment(room, facilitatorToken);
        assertThat(staff.get("canControl").asBoolean()).isTrue();
        List<String> targets = new ArrayList<>();
        staff.get("copies").forEach(row -> targets.add(row.get("target").asText()));
        assertThat(targets).containsExactlyInAnyOrder(anas, "player:" + bo.getId());
        JsonNode boRow = null;
        for (JsonNode row : staff.get("copies")) {
            if (row.get("target").asText().equals("player:" + bo.getId())) {
                boRow = row;
            }
        }
        assertThat(boRow.get("label").asText()).isEqualTo(bo.getUsername());
        assertThat(boRow.get("userId").asText()).isEqualTo(bo.getId());
        assertThat(boRow.get("status").asText()).isEqualTo("RUNNING");
        send(post(path(room, "pause")), Map.of("target", "player:" + bo.getId()), token(user(Role.FACILITATOR, null)))
                .andExpect(status().isForbidden());
        JsonNode paused = act(room, "pause", Map.of("target", "player:" + bo.getId()), facilitatorToken);
        assertThat(paused.get("successful").asBoolean()).isTrue();
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.PAUSED);
        act(room, "stop", Map.of("target", "player:" + bo.getId()), admin());
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.STOPPED);

        // Other labs still keep their copies with staff
        Room shared = roomRepository.save(Room.builder().name(unique("lab")).scenario("Go").environment(box)
                .environmentMode(EnvironmentMode.SHARED).build());
        send(post(path(shared, "start")), null, anaToken).andExpect(status().isForbidden());
    }

    @Test
    void removedAndBannedPlayersCannotStartOrUseTheirCopy() throws Exception {
        Room room = lab(null);
        User kicked = user(Role.MEMBER, null);
        User banned = user(Role.MEMBER, null);
        act(room, "start", null, token(kicked));
        LabTracker copy = copyOf(kicked);
        seat(kicked, room, RoomUserStatus.KICKED);
        seat(banned, room, RoomUserStatus.BANNED);

        for (User out : List.of(kicked, banned)) {
            String token = token(out);
            send(post(path(room, "start")), null, token).andExpect(status().isForbidden());
            JsonNode view = environment(room, token);
            assertThat(view.get("ownCopy").asBoolean()).isFalse();
            assertThat(view.get("note").asText()).contains("removed");
        }
        send(post(path(room, "pause")), null, token(kicked)).andExpect(status().isForbidden());
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(kicked)).andExpect(status().isForbidden());
        assertThat(copyOf(banned)).isNull();
    }

    @Test
    void aStartPastTheLimitWaitsInLineAndStartsWhenASlotFrees() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        String anaToken = token(ana);
        String boToken = token(bo);
        String cyToken = token(cy);

        act(room, "start", null, anaToken);
        JsonNode queued = act(room, "start", null, boToken);
        assertThat(queued.get("successful").asBoolean()).isTrue();
        assertThat(queued.get("message").asText()).contains("1st in line");
        assertThat(act(room, "start", null, cyToken).get("message").asText()).contains("2nd in line");
        // A second click keeps the place and makes nothing
        assertThat(act(room, "start", null, boToken).get("message").asText()).contains("1st in line");
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(2);
        assertThat(copyOf(bo)).isNull();

        JsonNode boView = environment(room, boToken);
        assertThat(boView.get("linePosition").asInt()).isEqualTo(1);
        assertThat(boView.get("lineLength").asInt()).isEqualTo(2);
        assertThat(boView.get("copyLimit").asInt()).isEqualTo(1);
        assertThat(boView.get("copiesRunning").asInt()).isEqualTo(1);
        assertThat(boView.get("line").size()).isZero();
        JsonNode staffView = environment(room, token(facilitator));
        assertThat(staffView.get("line").get(0).get("username").asText()).isEqualTo(bo.getUsername());
        assertThat(staffView.get("line").get(1).get("username").asText()).isEqualTo(cy.getUsername());
        // Staff starting someone else's copy do not queue them; it is refused while full
        send(post(path(room, "start")), Map.of("target", "player:" + cy.getId()), token(facilitator))
                .andExpect(status().isBadRequest());

        // Ana pauses: the slot goes to Bo, who is told
        act(room, "pause", null, anaToken);
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(environment(room, boToken).get("linePosition").isNull()).isTrue();
        assertThat(environment(room, cyToken).get("linePosition").asInt()).isEqualTo(1);
        List<Notification> told = notificationRepository.findAll().stream()
                .filter(n -> bo.getId().equals(n.getRecipientId()) && PlayerCopyStarter.COPY_READY.equals(n.getType())).toList();
        assertThat(told).hasSize(1);
        assertThat(told.getFirst().getLink()).isEqualTo("/labs/" + room.getId());

        // Ana resuming now waits behind Cy
        assertThat(act(room, "start", null, anaToken).get("message").asText()).contains("2nd in line");
        act(room, "stop", null, boToken);
        assertThat(copyOf(cy).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(environment(room, anaToken).get("linePosition").asInt()).isEqualTo(1);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.PAUSED);

        // A higher limit lets the line move
        send(put("/api/room/" + room.getId()), Map.of("maxPlayerCopies", 2), admin()).andExpect(status().isOk());
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
    }

    @Test
    void playersLeaveTheLineAndStaffTakeOthersOut() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        act(room, "start", null, token(ana));
        act(room, "start", null, token(bo));
        act(room, "start", null, token(cy));

        JsonNode left = act(room, "leave-line", null, token(bo));
        assertThat(left.get("environment").get("linePosition").isNull()).isTrue();
        assertThat(environment(room, token(cy)).get("linePosition").asInt()).isEqualTo(1);
        assertThat(act(room, "leave-line", null, token(bo)).get("message").asText()).isEqualTo("Not in line");
        send(post(path(room, "leave-line")), Map.of("target", "player:" + cy.getId()), token(bo)).andExpect(status().isForbidden());
        act(room, "leave-line", Map.of("target", "player:" + cy.getId()), token(facilitator));
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();

        act(room, "pause", null, token(ana));
        assertThat(copyOf(bo)).isNull();
        assertThat(copyOf(cy)).isNull();
    }

    @Test
    void someoneRemovedWhileWaitingLosesTheirPlace() throws Exception {
        Room room = lab(1);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        act(room, "start", null, token(ana));
        act(room, "start", null, token(bo));
        act(room, "start", null, token(cy));
        seat(bo, room, RoomUserStatus.KICKED);

        act(room, "pause", null, token(ana));

        assertThat(copyOf(bo)).isNull();
        assertThat(copyOf(cy).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
    }

    @Test
    void concurrentStartsNeverPassTheLimitNorMakeTwoCopies() throws Exception {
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
                    return line.admit(room, player.getId(), true);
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
            List<Callable<Ticket>> next = List.of(() -> line.admitNext(room, id -> true), () -> line.admitNext(room, id -> true),
                    () -> line.admitNext(room, id -> true), () -> line.admitNext(room, id -> true));
            List<Ticket> admitted = new ArrayList<>();
            for (Future<Ticket> answer : pool.invokeAll(next)) {
                if (answer.get() != null) {
                    admitted.add(answer.get());
                }
            }
            assertThat(admitted).hasSize(2);
            assertThat(admitted.stream().map(t -> t.tracker().getOwnerUserId()).distinct()).hasSize(2);
            assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(2);
            admitted.forEach(t -> line.release(t.tracker().getId()));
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
        act(room, "start", null, token(ana));
        act(room, "start", null, token(bo));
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
    }

    @Test
    void theEditorSetsTheModeAndTheLimit() throws Exception {
        String creator = token(user(Role.CREATOR, null));
        JsonNode made = data(send(post("/api/room"), Map.of("name", unique("lab"), "scenario", "## Situation\nGo",
                "environmentMode", "PER_PLAYER", "environmentId", box.getId(), "maxPlayerCopies", 6), creator)
                .andExpect(status().isCreated()).andReturn());
        assertThat(made.get("environmentMode").asText()).isEqualTo("PER_PLAYER");
        assertThat(made.get("maxPlayerCopies").asInt()).isEqualTo(6);
        String id = made.get("id").asText();
        JsonNode cleared = data(send(put("/api/room/" + id), Map.of("maxPlayerCopies", 0), creator).andExpect(status().isOk()).andReturn());
        assertThat(cleared.get("maxPlayerCopies").isNull()).isTrue();
        send(put("/api/room/" + id), Map.of("maxPlayerCopies", 100000), creator).andExpect(status().isBadRequest());
    }

    @Test
    void aPlayersCopyNeverGetsPerPlayerLogins() {
        LabTracker copy = LabTracker.builder().labStarted(box).ownerUserId("u1").build();
        assertThat(copy.isPlayerCopy()).isTrue();
        assertThat(PlayerLogins.on(copy)).isFalse();
        assertThat(starter).isNotNull();
    }
}
