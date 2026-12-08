package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.LabSegment;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A mixed copy: VMs on the Proxmox node, containers on an agent host, joined by SDN VXLAN vnets. */
class LabActionServiceMixedTest {
    static final String COMPOSE = "services:\n  hmi:\n    image: nginx\n    networks: [vmbr201, local]\n"
            + "networks:\n  vmbr201:\n    ipam:\n      config:\n        - subnet: 10.30.0.0/24\n  local: {}\n";

    private ProxmoxService proxmox;
    private AgentDockerClient agent;
    private LabComposeService composes;
    private RemoteServerRepository servers;
    private LabTrackerRepository trackers;
    private LabActionService actions;
    private RemoteServer node;
    private RemoteServer docker;
    private LabTracker tracker;

    @BeforeEach
    void setUp() {
        proxmox = mock(ProxmoxService.class);
        agent = mock(AgentDockerClient.class);
        DockerHosts hosts = mock(DockerHosts.class);
        when(hosts.agent()).thenReturn(agent);
        composes = mock(LabComposeService.class);
        servers = mock(RemoteServerRepository.class);
        trackers = mock(LabTrackerRepository.class);
        actions = new LabActionService(hosts, composes, proxmox, servers, trackers);

        node = RemoteServer.builder().name("proxmox1").ipAddress("192.168.10.11").serverType(ServerType.PROXMOX).build();
        node.setId("pve-1");
        docker = RemoteServer.builder().name("dockerbox1").ipAddress("192.168.10.13").serverType(ServerType.DOCKER_HOST)
                .dockerConnection(DockerConnection.AGENT)
                .remoteServerStats(RemoteServerStats.builder().status(LabStatus.ACTIVE).build()).build();
        docker.setId("dock-1");
        Lab lab = Lab.builder().name("Grid").labType(LabType.MIXED).vmIds(List.of(9101, 9104)).build();
        tracker = LabTracker.builder().labStarted(lab).build();
        tracker.setId("lt1");

        when(servers.findByServerType(ServerType.DOCKER_HOST)).thenReturn(List.of(docker));
        when(composes.compose(any(), any())).thenReturn(Optional.of(COMPOSE));
        when(proxmox.templateBridges(node, List.of(9101, 9104))).thenReturn(new LinkedHashSet<>(List.of("vmbr201", "vmbr202")));
        LabTracker other = LabTracker.builder().segments(new ArrayList<>(List.of(new LabSegment("b", "n", "amx00001", 4100001)))).build();
        other.setId("lt0");
        when(trackers.findAll()).thenReturn(List.of(other, tracker));
    }

    @Test
    void startsTheVmsOnSharedVnetsThenTheContainersJoinedToThem() {
        when(proxmox.createSegments(eq(node), eq(tracker), anyMap(), eq("192.168.10.13"), anySet(), anyList()))
                .thenAnswer(call -> {
                    List<LabSegment> made = List.of(new LabSegment("vmbr201", "vmbr201", "amx00002", 4100002));
                    tracker.setSegments(new ArrayList<>(made));
                    return made;
                });
        when(proxmox.deployProxmoxLab(eq(tracker), eq(node), anyMap())).thenReturn(new LabActionResult(true, tracker, "vms up"));
        when(agent.start(eq(tracker), eq(docker), eq(COMPOSE), anyList())).thenReturn(new LabActionResult(true, tracker, "up"));

        LabActionResult result = actions.startLab(tracker, node);

        assertThat(result.isSuccessful()).isTrue();
        assertThat(tracker.getPeerServer()).isSameAs(docker);
        verify(proxmox).createSegments(eq(node), eq(tracker), eq(Map.of("vmbr201", "vmbr201")), eq("192.168.10.13"),
                eq(Set.of(4100001)), anyList());
        verify(proxmox).deployProxmoxLab(tracker, node, Map.of("vmbr201", "amx00002"));
        verify(agent).start(tracker, docker, COMPOSE,
                List.of(Map.of("network", "vmbr201", "vni", 4100002, "peers", List.of("192.168.10.11"))));
    }

    @Test
    void refusesALabWhoseComposeSharesNoTemplateBridge() {
        when(proxmox.templateBridges(node, List.of(9101, 9104))).thenReturn(Set.of("vmbr9"));
        LabActionResult result = actions.startLab(tracker, node);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("No network is shared");
        verify(proxmox, never()).createSegments(any(), any(), anyMap(), anyString(), anySet(), anyList());
    }

    @Test
    void needsAnAgentHostTakingNewLabs() {
        docker.setNoNewLabs(true);
        LabActionResult result = actions.startLab(tracker, node);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("No Docker host with the agent");
    }

    @Test
    void stopRemovesBothHalvesAndForgetsTheDockerHost() {
        tracker.setPeerServer(docker);
        when(agent.teardown(tracker, docker)).thenReturn(new LabActionResult(true, tracker, "Removed"));
        when(proxmox.teardownProxmoxLab(tracker, node)).thenReturn(new LabActionResult(true, tracker, "gone"));
        assertThat(actions.teardownLab(tracker, node).isSuccessful()).isTrue();
        assertThat(tracker.getPeerServer()).isNull();
    }

    @Test
    void resumeStartsTheContainersWithTheirSegmentsAgain() {
        tracker.setPeerServer(docker);
        tracker.setVms(new ArrayList<>(List.of(com.infernokun.amaterasu.models.proxmox.ProxmoxVM.builder().vmid(105).build())));
        tracker.setSegments(new ArrayList<>(List.of(new LabSegment("vmbr201", "vmbr201", "amx00002", 4100002))));
        when(proxmox.resumeProxmoxLab(tracker, node)).thenReturn(new LabActionResult(true, tracker, "vms up"));
        when(agent.start(eq(tracker), eq(docker), eq(COMPOSE), anyList())).thenReturn(new LabActionResult(true, tracker, "up"));
        assertThat(actions.startLab(tracker, node).isSuccessful()).isTrue();
        verify(agent).start(tracker, docker, COMPOSE,
                List.of(Map.of("network", "vmbr201", "vni", 4100002, "peers", List.of("192.168.10.11"))));
    }
}
