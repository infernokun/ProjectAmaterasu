package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.dto.RemoteServerRequest;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerStatsRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.alt.DockerService;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Docker hosts driven by the agent: a token instead of SSH credentials, and checks through the agent. */
class RemoteServerServiceAgentTest {
    private final RemoteServerRepository repository = mock(RemoteServerRepository.class);
    private final AESUtil aes = mock(AESUtil.class);
    private final AgentDockerClient agent = mock(AgentDockerClient.class);
    private final DockerService ssh = mock(DockerService.class);
    private RemoteServerService service;

    @BeforeEach
    void setUp() {
        service = new RemoteServerService(mock(ProxmoxService.class), new DockerHosts(ssh, agent), repository, aes,
                mock(LabTrackerRepository.class), mock(RemoteServerStatsRepository.class), mock(SecurityOnionClient.class));
        when(aes.encrypt(any())).thenAnswer(call -> "enc(" + call.getArgument(0) + ")");
        when(aes.decrypt(any())).thenAnswer(call -> ((String) call.getArgument(0)).replaceAll("^enc\\((.*)\\)$", "$1"));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        when(repository.findAll()).thenReturn(List.of());
    }

    private static RemoteServer agentHost() {
        return RemoteServer.builder().name("lab-1").ipAddress("192.168.10.11").port(8443).serverType(ServerType.DOCKER_HOST)
                .dockerConnection(DockerConnection.AGENT).apiToken(" agent-token ").username("ignored").build();
    }

    @Test
    void anAgentHostStoresItsTokenEncryptedAndNoSshCredentials() {
        RemoteServer saved = service.addServer(agentHost());

        assertThat(saved.getApiToken()).isEqualTo("enc(agent-token)");
        assertThat(saved.getUsername()).isNull();
        assertThat(saved.getPassword()).isNull();
        assertThat(RemoteServer.usesAgent(saved)).isTrue();
    }

    @Test
    void anSshHostKeepsNoConnectionMode() {
        RemoteServer host = RemoteServer.builder().name("dock-01").ipAddress("10.0.0.5").port(22)
                .serverType(ServerType.DOCKER_HOST).username("amaterasu").password("pw").apiToken("stray").build();

        RemoteServer saved = service.addServer(host);

        assertThat(saved.getDockerConnection()).isNull();
        assertThat(saved.getApiToken()).isNull();
        assertThat(saved.getPassword()).isEqualTo("enc(pw)");
    }

    @Test
    void anAgentHostIsCheckedThroughTheAgent() {
        RemoteServer host = agentHost();
        when(agent.check(host)).thenReturn(ServerCheck.failed("The agent rejected the API token"));

        assertThat(service.validateRemoteServer(host).reason()).contains("rejected the API token");
        verify(agent).check(host);
    }

    @Test
    void anAgentHostNeedsAToken() {
        RemoteServer host = agentHost();
        host.setApiToken(" ");

        assertThatThrownBy(() -> service.requireValidNewServer(host)).hasMessageContaining("agent's API token");
    }

    @Test
    void editsTakeANewTokenWithoutAUsernameAndKeepTheConnection() {
        RemoteServer saved = service.addServer(agentHost());
        saved.setId("s1");
        when(repository.findById("s1")).thenReturn(Optional.of(saved));
        RemoteServerRequest changes = RemoteServerRequest.builder().name("lab-1").ipAddress("192.168.10.11").port(8443)
                .apiToken("new-token").build();

        assertThat(service.updateServer("s1", changes)).containsExactly("API token");
        assertThat(saved.getApiToken()).isEqualTo("enc(new-token)");
        assertThat(service.settings("s1").dockerConnection()).isEqualTo(DockerConnection.AGENT);
        assertThat(service.withChanges("s1", RemoteServerRequest.builder().name("lab-1").ipAddress("192.168.10.12")
                .port(8443).build()).getApiToken()).isEqualTo("new-token");

        changes.setDockerConnection(DockerConnection.SSH);
        assertThatThrownBy(() -> service.updateServer("s1", changes)).hasMessageContaining("connection cannot change");
    }
}
