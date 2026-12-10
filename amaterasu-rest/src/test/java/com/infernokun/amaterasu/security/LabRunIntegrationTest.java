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

/** Staff start, pause and stop whole labs, prepare copies ahead, and labs run themselves on their clock. */
@SpringBootTest
@AutoConfigureMockMvc
class LabRunIntegrationTest extends IntegrationSupport {
    @MockitoBean LabActionService labActionService;
    @Autowired AESUtil aesUtil;
    @Autowired LabRunService labRunService;
    @Autowired PlayerCopyWaitRepository waits;
    @Autowired DataMigrations migrations;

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

    @Test
    void sharedLabsStartOnArrivalOnceStartedAndPauseAndStopWithTheLab() throws Exception {
        Room room = lab(EnvironmentMode.SHARED, null);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);

        assertThat(act(room, "arrive", null, token(ana)).get("environment").get("trackerId").isNull()).isTrue();
        JsonNode started = act(room, "lab/start", null, staff);
        assertThat(started.get("environment").get("labState").asText()).isEqualTo("RUNNING");
        assertThat(started.get("environment").get("labRun").get("changedBy").asText()).isEqualTo(facilitator.getUsername());
        assertThat(events(LabRunService.STARTED, room.getId())).hasSize(1);
        assertThat(act(room, "arrive", null, token(ana)).get("environment").get("status").asText()).isEqualTo("RUNNING");
        assertThat(copies()).hasSize(1);
        assertThat(copies().getFirst().isShared()).isTrue();

        JsonNode paused = act(room, "lab/pause", null, staff);
        assertThat(paused.get("environment").get("labState").asText()).isEqualTo("PAUSED");
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);
        // Arriving on a paused lab does nothing
        JsonNode waiting = act(room, "arrive", null, token(ana));
        assertThat(waiting.get("message").asText()).isEqualTo("Your instructor paused this lab.");
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);

        String firstStart = reload(room).getLabStartedAt().toString();
        act(room, "lab/start", null, staff);
        assertThat(reload(room).getLabStartedAt().toString()).isNotEqualTo(firstStart);
        act(room, "arrive", null, token(ana));
        assertThat(copiesIn(LabStatus.ACTIVE)).isEqualTo(1);

        JsonNode stopped = act(room, "lab/stop", null, staff);
        assertThat(stopped.get("environment").get("labState").asText()).isEqualTo("STOPPED");
        assertThat(copiesIn(LabStatus.STOPPED)).isEqualTo(1);
        assertThat(environment(room, token(ana)).get("note").asText()).isEqualTo("Waiting for your instructor to start this lab.");
        assertThat(events(LabRunService.STOPPED, room.getId())).hasSize(1);
    }

    @Test
    void stopLabStopsEveryCopyAndEmptiesTheLine() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, 1);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, null);
        User cy = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", null, staff);
        act(room, "arrive", null, token(ana));
        act(room, "arrive", null, token(bo));
        act(room, "arrive", null, token(cy));
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(2);

        act(room, "lab/pause", null, staff);
        assertThat(copiesIn(LabStatus.PAUSED)).isEqualTo(1);
        // Paused copies hold no slot, but the line waits for the lab
        assertThat(copiesIn(LabStatus.ACTIVE)).isZero();

        act(room, "lab/stop", null, staff);
        assertThat(copiesIn(LabStatus.ACTIVE) + copiesIn(LabStatus.PAUSED)).isZero();
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);
    }

    @Test
    void preparingCopiesRunsAFewAtATimeWithinTheLimit() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, 3);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        user(Role.MEMBER, red);
        List<User> solo = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            solo.add(user(Role.MEMBER, null));
        }
        List<String> playerIds = new ArrayList<>(solo.stream().map(User::getId).toList());
        playerIds.add(ana.getId());

        JsonNode prepared = act(room, "lab/prepare", Map.of("teamIds", List.of(red.getId()), "playerIds", playerIds), token(facilitator));

        // Red once (Ana is on it), four players: three copies within the limit, two in line
        JsonNode progress = prepared.get("environment").get("labRun").get("prepare");
        assertThat(progress.get("total").asInt()).isEqualTo(5);
        assertThat(progress.get("ready").asInt()).isEqualTo(3);
        assertThat(progress.get("waiting").asInt()).isEqualTo(2);
        assertThat(progress.get("failed").asInt()).isZero();
        assertThat(progress.get("done").asBoolean()).isTrue();
        assertThat(copiesIn(LabStatus.ACTIVE)).isEqualTo(3);
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).hasSize(2);
        // VM labs start at most two at a time
        assertThat(mostAtOnce.get()).isBetween(1, 2);
        assertThat(events(LabRunService.PREPARED, room.getId())).hasSize(1);
        // Prepared before the lab starts, players still wait for it
        assertThat(environment(room, token(ana)).get("labState").asText()).isEqualTo("STOPPED");
    }

    @Test
    void stoppingOrPausingTheLabClearsWhatTheLastPrepareSaid() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, 3);
        user(Role.MEMBER, null);
        user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", null, staff);

        act(room, "lab/prepare", Map.of("everyone", true), staff);
        assertThat(prepareOf(room, staff).path("done").asBoolean()).isTrue();

        act(room, "lab/pause", null, staff);
        assertThat(prepareOf(room, staff).isMissingNode() || prepareOf(room, staff).isNull()).isTrue();

        act(room, "lab/prepare", Map.of("everyone", true), staff);
        act(room, "lab/stop", null, staff);
        assertThat(prepareOf(room, staff).isMissingNode() || prepareOf(room, staff).isNull()).isTrue();
    }

    private JsonNode prepareOf(Room room, String token) throws Exception {
        return environment(room, token).path("labRun").path("prepare");
    }

    @Test
    void containerLabsPrepareSixAtATimeAndEveryoneMeansEveryPlayer() throws Exception {
        box.setLabType(LabType.DOCKER_COMPOSE);
        box.setVmIds(new ArrayList<>());
        labRepository.save(box);
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        server(ServerType.DOCKER_HOST, true);
        List<User> mine = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            mine.add(user(Role.MEMBER, null));
        }
        int batch = labRunService.batchSize(room);
        assertThat(batch).isEqualTo(6);

        act(room, "lab/prepare", Map.of("everyone", true), token(facilitator));

        assertThat(mostAtOnce.get()).isLessThanOrEqualTo(6);
        for (User player : mine) {
            assertThat(copies()).anyMatch(tracker -> player.getId().equals(tracker.getOwnerUserId())
                    && tracker.getLabStatus() == LabStatus.ACTIVE);
        }
        // Staff accounts get no copy
        assertThat(copies()).noneMatch(tracker -> facilitator.getId().equals(tracker.getOwnerUserId()));
    }

    @Test
    void theLabStartsAndStopsOnItsClockAndPreparesItsRosterAhead() throws Exception {
        Instant opens = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS);
        Instant closes = opens.plus(Duration.ofHours(2));
        Room room = lab(EnvironmentMode.SHARED, null);
        room.setOpensAt(opens);
        room.setClosesAt(closes);
        room.setPrepareLeadMinutes(10);
        room = roomRepository.save(room);
        act(room, "lab/roster", Map.of("everyone", true), token(facilitator));

        labRunService.runSchedule(opens.minus(Duration.ofMinutes(11)));
        assertThat(copies()).isEmpty();
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);

        // Ten minutes ahead: the roster's copies, but the lab is not started yet
        labRunService.runSchedule(opens.minus(Duration.ofMinutes(10)));
        assertThat(copiesIn(LabStatus.ACTIVE)).isEqualTo(1);
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(reload(room).getPreparedFor()).isEqualTo(opens);
        labRunService.runSchedule(opens.minus(Duration.ofMinutes(5)));
        assertThat(events(LabRunService.AUTO_PREPARED, room.getId())).hasSize(1);

        labRunService.runSchedule(opens);
        assertThat(reload(room).runState()).isEqualTo(LabRunState.RUNNING);
        assertThat(reload(room).getLabStateBy()).isEqualTo("system");
        assertThat(events(LabRunService.AUTO_STARTED, room.getId())).hasSize(1);

        // Stopped by hand, it is not started again for the same time, nor after a restart (state is stored)
        act(room, "lab/stop", null, token(facilitator));
        labRunService.runSchedule(opens.plus(Duration.ofMinutes(1)));
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(events(LabRunService.AUTO_STARTED, room.getId())).hasSize(1);

        act(room, "lab/start", null, token(facilitator));
        labRunService.runSchedule(closes);
        assertThat(reload(room).runState()).isEqualTo(LabRunState.STOPPED);
        assertThat(copiesIn(LabStatus.ACTIVE)).isZero();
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
        for (String action : List.of("lab/start", "lab/pause", "lab/stop", "lab/prepare", "lab/roster", "start", "pause", "stop", "rebuild")) {
            send(post(path(room, action)), Map.of("everyone", true), player).andExpect(status().isForbidden());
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
    void aFailedCopyWaitsForStaffInsteadOfStartingOnEveryArrival() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER, null);
        User ana = user(Role.MEMBER, null);
        act(room, "lab/start", null, token(facilitator));
        labTrackerRepository.save(LabTracker.builder().labStarted(box).ownerUserId(ana.getId()).labStatus(LabStatus.FAILED)
                .remoteServer(server).build());

        JsonNode arrived = act(room, "arrive", null, token(ana));
        assertThat(arrived.get("successful").asBoolean()).isFalse();
        assertThat(arrived.get("environment").get("note").asText()).isEqualTo("Your copy could not start. Your instructor can start it again.");
        assertThat(mostAtOnce.get()).isZero();
    }

}
