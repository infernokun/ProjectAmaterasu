package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView.EnvironmentCopy;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Where each copy is, and starting one whose server is offline. */
class LabEnvironmentServiceTest {
    private final LabTrackerService trackers = mock(LabTrackerService.class);
    private final LabService labs = mock(LabService.class);
    private final EnvironmentAvailabilityService availability = mock(EnvironmentAvailabilityService.class);
    private LabEnvironmentService service;

    private RemoteServer mockNode;
    private RemoteServer proxmox2;
    private Room room;
    private LabTracker shared;

    @BeforeEach
    void setUp() {
        service = new LabEnvironmentService(trackers, labs, mock(RemoteServerService.class), mock(CurrentUser.class),
                mock(LabActionGuard.class), mock(TeamRepository.class), mock(UserRepository.class), mock(TeamResolver.class),
                availability);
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
    }

    private static RemoteServer server(String id, String name, LabStatus status) {
        RemoteServer server = RemoteServer.builder().name(name).serverType(ServerType.PROXMOX)
                .remoteServerStats(RemoteServerStats.builder().status(status).availableRam(8f).build()).build();
        server.setId(id);
        return server;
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
        when(labs.moveLab("t1", mockNode, true, true)).thenReturn(new LabActionResult(true, shared, "started"));
        assertThat(service.start(room, "shared", null, true).isSuccessful()).isTrue();
        verify(labs).moveLab("t1", mockNode, true, true);
    }

    @Test
    void withNowhereElseToGoItSaysToBringTheServerBack() {
        when(availability.placement(room.getEnvironment())).thenReturn(Optional.empty());
        LabActionResult result = service.start(room, "shared", null, true);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("Bring proxmox2 back");
        verify(labs, never()).moveLab(anyString(), any(), anyBoolean(), anyBoolean());
    }
}
