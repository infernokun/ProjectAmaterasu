package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient.Dataset;
import com.infernokun.amaterasu.services.entity.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityOnionDatasetsTest {
    private RoomRepository rooms;
    private RemoteServerRepository servers;
    private SecurityOnionClient client;
    private SecurityOnionDatasets datasets;
    private ApplicationEventPublisher events;
    private RemoteServer node;
    private final List<Room> roomList = new ArrayList<>();

    @BeforeEach
    void setUp() {
        rooms = mock(RoomRepository.class);
        servers = mock(RemoteServerRepository.class);
        client = mock(SecurityOnionClient.class);
        events = mock(ApplicationEventPublisher.class);
        datasets = new SecurityOnionDatasets(rooms, servers, client, mock(AuditService.class), events);
        node = RemoteServer.builder().name("so").ipAddress("192.168.10.15").port(9443)
                .serverType(ServerType.SECURITY_ONION).build();
        node.setId("so-1");
        when(rooms.findAll()).thenReturn(roomList);
        when(servers.findByServerType(ServerType.SECURITY_ONION)).thenReturn(List.of(node));
        when(client.load(any(), anyString())).thenAnswer(call -> state(call.getArgument(1), "loading"));
        when(client.unload(any(), anyString())).thenAnswer(call -> state(call.getArgument(1), "unloading"));
        when(client.dataset(any(), anyString())).thenAnswer(call -> state(call.getArgument(1), "loaded"));
    }

    private static Dataset state(String name, String state) {
        return new Dataset(name, state, "loaded".equals(state), "loaded".equals(state) ? 16503L : null, null, null, null, null, null);
    }

    private static Dataset failed(String name, String action) {
        return new Dataset(name, "failed", false, null, null, action, "failed", "Elasticsearch refused", null);
    }

    private RemoteServer node(String id, String name) {
        RemoteServer other = RemoteServer.builder().name(name).ipAddress("192.168.10.16").port(9443)
                .serverType(ServerType.SECURITY_ONION).build();
        other.setId(id);
        return other;
    }

    private Room room(String dataset, LabRunState state) {
        Lab environment = Lab.builder().name("env").securityOnionDataset(dataset).build();
        Room room = Room.builder().name("lab").environment(environment).labState(state).build();
        room.setId("room-" + roomList.size());
        roomList.add(room);
        return room;
    }

    private void onNode(Dataset... present) {
        when(client.datasets(node)).thenReturn(List.of(present));
    }

    @Test
    void loadsWhileRunningOrPaused() {
        Room running = room("dead-air", LabRunState.RUNNING);
        onNode(state("dead-air", "not_loaded"));
        datasets.reconcile();
        verify(client).load(node, "dead-air");
        assertThat(datasets.status(running).state()).isEqualTo("loading");

        roomList.clear();
        room("dead-air", LabRunState.PAUSED);
        onNode(state("dead-air", "loaded"));
        datasets.reconcile();
        verify(client, never()).unload(any(), anyString());
    }

    @Test
    void unloadsWhenStoppedOrNoLabWantsIt() {
        room("dead-air", LabRunState.STOPPED);
        onNode(state("dead-air", "loaded"), state("orphan", "partial"), state("staged-only", "not_loaded"));
        datasets.reconcile();
        verify(client).unload(node, "dead-air");
        verify(client).unload(node, "orphan");
        verify(client, never()).unload(node, "staged-only");
        verify(client, never()).load(any(), anyString());
    }

    @Test
    void anyRunningLabKeepsASharedDatasetLoaded() {
        room("dead-air", LabRunState.STOPPED);
        room("dead-air", LabRunState.RUNNING);
        onNode(state("dead-air", "loaded"));
        datasets.reconcile();
        verify(client, never()).unload(any(), anyString());
    }

    @Test
    void missingAndUnreachableAreShownNotThrown() {
        Room running = room("dead-air", LabRunState.RUNNING);
        onNode();
        datasets.reconcile();
        assertThat(datasets.status(running).state()).isEqualTo("missing");
        assertThat(datasets.status(running).message()).contains("upload it");
        verify(client, never()).load(any(), anyString());

        when(client.datasets(node)).thenThrow(new AgentException("unreachable", "Could not reach", List.of()));
        datasets.reconcile();
        assertThat(datasets.status(running).state()).isEqualTo("unreachable");
    }

    @Test
    void aFailedLoadWaitsBeforeTryingAgain() {
        room("dead-air", LabRunState.RUNNING);
        onNode(state("dead-air", "failed"));
        datasets.reconcile();
        datasets.reconcile();
        verify(client, never()).load(any(), anyString());
    }

    @Test
    void aFailedUnloadWaitsBeforeTryingAgainAndAFailedLoadIsUnloadedAtOnce() {
        Room stopped = room("dead-air", LabRunState.STOPPED);
        onNode(failed("dead-air", "unload"));
        datasets.reconcile();
        datasets.reconcile();
        verify(client, never()).unload(any(), anyString());
        assertThat(datasets.status(stopped).message()).startsWith("Removing failed, tried again within 5 minutes");

        onNode(failed("dead-air", "load"));
        datasets.reconcile();
        verify(client).unload(node, "dead-air");
    }

    @Test
    void aFailedUnloadOfAWantedDatasetLoadsItAgainAtOnce() {
        room("dead-air", LabRunState.RUNNING);
        onNode(failed("dead-air", "unload"));
        datasets.reconcile();
        verify(client).load(node, "dead-air");
    }

    @Test
    void aShortLoadIsShown() {
        Room running = room("dead-air", LabRunState.RUNNING);
        Dataset shortLoad = new Dataset("dead-air", "loaded", true, null, 9000L, "load", "succeeded", "only 9000", 16503L);
        onNode(shortLoad);
        when(client.dataset(any(), anyString())).thenReturn(shortLoad);
        datasets.reconcile();
        assertThat(datasets.status(running).message()).isEqualTo("Loaded, but only 9000 of the 16503 records the last full load had");
    }

    @Test
    void withTwoNodesTheOneHoldingTheDatasetIsTheOneShown() {
        RemoteServer stale = node("so-0", "old-so");
        when(servers.findByServerType(ServerType.SECURITY_ONION)).thenReturn(List.of(stale, node));
        Room running = room("dead-air", LabRunState.RUNNING);
        when(client.datasets(stale)).thenThrow(new AgentException("unreachable", "Could not reach", List.of()));
        onNode(state("dead-air", "loaded"));
        datasets.reconcile();
        assertThat(datasets.status(running).state()).isEqualTo("loaded");
        assertThat(datasets.status(running).server()).isEqualTo("so");

        // Staged on both: loaded on the first only, and the one without it does not hide that
        org.mockito.Mockito.reset(client);
        when(client.datasets(stale)).thenReturn(List.of(state("dead-air", "not_loaded")));
        when(client.datasets(node)).thenReturn(List.of(state("dead-air", "not_loaded")));
        when(client.load(any(), anyString())).thenAnswer(call -> state(call.getArgument(1), "loading"));
        datasets.reconcile();
        verify(client).load(stale, "dead-air");
        verify(client, never()).load(node, "dead-air");
        assertThat(datasets.status(running).server()).isEqualTo("old-so");
    }

    @Test
    void withTwoNodesNoneHoldingItIsMissingNotUnreachable() {
        RemoteServer other = node("so-2", "so-b");
        when(servers.findByServerType(ServerType.SECURITY_ONION)).thenReturn(List.of(node, other));
        Room running = room("dead-air", LabRunState.RUNNING);
        onNode();
        when(client.datasets(other)).thenReturn(List.of());
        datasets.reconcile();
        assertThat(datasets.status(running).state()).isEqualTo("missing");
    }

    @Test
    void staffPagesHearOnlyOfChanges() {
        room("dead-air", LabRunState.RUNNING);
        onNode(state("dead-air", "loaded"));
        datasets.reconcile();
        datasets.reconcile();
        verify(events, org.mockito.Mockito.times(1)).publishEvent(new RoomActivityEvent("room-0"));
    }

    @Test
    void labsWithoutADatasetAreLeftAlone() {
        Room plain = room(null, LabRunState.RUNNING);
        onNode();
        datasets.reconcile();
        assertThat(datasets.status(plain)).isNull();
        verify(client, never()).load(any(), anyString());
    }
}
