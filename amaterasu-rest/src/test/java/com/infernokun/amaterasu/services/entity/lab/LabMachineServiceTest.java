package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.LabBlueprint;
import com.infernokun.amaterasu.models.LabBlueprint.Machine;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.entities.lab.dto.BuildOutcome;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabMachineFileRepository;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuildResult;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuilderBase;
import com.infernokun.amaterasu.services.alt.DockerHostClient.ComposeCheck;
import com.infernokun.amaterasu.services.alt.LabComposeService;
import com.infernokun.amaterasu.services.entity.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Where builds run, and how a host busy with another build is waited for. */
class LabMachineServiceTest {
    private static final String LINUX = "amaterasu-labs/base-linux:1.0";

    private final LabService labService = mock(LabService.class);
    private final LabMachineFileRepository files = mock(LabMachineFileRepository.class);
    private final RemoteServerService servers = mock(RemoteServerService.class);
    private final AgentDockerClient agent = mock(AgentDockerClient.class);
    private final LabComposeService compose = mock(LabComposeService.class);
    private LabMachineService service;
    private Lab lab;

    private static RemoteServer host(String name, DockerConnection connection, LabStatus status, boolean noNewLabs) {
        RemoteServer server = RemoteServer.builder().name(name).serverType(ServerType.DOCKER_HOST).dockerConnection(connection)
                .noNewLabs(noNewLabs).build();
        server.setId(name);
        RemoteServerStats stats = new RemoteServerStats();
        stats.setStatus(status);
        server.setRemoteServerStats(stats);
        return server;
    }

    @BeforeEach
    void setUp() {
        service = new LabMachineService(mock(LabRepository.class), files, labService, compose, servers, agent, mock(AuditService.class));
        service.setConflictWait(Duration.ZERO, Duration.ofSeconds(5));
        lab = Lab.builder().name("Web shop").labType(LabType.DOCKER_COMPOSE)
                .blueprint(LabBlueprint.builder().machines(List.of(new Machine("box", LINUX, "bastion", true, null, List.of()))).build())
                .build();
        lab.setId("lab-1");
        when(labService.findLabById("lab-1")).thenReturn(lab);
        when(files.listByLab("lab-1")).thenReturn(List.of());
        when(agent.bases(any())).thenReturn(List.of(new BuilderBase(LINUX, "linux", "Linux box", "", "bastion", "/home/player", null, true)));
        when(labService.checkCompose(anyString(), any())).thenReturn(new ComposeCheck(true, List.of(), List.of(), List.of(), List.of()));
        when(compose.store(any(), anyString())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void buildsOnOnlineAgentHostsTakingNewLabs() {
        RemoteServer a = host("dock-a", DockerConnection.AGENT, LabStatus.ACTIVE, false);
        when(servers.findByServerType(ServerType.DOCKER_HOST)).thenReturn(List.of(
                host("dock-b", DockerConnection.AGENT, LabStatus.ACTIVE, false), a,
                host("dock-ssh", DockerConnection.SSH, LabStatus.ACTIVE, false),
                host("dock-off", DockerConnection.AGENT, LabStatus.OFFLINE, false),
                host("dock-full", DockerConnection.AGENT, LabStatus.ACTIVE, true)));

        assertThat(service.buildServers()).extracting(RemoteServer::getName).containsExactly("dock-a", "dock-b");
    }

    @Test
    void aHostBusyWithAnotherBuildIsAskedAgain() {
        RemoteServer a = host("dock-a", DockerConnection.AGENT, LabStatus.ACTIVE, false);
        when(servers.findByServerType(ServerType.DOCKER_HOST)).thenReturn(List.of(a));
        when(agent.buildImage(eq(a), eq(LINUX), anyString(), any()))
                .thenThrow(new AgentException("conflict", "Another build is running", List.of()))
                .thenReturn(new BuildResult("amaterasu-built/lab1-box:1", "sha256:1", 1L, List.of("ok")));

        BuildOutcome outcome = service.build("lab-1");

        assertThat(outcome.built()).isTrue();
        verify(agent, times(2)).buildImage(eq(a), eq(LINUX), eq("amaterasu-built/lab1-box:1"), any());
        assertThat(lab.getBlueprint().getBuiltVersion()).isEqualTo(1);
        assertThat(lab.getBlueprint().getImages()).containsEntry("box", "amaterasu-built/lab1-box:1");
    }

    @Test
    void aBaseTheHostLacksFailsBeforeBuilding() {
        RemoteServer a = host("dock-a", DockerConnection.AGENT, LabStatus.ACTIVE, false);
        when(servers.findByServerType(ServerType.DOCKER_HOST)).thenReturn(List.of(a));
        when(agent.bases(any())).thenReturn(List.of());

        BuildOutcome outcome = service.build("lab-1");

        assertThat(outcome.built()).isFalse();
        assertThat(outcome.machine()).isEqualTo("box");
        assertThat(outcome.message()).isEqualTo("dock-a has no base " + LINUX);
        verify(agent, never()).buildImage(any(), anyString(), anyString(), any());
    }

    @Test
    void noHostToBuildOnIsSaid() {
        when(servers.findByServerType(ServerType.DOCKER_HOST)).thenReturn(List.of(host("dock-ssh", DockerConnection.SSH, LabStatus.ACTIVE, false)));
        assertThatThrownBy(() -> service.build("lab-1")).hasMessageContaining("No Docker host with the Amaterasu agent");
    }
}
