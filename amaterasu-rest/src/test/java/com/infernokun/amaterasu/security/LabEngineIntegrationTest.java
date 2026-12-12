package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.entity.lab.InterruptedStarts;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * How copy actions use the database while servers work, and what a restart mid-start leaves. Requests keep no entity
 * manager open, as in production (application-local.yml), so pooled connections in use show only what lab actions hold.
 */
@SpringBootTest(properties = "spring.jpa.open-in-view=false")
@AutoConfigureMockMvc
class LabEngineIntegrationTest extends IntegrationSupport {
    @MockitoBean LabActionService labActionService;
    @Autowired InterruptedStarts interruptedStarts;
    @Autowired LabTrackerService labTrackerService;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.infernokun.amaterasu.components.LabActionGuard guard;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired com.infernokun.amaterasu.services.alt.ProxmoxService.DeployProgress deployProgress;
    @Autowired com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService labEnvironmentService;
    @Autowired com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine playerCopyLine;
    @Autowired com.infernokun.amaterasu.services.entity.lab.LabRunService labRunService;
    @Autowired com.infernokun.amaterasu.repositories.lab.LabRunJobMarkRepository labRunJobMarks;

    private final List<String> inTransaction = new CopyOnWriteArrayList<>();
    /** Pooled connections in use while a server call is in flight. */
    private final List<Integer> connectionsDuringCalls = new CopyOnWriteArrayList<>();
    /** The stored row while the server works: starting since, and the server's id. */
    private final List<Map<String, Object>> storedWhileStarting = new CopyOnWriteArrayList<>();
    private Lab box;
    private User facilitator;
    private RemoteServer server;

    @BeforeEach
    void setUp() {
        server = server(ServerType.PROXMOX, true);
        box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.VIRTUAL_MACHINE)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003))).build());
        facilitator = user(Role.FACILITATOR, null);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            noteTransaction("start");
            LabTracker tracker = call.getArgument(0);
            // Its own connection: only what was committed shows
            storedWhileStarting.add(jdbc.queryForMap("SELECT starting_since, remote_server_id FROM lab_tracker WHERE id = ?",
                    tracker.getId()));
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(170).name("box").status("running").build())));
            return new LabActionResult(true, tracker, "started");
        });
        when(labActionService.pauseLab(any(), any())).thenAnswer(call -> {
            noteTransaction("pause");
            return new LabActionResult(true, call.getArgument(0), "paused");
        });
        when(labActionService.teardownLab(any(), any())).thenAnswer(call -> {
            noteTransaction("teardown");
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>());
            return new LabActionResult(true, tracker, "torn down");
        });
    }

    private void noteTransaction(String action) {
        if (dataSource instanceof com.zaxxer.hikari.HikariDataSource pool && pool.getHikariPoolMXBean() != null) {
            connectionsDuringCalls.add(pool.getHikariPoolMXBean().getActiveConnections());
        }
        // A scope without a transaction still binds an entity manager, which holds its connection
        if (TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isSynchronizationActive()) {
            StringBuilder where = new StringBuilder(action + " on " + Thread.currentThread().getName() + ":");
            for (StackTraceElement frame : new Throwable().getStackTrace()) {
                if (frame.getClassName().startsWith("com.infernokun") && !frame.getClassName().contains("Test")) {
                    where.append(' ').append(frame.getClassName().replace("com.infernokun.amaterasu.", ""))
                            .append('.').append(frame.getMethodName());
                }
            }
            inTransaction.add(where.toString());
        }
    }

    private Room lab(EnvironmentMode mode) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("Go").environment(box).environmentMode(mode)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private JsonNode act(Room room, String action, String token) throws Exception {
        return data(send(post("/api/room/" + room.getId() + "/environment/" + action), null, token)
                .andExpect(status().isOk()).andReturn());
    }

    private LabTracker copyOf(User player) {
        return labTrackerRepository.findByLabStarted(box).stream()
                .filter(tracker -> player.getId().equals(tracker.getOwnerUserId())).findFirst().orElseThrow();
    }

    @Test
    void serversAreCalledWithNoTransactionOpenAndEveryResultIsSaved() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", staff);

        act(room, "join", token(ana));
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(copyOf(ana).getStartingSince()).isNull();
        // The start was recorded, with its server, before the server was called
        assertThat(storedWhileStarting).singleElement().satisfies(stored -> {
            assertThat(stored.get("STARTING_SINCE")).isNotNull();
            assertThat(stored.get("REMOTE_SERVER_ID")).isEqualTo(copyOf(ana).getRemoteServer().getId());
        });

        act(room, "lab/pause", staff);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.PAUSED);
        act(room, "lab/stop", staff);
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.STOPPED);

        assertThat(inTransaction).isEmpty();
        // Nothing holds a pooled connection while the servers work
        assertThat(connectionsDuringCalls).isNotEmpty().containsOnly(0);
    }

    @Test
    void whatADeployMakesIsSavedAsItIsMade() {
        LabTracker tracker = labTrackerRepository.save(LabTracker.builder().labStarted(box).labStatus(LabStatus.NONE)
                .remoteServer(server).startingSince(Instant.now()).build());
        tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(412).name("box").build())));
        tracker.setBridges(new ArrayList<>(List.of("abr9")));

        deployProgress.recorded(tracker);

        LabTracker stored = labTrackerRepository.findById(tracker.getId()).orElseThrow();
        assertThat(stored.getVms()).extracting(ProxmoxVM::getVmid).containsExactly(412);
        assertThat(stored.getBridges()).containsExactly("abr9");
        assertThat(stored.getStartingSince()).isNotNull();
    }

    @Test
    void aStartThatThrowsLeavesTheCopyFailedWhereItRan() throws Exception {
        doThrow(new IllegalStateException("node went away")).when(labActionService).startLab(any(), any());
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        act(room, "lab/start", token(facilitator));

        act(room, "join", token(ana));

        LabTracker copy = copyOf(ana);
        assertThat(copy.getLabStatus()).isEqualTo(LabStatus.FAILED);
        assertThat(copy.getRemoteServer()).isNotNull();
        assertThat(copy.getStartingSince()).isNull();
        assertThat(events("LAB_ACTION_FAILED", copy.getId())).singleElement()
                .satisfies(event -> assertThat(event.getDetail()).contains("node went away"));
    }

    @Test
    void aCopyLeftMidStartByARestartBecomesFailedSoStopRemovesIt() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        act(room, "lab/start", token(facilitator));
        LabTracker cutOff = labTrackerRepository.save(LabTracker.builder().labStarted(box).ownerUserId(ana.getId())
                .labStatus(LabStatus.NONE).remoteServer(server).startingSince(Instant.parse("2020-01-01T00:00:00Z")).build());
        // A start this run began is left to finish
        LabTracker begunSinceBoot = labTrackerRepository.save(LabTracker.builder().labStarted(box)
                .ownerUserId(user(Role.MEMBER, null).getId()).labStatus(LabStatus.NONE).remoteServer(server)
                .startingSince(Instant.now()).build());

        assertThat(interruptedStarts.failInterrupted()).isEqualTo(1);
        assertThat(labTrackerRepository.findById(begunSinceBoot.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.NONE);
        LabTracker failed = labTrackerRepository.findById(cutOff.getId()).orElseThrow();
        assertThat(failed.getLabStatus()).isEqualTo(LabStatus.FAILED);
        assertThat(failed.getStartingSince()).isNull();
        assertThat(events("LAB_ACTION_FAILED", cutOff.getId())).singleElement()
                .satisfies(event -> assertThat(event.getDetail()).contains("interrupted by a restart"));

        act(room, "lab/stop", token(facilitator));
        assertThat(labTrackerRepository.findById(cutOff.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.STOPPED);
    }

    @Test
    void progressIsSavedAtOnceWithoutTouchingTheVersion() {
        LabTracker tracker = labTrackerRepository.save(LabTracker.builder().labStarted(box).labStatus(LabStatus.NONE)
                .remoteServer(server).build());
        Integer version = tracker.getVersioning();
        tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(321).name("box").build())));
        tracker.setBridges(new ArrayList<>(List.of("abr7")));

        labTrackerService.saveProgress(tracker);

        LabTracker stored = labTrackerRepository.findById(tracker.getId()).orElseThrow();
        assertThat(stored.getVms()).extracting(ProxmoxVM::getVmid).containsExactly(321);
        assertThat(stored.getBridges()).containsExactly("abr7");
        assertThat(stored.getVersioning()).isEqualTo(version);
        // The start's own tracker still saves at the end
        tracker.setLabStatus(LabStatus.ACTIVE);
        assertThat(labTrackerService.updateLabTracker(tracker).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
    }

    @Test
    void aCopyThatCameUpAfterTheLabStoppedIsStoppedToo() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        act(room, "lab/start", token(facilitator));
        org.mockito.Mockito.doAnswer(call -> {
            // Stop lands while the copy is still starting: its tracker is not deployed yet, so Stop does not see it
            Room stopped = roomRepository.findById(room.getId()).orElseThrow();
            stopped.setLabState(com.infernokun.amaterasu.models.enums.LabRunState.STOPPED);
            stopped.setLabStateAt(Instant.now());
            roomRepository.save(stopped);
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(171).name("box").status("running").build())));
            return new LabActionResult(true, tracker, "started");
        }).when(labActionService).startLab(any(), any());

        act(room, "join", token(ana));

        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.STOPPED);
        org.mockito.Mockito.verify(labActionService).teardownLab(any(), any());
    }

    @Test
    void stopWaitsForACopyBusyWithAnotherActionThenStopsIt() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", staff);
        act(room, "join", token(ana));
        String id = copyOf(ana).getId();
        assertThat(guard.tryAcquire(id, com.infernokun.amaterasu.components.LabActionGuard.PAUSING)).isTrue();
        Thread release = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            guard.release(id);
        });
        release.start();

        JsonNode stopped = act(room, "lab/stop", staff);

        assertThat(stopped.get("message").asText()).contains("1 copy stopped").doesNotContain("did not");
        // The job is over: nothing keeps the lab's controls disabled
        assertThat(stopped.get("environment").get("labRun").get("busy").isNull()).isTrue();
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.STOPPED);
    }

    @Test
    void aPauseThatFailsLeavesTheCopyRunningRatherThanFailed() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", staff);
        act(room, "join", token(ana));
        org.mockito.Mockito.doAnswer(call -> new LabActionResult(false, call.getArgument(0), "VM 170 did not shut down"))
                .when(labActionService).pauseLab(any(), any());

        JsonNode paused = act(room, "lab/pause", staff);

        assertThat(paused.get("message").asText()).contains("did not shut down");
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(events("LAB_ACTION_FAILED", copyOf(ana).getId())).isNotEmpty();
    }

    @Test
    void aPauseThatStoppedSomeMachinesLeavesTheCopyPausedWithANoteForItsPlayer() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", staff);
        act(room, "join", token(ana));
        org.mockito.Mockito.doAnswer(call -> new LabActionResult(false, call.getArgument(0), "VM 171 did not shut down"))
                .when(labActionService).pauseLab(any(), any());
        when(labActionService.machines(any(), any())).thenReturn(LabActionService.Machines.PARTLY);

        act(room, "lab/pause", staff);

        LabTracker copy = copyOf(ana);
        assertThat(copy.getLabStatus()).isEqualTo(LabStatus.PAUSED);
        assertThat(copy.getAutoPauseReason()).isEqualTo(com.infernokun.amaterasu.services.entity.lab.LabService.PAUSE_UNFINISHED);
        assertThat(events("LAB_ACTION_FAILED", copy.getId())).isNotEmpty();

        // Everything down after all: paused, and not a failure
        User bo = user(Role.MEMBER, null);
        act(room, "lab/start", staff);
        act(room, "join", token(bo));
        when(labActionService.machines(any(), any())).thenReturn(LabActionService.Machines.DOWN);
        act(room, "lab/pause", staff);
        assertThat(copyOf(bo).getLabStatus()).isEqualTo(LabStatus.PAUSED);
        assertThat(copyOf(bo).getAutoPauseReason()).isNull();
        assertThat(events("LAB_ACTION_FAILED", copyOf(bo).getId())).isEmpty();
    }

    @Test
    void aStaffStartIsStoppedWhenTheLabStoppedWhileItRan() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);
        String staff = token(facilitator);
        act(room, "lab/start", staff);
        // Stop lands while the copy starts
        org.mockito.Mockito.doAnswer(call -> {
            Room stored = roomRepository.findById(room.getId()).orElseThrow();
            stored.setLabState(com.infernokun.amaterasu.models.enums.LabRunState.STOPPED);
            stored.setLabStateAt(Instant.now());
            roomRepository.save(stored);
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(172).name("box").status("running").build())));
            return new LabActionResult(true, tracker, "started");
        }).when(labActionService).startLab(any(), any());

        // Answered as not started: the lab stopped meanwhile
        send(post("/api/room/" + room.getId() + "/environment/start"), Map.of("target", "player:" + ana.getId()), staff)
                .andExpect(status().isBadRequest());

        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.STOPPED);
    }

    @Test
    void aStaffStartInAStoppedLabThatStaysStoppedKeepsRunning() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        User ana = user(Role.MEMBER, null);

        send(post("/api/room/" + room.getId() + "/environment/start"), Map.of("target", "player:" + ana.getId()),
                token(facilitator)).andExpect(status().isOk());

        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
    }

    @Test
    void aStartQueuedForASessionThatEndedStartsNothing() throws Exception {
        Room room = lab(EnvironmentMode.PER_PLAYER);
        act(room, "lab/start", token(facilitator));
        User ana = user(Role.MEMBER, null);
        String ended = labEnvironmentService.sessionOf(room);
        act(room, "lab/stop", token(facilitator));
        act(room, "lab/start", token(facilitator));
        Room fresh = roomRepository.findById(room.getId()).orElseThrow();
        var ticket = playerCopyLine.admit(fresh, com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner.player(ana.getId()),
                ana.getId(), false);

        LabActionResult result = labEnvironmentService.startFromLine(fresh, new com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Admitted(
                ticket, com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner.player(ana.getId()), ana.getId()), ended);

        assertThat(result.isSuccessful()).isFalse();
        assertThat(copyOf(ana).getLabStatus()).isEqualTo(LabStatus.NONE);
        assertThat(playerCopyLine.starting(copyOf(ana).getId())).isFalse();
    }

    @Test
    void aStopCutOffByARestartIsFinishedAtBoot() {
        Instant stateAt = Instant.parse("2026-12-11T10:00:00Z");
        Room room = roomRepository.save(Room.builder().name(unique("lab")).scenario("Go").environment(box)
                .environmentMode(EnvironmentMode.PER_PLAYER).labState(com.infernokun.amaterasu.models.enums.LabRunState.STOPPED)
                .labStateAt(stateAt).facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
        User ana = user(Role.MEMBER, null);
        LabTracker left = labTrackerRepository.save(LabTracker.builder().labStarted(box).ownerUserId(ana.getId())
                .labStatus(LabStatus.ACTIVE).remoteServer(server).build());
        labRunJobMarks.save(com.infernokun.amaterasu.models.entities.lab.LabRunJobMark.builder().roomId(room.getId())
                .kind("STOPPING").stateAt(stateAt).byUsername("staff").build());
        // A mark for a lab that changed since is dropped without acting
        Room changed = roomRepository.save(Room.builder().name(unique("lab")).scenario("Go").environment(box)
                .environmentMode(EnvironmentMode.PER_PLAYER).labState(com.infernokun.amaterasu.models.enums.LabRunState.RUNNING)
                .labStateAt(stateAt.plusSeconds(60)).build());
        labRunJobMarks.save(com.infernokun.amaterasu.models.entities.lab.LabRunJobMark.builder().roomId(changed.getId())
                .kind("STOPPING").stateAt(stateAt).build());

        assertThat(labRunService.finishInterrupted()).isEqualTo(1);

        assertThat(labTrackerRepository.findById(left.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.STOPPED);
        assertThat(labRunJobMarks.findAll()).isEmpty();
    }

    @Test
    void aJoinThatFindsNoOpenSessionOpensNoneAndStartsNothing() throws Exception {
        // As when Stop ends the session between the join reading the lab and recording the player
        Room room = roomRepository.save(Room.builder().name(unique("lab")).scenario("Go").environment(box)
                .environmentMode(EnvironmentMode.PER_PLAYER).labState(com.infernokun.amaterasu.models.enums.LabRunState.RUNNING)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
        User ana = user(Role.MEMBER, null);

        JsonNode joined = data(send(post("/api/room/" + room.getId() + "/environment/join"), null, token(ana))
                .andExpect(status().isOk()).andReturn());

        assertThat(joined.get("successful").asBoolean()).isFalse();
        assertThat(labSessionService.current(room.getId())).isEmpty();
        assertThat(labTrackerRepository.findByLabStarted(box).stream()
                .filter(tracker -> ana.getId().equals(tracker.getOwnerUserId()))).isEmpty();
    }
}
