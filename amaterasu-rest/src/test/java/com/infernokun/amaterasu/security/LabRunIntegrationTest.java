package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.components.DataMigrations;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import com.infernokun.amaterasu.repositories.lab.LabSessionPlayerRepository;
import com.infernokun.amaterasu.repositories.lab.LabSessionRepository;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.TeamPointsAwardRepository;
import com.infernokun.amaterasu.models.entities.ctf.TeamPointsAward;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.lab.LabSession;
import com.infernokun.amaterasu.models.entities.lab.LabSessionPlayer;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.entity.lab.LabRunService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Staff start, pause and stop whole labs, each run a session players join; labs also run themselves on their clock. */
@SpringBootTest
@AutoConfigureMockMvc
class LabRunIntegrationTest extends IntegrationSupport {
    @MockitoBean LabActionService labActionService;
    @Autowired AESUtil aesUtil;
    @Autowired LabRunService labRunService;
    @Autowired PlayerCopyWaitRepository waits;
    @Autowired DataMigrations migrations;
    @Autowired LabSessionRepository sessions;
    @Autowired LabSessionPlayerRepository sessionPlayers;
    @Autowired CTFAnswerRepository answers;
    @Autowired TeamPointsAwardRepository teamAwards;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger mostAtOnce = new AtomicInteger();
    private Lab box;
    private User facilitator;
    private com.infernokun.amaterasu.models.entities.lab.RemoteServer server;

    @BeforeEach
    void setUp() {
        server = server(ServerType.PROXMOX, true);
        box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.VIRTUAL_MACHINE)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003))).build());
        facilitator = user(Role.FACILITATOR, null);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            int now = inFlight.incrementAndGet();
            mostAtOnce.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(40);
            } finally {
                inFlight.decrementAndGet();
            }
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(170).name("box").status("running")
                    .role(ProxmoxVM.BASTION).ciuser("analyst").accessAddress("10.0.0.90").build())));
            tracker.setAccessPassword(aesUtil.encrypt("pw"));
            return new LabActionResult(true, tracker, "started");
        });
        when(labActionService.pauseLab(any(), any())).thenAnswer(call -> new LabActionResult(true, call.getArgument(0), "paused"));
        when(labActionService.teardownLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>());
            return new LabActionResult(true, tracker, "torn down");
        });
    }

    private Room lab(EnvironmentMode mode, Integer maxCopies) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("Go").environment(box).environmentMode(mode)
                .maxPlayerCopies(maxCopies).facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private String path(Room room, String action) {
        return "/api/room/" + room.getId() + "/environment/" + action;
    }

    private JsonNode act(Room room, String action, Object body, String token) throws Exception {
        return data(send(post(path(room, action)), body, token).andExpect(status().isOk()).andReturn());
    }

    private JsonNode environment(Room room, String token) throws Exception {
        return data(call(get("/api/room/" + room.getId() + "/environment"), token).andExpect(status().isOk()).andReturn());
    }

    private List<LabTracker> copies() {
        return labTrackerRepository.findByLabStarted(box).stream().filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED).toList();
    }

    private long copiesIn(LabStatus status) {
        return copies().stream().filter(tracker -> tracker.getLabStatus() == status).count();
    }

    private Room reload(Room room) {
        return roomRepository.findById(room.getId()).orElseThrow();
    }

    private JsonNode join(Room room, User player) throws Exception {
        return act(room, "join", null, token(player));
    }

    private LabSession session(Room room) {
        return sessions.findByRoomIdOrderByNumberDesc(room.getId()).getFirst();
    }

    private List<String> joined(LabSession session) {
        return sessionPlayers.findBySessionIdOrderByJoinedAtAsc(session.getId()).stream().map(LabSessionPlayer::getUserId).toList();
    }

    private LabTracker copyOf(User player) {
        return copies().stream().filter(tracker -> player.getId().equals(tracker.getOwnerUserId())).findFirst().orElse(null);
    }

    @Test
    void aSharedCopyStartsWithTheLabAndPlayersJoinIt() throws Exception {
        Room room = lab(EnvironmentMode.SHARED, null);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);

        JsonNode early = join(room, ana);
        assertThat(early.get("successful").asBoolean()).isFalse();
        assertThat(early.get("message").asText()).isEqualTo("Waiting for your instructor to start this lab.");
        assertThat(sessions.findByRoomIdOrderByNumberDesc(room.getId())).isEmpty();

        JsonNode started = act(room, "lab/start", null, staff);
        assertThat(started.get("environment").get("labState").asText()).isEqualTo("RUNNING");
        assertThat(started.get("environment").get("labRun").get("changedBy").asText()).isEqualTo(facilitator.getUsername());
        assertThat(events(LabRunService.STARTED, room.getId())).hasSize(1);
        // The shared copy is up before anyone joins; players see it only once they join
        assertThat(copiesIn(LabStatus.ACTIVE)).isEqualTo(1);
        assertThat(copies().getFirst().isShared()).isTrue();
        assertThat(environment(room, token(ana)).get("trackerId").isNull()).isTrue();
        assertThat(environment(room, token(ana)).get("joined").asBoolean()).isFalse();

        JsonNode joined = join(room, ana).get("environment");
        assertThat(joined.get("joined").asBoolean()).isTrue();
        assertThat(joined.get("status").asText()).isEqualTo("RUNNING");
        assertThat(joined(session(room))).containsExactly(ana.getId());
        assertThat(environment(room, staff).get("labRun").get("session").get("players").asInt()).isEqualTo(1);

        act(room, "lab/pause", null, staff);
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);
        assertThat(session(room).getPausedAt()).isNotNull();
        JsonNode refused = join(room, ana);
        assertThat(refused.get("successful").asBoolean()).isFalse();
        assertThat(refused.get("message").asText()).isEqualTo("Your instructor paused this lab.");
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);

        // Resumed, the copy waits for a player to come back
        act(room, "lab/start", null, staff);
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);
        assertThat(session(room).getPausedAt()).isNull();
        assertThat(session(room).getPauses()).isEqualTo(1);
        join(room, ana);
        assertThat(copiesIn(LabStatus.ACTIVE)).isEqualTo(1);

        JsonNode stopped = act(room, "lab/stop", null, staff);
        assertThat(stopped.get("environment").get("labState").asText()).isEqualTo("STOPPED");
        assertThat(copiesIn(LabStatus.STOPPED)).isEqualTo(1);
        assertThat(environment(room, token(ana)).get("note").asText()).isEqualTo("Waiting for your instructor to start this lab.");
        assertThat(events(LabRunService.STOPPED, room.getId())).hasSize(1);
        assertThat(session(room).getEndReason()).isEqualTo(LabSessionEnd.MANUAL);
    }

    @Test
    void openingTheLabMakesNothingAndJoiningMakesTheCopy() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        User ana = user(Role.MEMBER, null);
        act(room, "lab/start", null, token(facilitator));

        JsonNode opened = environment(room, token(ana));
        assertThat(opened.get("labState").asText()).isEqualTo("RUNNING");
        assertThat(opened.get("joined").asBoolean()).isFalse();
        call(get("/api/room/" + room.getId() + "/overview"), token(ana)).andExpect(status().isOk());
        assertThat(copies()).isEmpty();
        assertThat(joined(session(room))).isEmpty();

        assertThat(join(room, ana).get("environment").get("status").asText()).isEqualTo("RUNNING");
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(joined(session(room))).containsExactly(ana.getId());
        // Joining again records nothing new
        join(room, ana);
        assertThat(joined(session(room))).containsExactly(ana.getId());
        assertThat(events(LabEnvironmentService.JOINED, room.getId())).hasSize(1);
    }

    @Test
    void resumingTheLabLeavesAbsentPlayersCopiesPaused() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        User ana = user(Role.MEMBER, null);
        User bo = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", null, staff);
        join(room, ana);
        join(room, bo);

        act(room, "lab/pause", null, staff);
        act(room, "lab/start", null, staff);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.PAUSED);
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.PAUSED);

        // Ana comes back: only her copy resumes
        join(room, ana);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.PAUSED);

        // New players can join a resumed lab, and staff resume any copy
        User cy = user(Role.MEMBER, null);
        join(room, cy);
        assertThat(copyOf(cy).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        act(room, "start", Map.of("target", "player:" + bo.getId()), staff);
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(joined(session(room))).containsExactly(ana.getId(), bo.getId(), cy.getId());
        assertThat(session(room).getNumber()).isEqualTo(1);
    }

    @Test
    void stopLabStopsEveryCopyEmptiesTheLineAndEndsTheSessionButKeepsScores() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, 1);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        String staff = token(facilitator);
        CTFEntity question = ctfEntityRepository.save(challenge(room, "First", null, 0));
        RoomUser seat = join(bo, room);
        seat.setPoints(150);
        seat = roomUserRepository.save(seat);
        answers.save(CTFEntityAnswer.builder().roomUser(seat).ctfEntity(question).correct(true).attempts(1).score(150).build());

        act(room, "lab/start", null, staff);
        join(room, ana);
        join(room, bo);
        join(room, cy);
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(2);

        act(room, "lab/pause", null, staff);
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);
        assertThat(copiesIn(LabStatus.ACTIVE)).isZero();

        act(room, "lab/stop", null, staff);
        assertThat(copiesIn(LabStatus.ACTIVE) + copiesIn(LabStatus.PAUSED)).isZero();
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);

        LabSession ended = session(room);
        assertThat(ended.getEndedAt()).isNotNull();
        assertThat(ended.getEndedBy()).isEqualTo(facilitator.getUsername());
        assertThat(ended.getPausedAt()).isNull();
        assertThat(ended.getPauses()).isEqualTo(1);
        // Scores stay, and the session keeps how each player stood
        assertThat(roomUserRepository.findById(seat.getId()).orElseThrow().getPoints()).isEqualTo(150);
        assertThat(answers.findByRoomUserId(seat.getId())).hasSize(1);
        LabSessionPlayer boAtEnd = sessionPlayers.findBySessionIdOrderByJoinedAtAsc(ended.getId()).stream()
                .filter(player -> player.getUserId().equals(bo.getId())).findFirst().orElseThrow();
        assertThat(boAtEnd.getPoints()).isEqualTo(150);
        assertThat(boAtEnd.getSolved()).isEqualTo(1);

        // The next start is a new session nobody joined yet
        act(room, "lab/start", null, staff);
        assertThat(session(room).getNumber()).isEqualTo(2);
        assertThat(joined(session(room))).isEmpty();
        assertThat(environment(room, token(bo)).get("joined").asBoolean()).isFalse();
        assertThat(environment(room, token(bo)).get("trackerId").isNull()).isTrue();
    }

    @Test
    void staffSeeEverySessionWithWhoJoinedAndHowTheyStood() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);
        RoomUser seat = join(ana, room);
        act(room, "lab/start", null, staff);
        join(room, ana);
        seat.setPoints(40);
        seat = roomUserRepository.save(seat);
        act(room, "lab/stop", null, staff);
        seat.setPoints(90);
        roomUserRepository.save(seat);
        act(room, "lab/start", null, staff);

        String url = "/api/room/" + room.getId() + "/manage/sessions";
        call(get(url), token(ana)).andExpect(status().isForbidden());
        JsonNode list = data(call(get(url), staff).andExpect(status().isOk()).andReturn());
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("number").asInt()).isEqualTo(2);
        assertThat(list.get(0).get("endedAt").isNull()).isTrue();
        assertThat(list.get(0).get("players")).isEmpty();
        JsonNode first = list.get(1);
        assertThat(first.get("startedBy").asText()).isEqualTo(facilitator.getUsername());
        assertThat(first.get("endedBy").asText()).isEqualTo(facilitator.getUsername());
        assertThat(first.get("endReason").asText()).isEqualTo("MANUAL");
        assertThat(first.get("players")).hasSize(1);
        assertThat(first.get("players").get(0).get("username").asText()).isEqualTo(ana.getUsername());
        // As of the end, not as of now
        assertThat(first.get("players").get(0).get("points").asInt()).isEqualTo(40);
        assertThat(first.get("players").get(0).get("solved").asInt()).isZero();
    }

    @Test
    void removedAndBannedPlayersCannotJoin() throws Exception {
        Room room = lab(EnvironmentMode.SHARED, null);
        User banned = user(Role.MEMBER, null);
        RoomUser seat = join(banned, room);
        seat.setRoomUserStatus(RoomUserStatus.BANNED);
        roomUserRepository.save(seat);
        act(room, "lab/start", null, token(facilitator));
        send(post(path(room, "join")), null, token(banned)).andExpect(status().isForbidden());
        assertThat(joined(session(room))).isEmpty();
    }

    @Test
    void theLabStartsAndStopsOnItsClockWithASessionEachTime() throws Exception {
        Instant opens = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS);
        Instant closes = opens.plus(Duration.ofHours(2));
        Room room = lab(EnvironmentMode.SHARED, null);
        room.setOpensAt(opens);
        room.setClosesAt(closes);
        room = roomRepository.save(room);

        labRunService.runSchedule(opens.minus(Duration.ofMinutes(10)));
        assertThat(copies()).isEmpty();
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);

        labRunService.runSchedule(opens);
        assertThat(reload(room).runState()).isEqualTo(LabRunState.RUNNING);
        assertThat(reload(room).getLabStateBy()).isEqualTo("system");
        assertThat(events(LabRunService.AUTO_STARTED, room.getId())).hasSize(1);
        assertThat(copiesIn(LabStatus.ACTIVE)).isEqualTo(1);
        assertThat(session(room).getStartedBy()).isEqualTo("system");
        assertThat(session(room).isOpen()).isTrue();

        // Stopped by hand, it is not started again for the same time, nor after a restart (state is stored)
        act(room, "lab/stop", null, token(facilitator));
        assertThat(session(room).getEndReason()).isEqualTo(LabSessionEnd.MANUAL);
        labRunService.runSchedule(opens.plus(Duration.ofMinutes(1)));
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(events(LabRunService.AUTO_STARTED, room.getId())).hasSize(1);

        act(room, "lab/start", null, token(facilitator));
        assertThat(session(room).getNumber()).isEqualTo(2);
        labRunService.runSchedule(closes);
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(copiesIn(LabStatus.ACTIVE)).isZero();
        assertThat(session(room).getEndReason()).isEqualTo(LabSessionEnd.SCHEDULE);
        assertThat(session(room).getEndedBy()).isEqualTo("system");
        labRunService.runSchedule(closes.plus(Duration.ofMinutes(3)));
        assertThat(events(LabRunService.AUTO_STOPPED, room.getId())).hasSize(1);
        assertThat(reload(room).getAutoStoppedFor()).isEqualTo(closes);
    }

    @Test
    void aMovedOpeningTimeActsAgainAndLabsOffTheScheduleWait() throws Exception {
        Instant opens = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS);
        Room manual = lab(EnvironmentMode.SHARED, null);
        manual.setOpensAt(opens);
        manual.setAutoRun(false);
        manual = roomRepository.save(manual);
        Room scheduled = lab(EnvironmentMode.SHARED, null);
        scheduled.setOpensAt(opens);
        scheduled = roomRepository.save(scheduled);

        labRunService.runSchedule(opens);
        assertThat(reload(manual).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(reload(scheduled).runState()).isEqualTo(LabRunState.RUNNING);

        act(scheduled, "lab/stop", null, token(facilitator));
        Room moved = reload(scheduled);
        moved.setOpensAt(opens.plus(Duration.ofHours(1)));
        roomRepository.save(moved);
        labRunService.runSchedule(opens.plus(Duration.ofHours(1)));
        assertThat(reload(scheduled).runState()).isEqualTo(LabRunState.RUNNING);
        assertThat(events(LabRunService.AUTO_STARTED, scheduled.getId())).hasSize(2);
    }

    @Test
    void playersCannotRunTheLab() throws Exception {
        Room room = lab(EnvironmentMode.PER_TEAM, null);
        String player = token(user(Role.MEMBER, null));
        for (String action : List.of("lab/start", "lab/pause", "lab/stop", "start", "pause", "stop", "rebuild")) {
            send(post(path(room, action)), null, player).andExpect(status().isForbidden());
        }
        // A facilitator of another lab neither
        String other = token(user(Role.FACILITATOR, null));
        send(post(path(room, "lab/start")), null, other).andExpect(status().isForbidden());
    }

    @Test
    void labsFromBeforeKeepRunningWhenACopyIsUpAndTheirPastTimesCountAsDone() {
        Instant past = Instant.now().minus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS);
        Room live = lab(EnvironmentMode.SHARED, null);
        live.setLabState(null);
        live.setOpensAt(past);
        live = roomRepository.save(live);
        labTrackerRepository.save(LabTracker.builder().labStarted(box).roomId(live.getId()).labStatus(LabStatus.ACTIVE).build());
        Room idle = lab(EnvironmentMode.SHARED, null);
        idle.setLabState(null);
        idle.setClosesAt(past);
        idle = roomRepository.save(idle);

        migrations.runStateForExistingLabs();
        labRunService.runSchedule(Instant.now());

        assertThat(reload(live).runState()).isEqualTo(LabRunState.RUNNING);
        assertThat(reload(live).getAutoStartedFor()).isEqualTo(past);
        assertThat(reload(idle).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(reload(idle).getAutoStoppedFor()).isEqualTo(past);
        assertThat(events(LabRunService.AUTO_STARTED, live.getId())).isEmpty();
        assertThat(events(LabRunService.AUTO_STOPPED, idle.getId())).isEmpty();
    }

    @Test
    void aFailedCopyWaitsForStaffInsteadOfStartingOnEveryJoin() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        User ana = user(Role.MEMBER, null);
        act(room, "lab/start", null, token(facilitator));
        labTrackerRepository.save(LabTracker.builder().labStarted(box).ownerUserId(ana.getId()).labStatus(LabStatus.FAILED)
                .remoteServer(server).build());

        JsonNode joined = join(room, ana);
        assertThat(joined.get("successful").asBoolean()).isFalse();
        assertThat(joined.get("environment").get("note").asText()).isEqualTo("Your copy could not start. Your instructor can start it again.");
        assertThat(mostAtOnce.get()).isZero();
    }

    @Test
    void labsRunningFromBeforeSessionsGetOneJoinedByTheirCopiesPlayers() {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        room.setLabState(LabRunState.RUNNING);
        room.setLabStateBy("ops");
        room = roomRepository.save(room);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, red);
        User cy = user(Role.MEMBER, null);
        User di = user(Role.MEMBER, null);
        labTrackerRepository.save(LabTracker.builder().labStarted(box).labOwner(red).labStatus(LabStatus.ACTIVE).build());
        labTrackerRepository.save(LabTracker.builder().labStarted(box).ownerUserId(cy.getId()).labStatus(LabStatus.ACTIVE).build());
        labTrackerRepository.save(LabTracker.builder().labStarted(box).ownerUserId(di.getId()).labStatus(LabStatus.STOPPED).build());

        migrations.sessionsForRunningLabs();
        migrations.sessionsForRunningLabs();

        assertThat(sessions.findByRoomIdOrderByNumberDesc(room.getId())).hasSize(1);
        assertThat(session(room).getStartedBy()).isEqualTo("ops");
        assertThat(joined(session(room))).containsExactlyInAnyOrder(ana.getId(), bo.getId(), cy.getId());
    }

    @Test
    void resettingAllProgressClearsScoresButKeepsSeatsAndSessions() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        String staff = token(facilitator);
        CTFEntity question = ctfEntityRepository.save(challenge(room, "First", null, 0));
        RoomUser seat = join(ana, room);
        seat.setPoints(150);
        seat = roomUserRepository.save(seat);
        answers.save(CTFEntityAnswer.builder().roomUser(seat).ctfEntity(question).correct(true).attempts(1).score(150).build());
        teamAwards.save(TeamPointsAward.builder().roomId(room.getId()).teamId(red.getId()).teamName(red.getName()).points(20)
                .reason("Fast").build());
        act(room, "lab/start", null, staff);
        join(room, ana);
        act(room, "lab/stop", null, staff);

        String url = "/api/room/" + room.getId() + "/manage/reset-all";
        send(post(url), Map.of("reason", "Dry run", "confirm", true), token(ana)).andExpect(status().isForbidden());
        send(post(url), Map.of("reason", "Dry run"), staff).andExpect(status().isBadRequest());
        send(post(url), Map.of("reason", " ", "confirm", true), staff).andExpect(status().isBadRequest());
        JsonNode reset = data(send(post(url), Map.of("reason", "Dry run", "confirm", true), staff).andExpect(status().isOk()).andReturn());

        assertThat(reset.get("players").asInt()).isEqualTo(1);
        assertThat(reset.get("answers").asInt()).isEqualTo(1);
        assertThat(reset.get("teamAwards").asInt()).isEqualTo(1);
        RoomUser after = roomUserRepository.findById(seat.getId()).orElseThrow();
        assertThat(after.getPoints()).isZero();
        assertThat(after.getPointsHistory()).last().satisfies(entry -> assertThat(entry.getReason()).contains("Dry run"));
        assertThat(answers.findByRoomUserId(seat.getId())).isEmpty();
        assertThat(teamAwards.findByRoomId(room.getId())).isEmpty();
        assertThat(events("LAB_PROGRESS_RESET", room.getId())).hasSize(1);
        // The session keeps how Ana stood when it ended
        LabSessionPlayer kept = sessionPlayers.findBySessionIdOrderByJoinedAtAsc(session(room).getId()).getFirst();
        assertThat(kept.getPoints()).isEqualTo(150);
        assertThat(kept.getSolved()).isEqualTo(1);
    }
}
