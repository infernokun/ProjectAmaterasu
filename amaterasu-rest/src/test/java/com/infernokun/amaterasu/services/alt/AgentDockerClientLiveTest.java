package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A whole copy through a real agent. Runs only with AMATERASU_AGENT (host:port) and AMATERASU_AGENT_TOKEN
 * set, and an alpine:3.22 image on that host; see amaterasu-docker-agent/README.md to start one.
 */
@EnabledIfEnvironmentVariable(named = "AMATERASU_AGENT", matches = ".+")
class AgentDockerClientLiveTest {
    private static final String COMPOSE = """
            services:
              web:
                image: alpine:3.22
                init: true
                command: ["sh", "-c", "echo web-up; cat /srv/index.html; echo; sleep 3600"]
                ports: ["8080:80"]
                volumes:
                  - ./site:/srv
            """;

    private final AgentDockerClient client = new AgentDockerClient(mock(AESUtil.class));
    private final RemoteServer server = server();
    private final LabTracker tracker = tracker();

    private static RemoteServer server() {
        String[] address = System.getenv("AMATERASU_AGENT").split(":");
        return RemoteServer.builder().name("live-agent").ipAddress(address[0]).port(Integer.parseInt(address[1]))
                .serverType(ServerType.DOCKER_HOST).dockerConnection(DockerConnection.AGENT)
                .apiToken(System.getenv("AMATERASU_AGENT_TOKEN")).build();
    }

    private static LabTracker tracker() {
        LabTracker tracker = LabTracker.builder()
                .labStarted(Lab.builder().name("Live").labType(LabType.DOCKER_COMPOSE).build()).build();
        tracker.setId("amaterasu-it-java-" + UUID.randomUUID().toString().substring(0, 8));
        return tracker;
    }

    @AfterEach
    void removeCopy() {
        client.teardown(tracker, server);
    }

    @Test
    void aCopysWholeLife() throws Exception {
        assertThat(client.check(server).connected()).isTrue();
        RemoteServerStats stats = client.nodeStats(server);
        assertThat(stats.getStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(stats.getTotalRam()).isPositive();
        assertThat(stats.getAgentVersion()).isNotBlank();

        DockerHostClient.ComposeCheck check = client.validate(null, COMPOSE, server);
        assertThat(check.valid()).isTrue();
        assertThat(check.warnings()).anyMatch(warning -> warning.contains("ports dropped"));
        assertThat(client.checkImages(server, List.of("alpine:3.22", "amaterasu-it-missing:none")).missing())
                .containsExactly("amaterasu-it-missing:none");
        assertThat(client.images(server)).anyMatch(image -> image.repoTags().contains("alpine:3.22"));

        LabActionResult started = client.start(tracker, server, COMPOSE);
        assertThat(started.isSuccessful()).as(started.getOutput()).isTrue();
        assertThat(tracker.getServices()).singleElement().satisfies(web -> {
            assertThat(web.getService()).isEqualTo("web");
            assertThat(web.getState()).isEqualTo("running");
        });
        String site = tracker.getServices().getFirst().getVolumes().getFirst().get("hostVolume");
        assertThat(client.inVolumes(tracker, site + "/index.html")).isTrue();

        var written = client.writeFiles(tracker, server, List.of(new DockerHostClient.VolumeFile(site + "/index.html",
                "live-page".getBytes(StandardCharsets.UTF_8))), List.of("web"));
        assertThat(written.getFirst().isSuccess()).as(written.getFirst().getError()).isTrue();
        String logs = "";
        for (int i = 0; i < 20 && !logs.contains("live-page"); i++) {
            Thread.sleep(500);
            logs = client.logs(tracker, server, "web");
        }
        assertThat(logs).contains("live-page");
        assertThat((String) client.copyCompose(tracker, server).get("yml")).contains("pull_policy: never");

        assertThat(client.pause(tracker, server).isSuccessful()).isTrue();
        assertThat(client.inspect(tracker, server).orElseThrow()).allMatch(service -> !"running".equals(service.getState()));
        assertThat(client.start(tracker, server, COMPOSE).isSuccessful()).isTrue();
        assertThat(client.restart(tracker, server, List.of("web")).isSuccess()).isTrue();

        assertThat(client.teardown(tracker, server).isSuccessful()).isTrue();
        assertThat(client.inspect(tracker, server).orElseThrow()).isEmpty();

        LabActionResult missing = client.start(tracker, server, COMPOSE.replace("alpine:3.22", "amaterasu-it-missing:none"));
        assertThat(missing.isSuccessful()).isFalse();
        assertThat(missing.getOutput()).contains("does not have amaterasu-it-missing:none");
    }
}
