package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Compose copy is sent with its services limited to the environment's per-copy spec. */
class LabActionServiceLimitsTest {
    private static final String COMPOSE = "services:\n  web:\n    image: nginx:1.27\n    mem_limit: 512m\n  bastion:\n    image: b\n";

    private final DockerHosts dockerHosts = mock(DockerHosts.class);
    private final DockerHostClient client = mock(DockerHostClient.class);
    private final LabComposeService composes = mock(LabComposeService.class);
    private LabActionService actions;
    private RemoteServer host;
    private Lab lab;

    @BeforeEach
    void setUp() {
        actions = new LabActionService(dockerHosts, composes, mock(ProxmoxService.class), mock(RemoteServerRepository.class),
                mock(LabTrackerRepository.class));
        host = RemoteServer.builder().name("docker-01").serverType(ServerType.DOCKER_HOST).build();
        lab = Lab.builder().name("Web shop").labType(LabType.DOCKER_COMPOSE).build();
        when(dockerHosts.client(host)).thenReturn(client);
        when(composes.compose(eq(lab), any())).thenReturn(Optional.of(COMPOSE));
        when(client.start(any(), eq(host), any())).thenReturn(new LabActionResult(true, null, "up"));
    }

    private String sent() {
        LabTracker tracker = LabTracker.builder().labStarted(lab).build();
        actions.startLab(tracker, host);
        ArgumentCaptor<String> compose = ArgumentCaptor.forClass(String.class);
        verify(client).start(eq(tracker), eq(host), compose.capture());
        return compose.getValue();
    }

    @Test
    void withoutASpecTheFileGoesAsItIs() {
        assertThat(sent()).isEqualTo(COMPOSE);
    }

    @Test
    void withASpecUnlimitedServicesShareWhatIsLeft() {
        lab.setMemoryGb(1.5);
        lab.setCpuCores(1.0);
        assertThat(sent()).contains("mem_limit: 512m").contains("mem_limit: 1024m").contains("cpus: 0.5");
    }
}
