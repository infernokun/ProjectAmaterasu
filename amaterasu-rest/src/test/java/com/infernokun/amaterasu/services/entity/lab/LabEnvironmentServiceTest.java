package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView.EnvironmentCopy;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Credit;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Where each copy is, starting one whose server is offline, and rebuilding one. */
class LabEnvironmentServiceTest {
    private final LabTrackerService trackers = mock(LabTrackerService.class);
    private final LabService labs = mock(LabService.class);
    private final EnvironmentAvailabilityService availability = mock(EnvironmentAvailabilityService.class);
    private final LabActionGuard guard = mock(LabActionGuard.class);
    private final RemoteServerService servers = mock(RemoteServerService.class);
    private final AuditService audit = mock(AuditService.class);
    private final PlayerCopyLine line = mock(PlayerCopyLine.class);
    private LabEnvironmentService service;

    private RemoteServer mockNode;
    private RemoteServer proxmox2;
    private Room room;
    private LabTracker shared;

    @BeforeEach
    void setUp() {
        service = new LabEnvironmentService(trackers, labs, servers, mock(CurrentUser.class),
                guard, mock(TeamRepository.class), mock(UserRepository.class), mock(TeamResolver.class),
                availability, audit, mock(ApplicationEventPublisher.class), line, new CopyLaunches(false), mock(LabSessionService.class),
                mock(SecurityOnionDatasets.class), mock(RoomRepository.class), new LabRunJobs(false));
        mockNode = server("s1", "proxmox-mock", LabStatus.ACTIVE);
        proxmox2 = server("s2", "proxmox2", LabStatus.OFFLINE);
        Lab hunt = Lab.builder().name("Linux Box Hunt").labType(LabType.VIRTUAL_MACHINE).vmIds(List.of(9003, 9004))
                .published(true).build();
        hunt.setId("l1");
        room = Room.builder().name("Linux Box Hunt").environment(hunt).environmentMode(EnvironmentMode.SHARED).build();
        room.setId("r1");
        shared = LabTracker.builder().labStarted(hunt).roomId("r1").labStatus(LabStatus.FAILED).remoteServer(proxmox2).build();
        shared.setId("t1");
        when(trackers.findSharedCopy("r1", hunt)).thenReturn(Optional.of(shared));
        when(availability.placement(hunt)).thenReturn(Optional.of(mockNode));
        // Staff starting the shared copy are admitted like the lab's own start of it
        when(line.admit(eq(room), eq(PlayerCopyLine.Owner.shared()), any(), anyBoolean()))
                .thenAnswer(call -> new PlayerCopyLine.Ticket(PlayerCopyLine.Outcome.ADMITTED, shared, 0, null, 0));
    }

    private static RemoteServer server(String id, String name, LabStatus status) {
        RemoteServer server = RemoteServer.builder().name(name).serverType(ServerType.PROXMOX)
                .remoteServerStats(RemoteServerStats.builder().status(status).availableRam(8f).build()).build();
        server.setId(id);
        return server;
    }

    /** A player's join that lands in line, with the lab's cap and how many copies run. */
    private String lineMessage(Integer limit, int running, boolean noRoom) {
        Room perPlayer = Room.builder().name("Hunt").environment(room.getEnvironment())
                .environmentMode(EnvironmentMode.PER_PLAYER).labState(LabRunState.RUNNING).maxPlayerCopies(limit).build();
        perPlayer.setId("r2");
        User ana = User.builder().username("ana").build();
        ana.setId("u1");
        Placement refused = noRoom ? new Placement(null, "full", null) : null;
        when(line.admit(eq(perPlayer), any(), any(), anyBoolean()))
                .thenReturn(new PlayerCopyLine.Ticket(PlayerCopyLine.Outcome.WAITING, null, 2, limit, running, refused));
        return service.bringUp(perPlayer, ana).getOutput();
    }

    @Test
    void aPlayerInLineIsToldWhetherTheCapOrTheServersHoldThemBack() {
        String serversFull = LabEnvironmentService.NO_ROOM + " You are 2nd in line; your copy starts when room frees up.";
        // No cap: only the servers make a line
        assertThat(lineMessage(null, 5, false)).isEqualTo(serversFull);
        assertThat(lineMessage(null, 5, true)).isEqualTo(serversFull);
        // Under the cap, behind others waiting for room
        assertThat(lineMessage(6, 3, false)).isEqualTo(serversFull);
        assertThat(lineMessage(3, 3, false)).isEqualTo("All 3 copies are in use. You are 2nd in line; your copy starts when one frees up.");
        assertThat(lineMessage(3, 3, true)).isEqualTo(serversFull);
    }

    @Test
    void aDraftTellsPlayersOnlyThatItIsNotReady() {
        room.getEnvironment().setPublished(false);
        assertThat(service.view(room, null, false).note()).isEqualTo("This lab isn't ready yet.");
        assertThat(service.view(room, null, true).note())
                .isEqualTo("Linux Box Hunt is still a draft. Its authors publish it before it can start.");
    }

    @Test
    void aCopyNamesItsServerAndWhereAFreshOneCanStartWhenThatServerIsOffline() {
        EnvironmentCopy copy = service.copies(room).getFirst();
        assertThat(copy.server()).isEqualTo("proxmox2");
        assertThat(copy.serverOnline()).isFalse();
        assertThat(copy.startsOn()).isEqualTo("proxmox2");
        assertThat(copy.freshOn()).isEqualTo("proxmox-mock");
    }

    @Test
    void aCopyWithNothingDeployedStartsWhereNewCopiesDo() {
        shared.setLabStatus(LabStatus.STOPPED);
        EnvironmentCopy copy = service.copies(room).getFirst();
        assertThat(copy.server()).isNull();
        assertThat(copy.startsOn()).isEqualTo("proxmox-mock");
        assertThat(copy.freshOn()).isNull();
    }

    @Test
    void startingACopyOnAnOfflineServerExplainsAndOffersAFreshCopy() {
        LabActionResult result = service.start(room, "shared", null, false);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("proxmox2, which is offline").contains("fresh copy on proxmox-mock");
        verify(labs, never()).startLab(anyString(), any(), anyString(), any());
        verify(labs, never()).moveLab(anyString(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void aFreshStartLeavesTheOfflineCopyAndStartsOnAnotherServer() {
        Placement placement = new Placement(mockNode, null, null);
        when(availability.reserve(room.getEnvironment(), null)).thenReturn(placement);
        when(labs.moveLab("t1", mockNode, true, true)).thenReturn(new LabActionResult(true, shared, "started"));
        assertThat(service.start(room, "shared", null, true).isSuccessful()).isTrue();
        verify(labs).moveLab("t1", mockNode, true, true);
        verify(availability).release(placement, true, List.of());
    }

    @Test
    void withNowhereElseToGoItSaysToBringTheServerBack() {
        when(availability.placement(room.getEnvironment())).thenReturn(Optional.empty());
        when(availability.reserve(room.getEnvironment(), null)).thenReturn(new Placement(null, null, null));
        LabActionResult result = service.start(room, "shared", null, true);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("Bring proxmox2 back");
        verify(labs, never()).moveLab(anyString(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void aNewCopyHoldsItsServerUntilTheStartIsDone() {
        shared.setLabStatus(LabStatus.STOPPED);
        Placement placement = new Placement(mockNode, null, null);
        when(availability.reserve(room.getEnvironment(), null, null)).thenReturn(placement);
        LabTracker started = LabTracker.builder().vms(List.of(ProxmoxVM.builder().vmid(200).build(),
                ProxmoxVM.builder().vmid(201).build())).build();
        when(labs.startLab(any(), any(), any(), any())).thenReturn(new LabActionResult(true, started, "started"));

        assertThat(service.start(room, "shared", null, false).isSuccessful()).isTrue();
        verify(labs).startLab("l1", null, "t1", mockNode);
        verify(availability).release(placement, true, List.of(200, 201));
    }

    @Test
    void aFailedStartGivesItsHoldBack() {
        shared.setLabStatus(LabStatus.STOPPED);
        Placement placement = new Placement(mockNode, null, null);
        when(availability.reserve(room.getEnvironment(), null, null)).thenReturn(placement);
        when(labs.startLab(any(), any(), any(), any())).thenReturn(new LabActionResult(false, shared, "clone failed"));

        assertThat(service.start(room, "shared", null, false).isSuccessful()).isFalse();
        verify(availability).release(placement, false, List.of());
    }

    @Test
    void withNoRoomItSaysWhyAndStartsNothing() {
        shared.setLabStatus(LabStatus.STOPPED);
        String why = "No Proxmox node has room for Linux Box Hunt: it needs 3 GB, the most free is 1.4 GB on proxmox-mock.";
        when(availability.reserve(room.getEnvironment(), null, null)).thenReturn(new Placement(null, why, null));

        LabActionResult result = service.start(room, "shared", null, false);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).isEqualTo(why);
        verify(labs, never()).startLab(any(), any(), any(), any());
    }

    @Test
    void aRebuildStopsThenStartsTheCopyOnTheSameServer() {
        shared.setRemoteServer(mockNode);
        shared.setLabStatus(LabStatus.ACTIVE);
        when(servers.findServerById("s1")).thenReturn(mockNode);
        when(labs.stopLab(any(), any(), eq("t1"), any())).thenAnswer(call -> {
            shared.setLabStatus(LabStatus.STOPPED);
            return new LabActionResult(true, shared, "torn down");
        });
        Credit credit = new Credit("s1", 2.25, Set.of(200, 201), null);
        when(availability.credit(room.getEnvironment(), mockNode, shared)).thenReturn(credit);
        Placement placement = new Placement(mockNode, null, null);
        when(availability.reserve(room.getEnvironment(), mockNode, credit)).thenReturn(placement);
        when(labs.startLab(any(), any(), any(), any())).thenReturn(new LabActionResult(true, shared, "started"));

        assertThat(service.rebuild(room, "shared").isSuccessful()).isTrue();
        verify(labs).stopLab("l1", null, "t1", null);
        verify(availability).tornDown(credit);
        verify(labs).startLab("l1", null, "t1", mockNode);
        verify(audit).record(eq("LAB_REBUILT"), eq("LAB_TRACKER"), eq("t1"), any(), any(), any());
    }

    /** The availability service for real, on proxmox-mock: Linux Box Hunt needs 3 GB and the copy runs there. */
    private LabEnvironmentService withRealAvailability(float statsFreeGb) {
        ProxmoxService proxmox = mock(ProxmoxService.class);
        EnvironmentAvailabilityService real = new EnvironmentAvailabilityService(servers, labs, trackers, proxmox,
                mock(DockerHosts.class), Clock.systemUTC(), null, 1, true);
        mockNode.getRemoteServerStats().setAvailableRam(statsFreeGb);
        mockNode.getRemoteServerStats().setUpdatedAt(LocalDateTime.now().minusSeconds(30));
        // Its VMs use 2.25 GB of 3: the stats count that, and the rest is still unclaimed
        List<ProxmoxVM> vms = List.of(vm(200, 1, 0.75), vm(201, 2, 1.5));
        when(proxmox.getVMs(mockNode)).thenReturn(List.of(
                ProxmoxVM.builder().vmid(9003).template(true).maxmem(GIB).build(),
                ProxmoxVM.builder().vmid(9004).template(true).maxmem(2 * GIB).build(), vms.get(0), vms.get(1)));
        shared.setRemoteServer(mockNode);
        shared.setLabStatus(LabStatus.ACTIVE);
        shared.setVms(vms);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(shared));
        when(servers.findServerById("s1")).thenReturn(mockNode);
        when(labs.stopLab(any(), any(), eq("t1"), any())).thenAnswer(call -> {
            shared.setLabStatus(LabStatus.STOPPED);
            return new LabActionResult(true, shared, "torn down");
        });
        when(labs.startLab(any(), any(), any(), any())).thenReturn(new LabActionResult(true, shared, "started"));
        return new LabEnvironmentService(trackers, labs, servers, mock(CurrentUser.class),
                guard, mock(TeamRepository.class), mock(UserRepository.class), mock(TeamResolver.class),
                real, audit, mock(ApplicationEventPublisher.class), mock(PlayerCopyLine.class), new CopyLaunches(false), mock(LabSessionService.class),
                mock(SecurityOnionDatasets.class), mock(RoomRepository.class), new LabRunJobs(false));
    }

    private static final long GIB = 1024L * 1024 * 1024;

    private static ProxmoxVM vm(int vmid, double maxGib, double usedGib) {
        return ProxmoxVM.builder().vmid(vmid).status("running").maxmem((long) (maxGib * GIB)).mem((long) (usedGib * GIB))
                .memhost((long) (usedGib * GIB)).build();
    }

    /**
     * As seen live on a 15.4 GB node keeping 1 GB free: two copies of a 4.5 GB Windows environment, the node 11 GB
     * used. Each guest reports half its memory in use (balloon driver), while the node lost all of it to them.
     */
    private LabEnvironmentService fullNodeOfWindowsCopies(boolean memhostReported) {
        ProxmoxService proxmox = mock(ProxmoxService.class);
        EnvironmentAvailabilityService real = new EnvironmentAvailabilityService(servers, labs, trackers, proxmox,
                mock(DockerHosts.class), Clock.systemUTC(), null, 1, true);
        mockNode.getRemoteServerStats().setAvailableRam(4.4f);
        // Read long before the rebuild
        mockNode.getRemoteServerStats().setUpdatedAt(LocalDateTime.now().minusMinutes(10));
        List<ProxmoxVM> ours = List.of(windows(200, memhostReported), windows(201, memhostReported));
        List<ProxmoxVM> theirs = List.of(windows(300, memhostReported), windows(301, memhostReported));
        List<ProxmoxVM> listed = new ArrayList<>(List.of(
                ProxmoxVM.builder().vmid(9003).template(true).maxmem(GIB * 3 / 2).build(),
                ProxmoxVM.builder().vmid(9004).template(true).maxmem(GIB * 3).build()));
        listed.addAll(ours);
        listed.addAll(theirs);
        when(proxmox.getVMs(mockNode)).thenReturn(listed);
        room.setEnvironmentMode(EnvironmentMode.PER_TEAM);
        shared.setRoomId(null);
        shared.setSolo(true);
        shared.setRemoteServer(mockNode);
        shared.setLabStatus(LabStatus.ACTIVE);
        shared.setVms(ours);
        when(trackers.findSoloCopy(room.getEnvironment())).thenReturn(Optional.of(shared));
        LabTracker team = LabTracker.builder().labStarted(room.getEnvironment()).remoteServer(mockNode)
                .labStatus(LabStatus.ACTIVE).vms(theirs).build();
        when(trackers.findAllLabTrackers()).thenReturn(List.of(shared, team));
        when(servers.findServerById("s1")).thenReturn(mockNode);
        when(labs.stopLab(any(), any(), eq("t1"), any())).thenAnswer(call -> {
            shared.setLabStatus(LabStatus.STOPPED);
            return new LabActionResult(true, shared, "torn down");
        });
        when(labs.startLab(any(), any(), any(), any())).thenReturn(new LabActionResult(true, shared, "started"));
        return new LabEnvironmentService(trackers, labs, servers, mock(CurrentUser.class),
                guard, mock(TeamRepository.class), mock(UserRepository.class), mock(TeamResolver.class),
                real, audit, mock(ApplicationEventPublisher.class), mock(PlayerCopyLine.class), new CopyLaunches(false), mock(LabSessionService.class),
                mock(SecurityOnionDatasets.class), mock(RoomRepository.class), new LabRunJobs(false));
    }

    /** 1.5 or 3 GB configured, half of it in use as the guest reports it, all of it held on the host. */
    private static ProxmoxVM windows(int vmid, boolean memhostReported) {
        double max = vmid % 2 == 0 ? 1.5 : 3;
        ProxmoxVM vm = vm(vmid, max, max / 2);
        vm.setMemhost(memhostReported ? (long) (max * GIB) : 0);
        return vm;
    }

    @Test
    void aRebuildOnANodeFullOnlyBecauseOfItsOwnCopyGoesAhead() {
        // 4.4 - 2.25 - 2.25 unclaimed: the node looks full. Its own copy back, 4.5 on the host + 2.25: 5.65 usable.
        // Crediting what the guests report (2.25) left 3.4 and refused it
        for (boolean memhostReported : List.of(true, false)) {
            LabEnvironmentService rebuilding = fullNodeOfWindowsCopies(memhostReported);

            LabActionResult result = rebuilding.rebuild(room, "solo");

            assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
        }
        verify(labs, times(2)).stopLab("l1", null, "t1", null);
        verify(labs, times(2)).startLab("l1", null, "t1", mockNode);
    }

    @Test
    void aRebuildCountsTheMemoryItsOwnCopyFreesBeforeTheStatsAreReadAgain() {
        // 2 GB available less 0.75 GB unclaimed, 1 GB kept: 0.25 GB usable as the numbers stand, 3.25 GB with the copy gone
        LabEnvironmentService rebuilding = withRealAvailability(2);

        LabActionResult result = rebuilding.rebuild(room, "shared");

        assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
        verify(labs).stopLab("l1", null, "t1", null);
        verify(labs).startLab("l1", null, "t1", mockNode);
    }

    @Test
    void aRebuildOnANodeThatTrulyLacksRoomIsRefusedBeforeAnythingIsTornDown() {
        LabEnvironmentService rebuilding = withRealAvailability(0.5f);

        LabActionResult result = rebuilding.rebuild(room, "shared");

        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).isEqualTo("The shared copy was left as it was: proxmox-mock does not have room"
                + " for Linux Box Hunt: it needs 3 GB and proxmox-mock has 1.8 GB free (keeping 1 GB free).");
        verify(labs, never()).stopLab(any(), any(), any(), any());
        verify(labs, never()).startLab(any(), any(), any(), any());
    }

    @Test
    void aRestartThatStillFailsSaysTheCopyIsDown() {
        LabEnvironmentService rebuilding = withRealAvailability(2);
        when(labs.startLab(any(), any(), any(), any())).thenReturn(new LabActionResult(false, shared, "clone failed"));

        LabActionResult result = rebuilding.rebuild(room, "shared");

        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).isEqualTo("The shared copy was taken down but did not start again on proxmox-mock:"
                + " clone failed. Start it again from its row.");
    }

    @Test
    void aRebuildWaitsForAnotherActionAndNeverTearsDownACopyItCannotBringBack() {
        shared.setRemoteServer(mockNode);
        shared.setLabStatus(LabStatus.ACTIVE);
        when(guard.isBusy("t1")).thenReturn(true);
        assertThat(service.rebuild(room, "shared").getOutput()).isEqualTo("Another action is already running for this lab");

        when(guard.isBusy("t1")).thenReturn(false);
        mockNode.setNoNewLabs(true);
        assertThat(service.rebuild(room, "shared").getOutput()).contains("takes no new labs");

        mockNode.setNoNewLabs(false);
        shared.setRemoteServer(proxmox2);
        assertThat(service.rebuild(room, "shared").getOutput()).contains("offline");
        verify(labs, never()).stopLab(any(), any(), any(), any());
    }

    @Test
    void aFailedTeardownStartsNothing() {
        shared.setRemoteServer(mockNode);
        shared.setLabStatus(LabStatus.ACTIVE);
        when(labs.stopLab(any(), any(), any(), any())).thenReturn(new LabActionResult(false, shared, "node said no"));
        LabActionResult result = service.rebuild(room, "shared");
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("node said no");
        verify(labs, never()).startLab(any(), any(), any(), any());
    }
}
