package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Compose files in the database, and copying in the ones only an SSH host has. */
class LabComposeServiceTest {
    private final LabRepository labs = mock(LabRepository.class);
    private final RemoteServerRepository servers = mock(RemoteServerRepository.class);
    private final RemoteCommandService ssh = mock(RemoteCommandService.class);
    private LabComposeService composeService;
    private RemoteServer sshHost;
    private RemoteServer agentHost;
    private Lab legacy;

    @BeforeEach
    void setUp() {
        AmaterasuConfig config = new AmaterasuConfig();
        config.setUploadDir("/var/tmp/amaterasu");
        composeService = new LabComposeService(labs, servers, ssh, new DockerService(ssh, config));
        sshHost = host("s1", "dock-01", null);
        agentHost = host("s2", "lab-1", DockerConnection.AGENT);
        legacy = Lab.builder().name("Web shop").labType(LabType.DOCKER_COMPOSE).dockerFile("web.yml").build();
        legacy.setId("l1");
        when(servers.findByServerType(ServerType.DOCKER_HOST)).thenReturn(List.of(agentHost, sshHost));
        when(labs.save(any())).thenAnswer(call -> call.getArgument(0));
    }

    private static RemoteServer host(String id, String name, DockerConnection connection) {
        RemoteServer server = RemoteServer.builder().name(name).serverType(ServerType.DOCKER_HOST).dockerConnection(connection)
                .remoteServerStats(RemoteServerStats.builder().status(LabStatus.ACTIVE).build()).build();
        server.setId(id);
        return server;
    }

    @Test
    void aStoredFileIsUsedAsIs() {
        legacy.setComposeContent("services: {}\n");

        assertThat(composeService.compose(legacy, sshHost)).contains("services: {}\n");
        verify(ssh, never()).handleRemoteCommand(anyString(), any());
    }

    @Test
    void anOldLabsFileIsReadFromAnSshHostOnceAndStored() {
        when(ssh.handleRemoteCommand(eq("cat '/var/tmp/amaterasu/l1/web.yml'"), eq(sshHost)))
                .thenReturn(new RemoteCommandResponse("services:\n  web:\n    image: nginx\n", "", 0));

        assertThat(composeService.compose(legacy, agentHost)).contains("services:\n  web:\n    image: nginx\n");
        assertThat(legacy.getComposeContent()).isEqualTo("services:\n  web:\n    image: nginx\n");
        verify(labs).save(legacy);
        // Agent hosts keep no lab files; only SSH hosts are asked
        verify(ssh, never()).handleRemoteCommand(anyString(), eq(agentHost));

        composeService.compose(legacy, agentHost);
        verify(ssh, times(1)).handleRemoteCommand(anyString(), any());
    }

    @Test
    void aFileNoHostHasIsAskedForAgainOnlyAfterAWhile() {
        when(labs.findByLabType(LabType.DOCKER_COMPOSE)).thenReturn(List.of(legacy));
        when(ssh.handleRemoteCommand(anyString(), eq(sshHost))).thenReturn(new RemoteCommandResponse("", "No such file", 1));

        assertThat(composeService.backfillAll()).isZero();
        assertThat(composeService.backfillAll()).isZero();

        verify(ssh, times(1)).handleRemoteCommand(anyString(), eq(sshHost));
        assertThat(composeService.compose(legacy, null)).isEmpty();
    }
}
