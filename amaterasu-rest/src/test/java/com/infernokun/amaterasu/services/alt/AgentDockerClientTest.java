package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.utils.AESUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** The agent client against a fake agent: what it sends, and how it reads answers and failures. */
class AgentDockerClientTest {
    private static final String BASE = "https://10.0.0.21:8443";
    private static final String STATUS = """
            {"project": "t1", "state": "running", "services": [
              {"name": "t1-web-1", "state": "running", "service": "web", "image": "nginx:1.27", "ports": ["80/tcp"],
               "volumes": [{"hostVolume": "/var/lib/amaterasu-agent/labs/t1/files/site", "containerVolume": "/srv"}],
               "ipAddresses": ["10.200.0.2"], "networks": ["t1_default"], "health": null}],
             "bastion": null}""";

    private final AESUtil aes = mock(AESUtil.class);
    private MockRestServiceServer agent;
    private AgentDockerClient client;
    private RemoteServer server;
    private LabTracker tracker;

    @BeforeEach
    void setUp() {
        RestTemplate rest = new RestTemplate();
        agent = MockRestServiceServer.bindTo(rest).build();
        client = new AgentDockerClient(aes, rest, rest);
        when(aes.decrypt("stored-token")).thenReturn("agent-token");
        server = RemoteServer.builder().name("lab-1").ipAddress("10.0.0.21").port(8443).serverType(ServerType.DOCKER_HOST)
                .dockerConnection(DockerConnection.AGENT).apiToken("stored-token").build();
        server.setId("s1");
        Lab lab = Lab.builder().name("Web shop").labType(LabType.DOCKER_COMPOSE).build();
        tracker = LabTracker.builder().labStarted(lab).build();
        tracker.setId("t1");
    }

    @Test
    void startSendsTheComposeFileThenStartsTheCopy() {
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                .andExpect(header("Authorization", "Bearer agent-token"))
                .andExpect(jsonPath("$.compose").value("services: {}"))
                .andRespond(withSuccess("{\"state\": \"created\", \"services\": []}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/up")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        LabActionResult result = client.start(tracker, server, "services: {}");

        agent.verify();
        assertThat(result.isSuccessful()).isTrue();
        DockerServiceInfo web = tracker.getServices().getFirst();
        assertThat(web.getService()).isEqualTo("web");
        assertThat(web.getState()).isEqualTo("running");
        assertThat(web.getVolumes().getFirst()).containsEntry("containerVolume", "/srv");
        assertThat(web.getIpAddresses()).containsExactly("10.200.0.2");
    }

    @Test
    void missingImagesFailTheStartAndRemoveTheCopy() {
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/up")).andRespond(withStatus(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\": {\"code\": \"images_missing\", \"message\": \"1 image(s) are not loaded\", \"details\": [\"postgres:17\"]}}"));
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{\"removed\": true}", MediaType.APPLICATION_JSON));

        LabActionResult result = client.start(tracker, server, "services: {}");

        agent.verify();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("lab-1 does not have postgres:17");
    }

    @Test
    void aPolicyRefusalSaysWhy() {
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\": {\"code\": \"policy_violation\", \"message\": \"The compose file breaks the agent's policy\", \"details\": [\"service web: privileged is not allowed\"]}}"));
        agent.expect(requestTo(BASE + "/v1/labs/t1/logs?tail=200")).andRespond(withStatus(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\": {\"code\": \"not_found\", \"message\": \"x\", \"details\": []}}"));
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{\"removed\": false}", MediaType.APPLICATION_JSON));

        LabActionResult result = client.start(tracker, server, "services: {}");

        assertThat(result.getOutput()).contains("privileged is not allowed");
    }

    @Test
    void aRejectedTokenIsNamed() {
        agent.expect(requestTo(BASE + "/v1/health")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        ServerCheck check = client.check(server);

        assertThat(check.connected()).isFalse();
        assertThat(check.reason()).contains("rejected the API token");
    }

    @Test
    void anUnsavedServersTokenIsSentAsTyped() {
        RemoteServer unsaved = RemoteServer.builder().name("new").ipAddress("10.0.0.21").port(8443)
                .serverType(ServerType.DOCKER_HOST).dockerConnection(DockerConnection.AGENT).apiToken("typed").build();
        agent.expect(requestTo(BASE + "/v1/health")).andExpect(header("Authorization", "Bearer typed"))
                .andRespond(withSuccess("{\"status\": \"ok\"}", MediaType.APPLICATION_JSON));

        assertThat(client.check(unsaved)).isEqualTo(ServerCheck.ok());
    }

    @Test
    void statsComeFromHealthAndStats() {
        agent.expect(requestTo(BASE + "/v1/health")).andRespond(withSuccess("""
                {"status": "ok", "agent": {"version": "0.1.0"}, "docker": {"version": "29.9.2", "hostname": "lab-1"},
                 "compose": {"version": "5.7.1"}, "tls": {"fingerprintSha256": "AB:CD"}}""", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/stats")).andRespond(withSuccess("""
                {"hostname": "lab-1", "osName": "Debian GNU/Linux", "osVersion": "13", "cpu": 8, "cpuUsagePercent": 12.5,
                 "totalRam": 31.2, "availableRam": 27.9, "usedRam": 3.3, "totalDiskSpace": 467.9,
                 "availableDiskSpace": 401.2, "usedDiskSpace": 66.7, "uptime": 86400}""", MediaType.APPLICATION_JSON));

        RemoteServerStats stats = client.nodeStats(server);

        assertThat(stats.getStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(stats.getAvailableRam()).isEqualTo(27.9f);
        assertThat(stats.getCpu()).isEqualTo(8);
        assertThat(stats.getOsName()).isEqualTo("Debian GNU/Linux");
        assertThat(stats.getAgentVersion()).isEqualTo("0.1.0");
        assertThat(stats.getDockerVersion()).isEqualTo("29.9.2");
        assertThat(stats.getTlsFingerprint()).isEqualTo("AB:CD");
    }

    @Test
    void aDegradedAgentIsOfflineWithItsProblem() {
        agent.expect(requestTo(BASE + "/v1/health")).andRespond(withSuccess(
                "{\"status\": \"degraded\", \"problems\": [\"The Docker daemon did not answer\"]}", MediaType.APPLICATION_JSON));

        RemoteServerStats stats = client.nodeStats(server);

        assertThat(stats.getStatus()).isEqualTo(LabStatus.OFFLINE);
        assertThat(stats.getWarning()).contains("The Docker daemon did not answer");
    }

    @Test
    void anUnknownCopyHasNoContainers() {
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andRespond(withStatus(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\": {\"code\": \"not_found\", \"message\": \"No lab copy\", \"details\": []}}"));

        assertThat(client.inspect(tracker, server)).contains(List.of());
    }

    @Test
    void filesAreSentBase64WithTheServicesToRestart() {
        agent.expect(requestTo(BASE + "/v1/labs/t1/files")).andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.files[0].path").value("/var/lib/amaterasu-agent/labs/t1/files/site/index.html"))
                .andExpect(jsonPath("$.files[0].content").value("aGk="))
                .andExpect(jsonPath("$.restart[0]").value("web"))
                .andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        var result = client.writeFiles(tracker, server, List.of(new DockerHostClient.VolumeFile(
                "/var/lib/amaterasu-agent/labs/t1/files/site/index.html", "hi".getBytes(StandardCharsets.UTF_8))), List.of("web"));

        assertThat(result.getFirst().isSuccess()).isTrue();
        assertThat(client.inVolumes(tracker, "/var/lib/amaterasu-agent/labs/t1/files/site/index.html")).isTrue();
        assertThat(client.inVolumes(tracker, "/var/lib/amaterasu-agent/labs/t2/files/x")).isFalse();
    }

    @Test
    void validateAndImageChecksReadTheAgentsLists() {
        agent.expect(requestTo(BASE + "/v1/compose/validate")).andExpect(jsonPath("$.compose").value("services: {}"))
                .andRespond(withSuccess("{\"valid\": false, \"errors\": [\"service web: privileged is not allowed\"], "
                        + "\"warnings\": [], \"images\": [\"nginx:1.27\"], \"missingImages\": [\"nginx:1.27\"]}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/images/check")).andExpect(content().json("{\"images\": [\"nginx:1.27\", \"redis:8\"]}"))
                .andRespond(withSuccess("{\"present\": {\"redis:8\": \"sha256:1\"}, \"missing\": [\"nginx:1.27\"]}", MediaType.APPLICATION_JSON));

        DockerHostClient.ComposeCheck check = client.validate(tracker.getLabStarted(), "services: {}", server);
        DockerHostClient.ImageCheck images = client.checkImages(server, List.of("nginx:1.27", "redis:8"));

        assertThat(check.valid()).isFalse();
        assertThat(check.errors()).containsExactly("service web: privileged is not allowed");
        assertThat(check.missingImages()).containsExactly("nginx:1.27");
        assertThat(images.present()).isEqualTo(Map.of("redis:8", "sha256:1"));
        assertThat(images.missing()).containsExactly("nginx:1.27");
    }

    @Test
    void nothingListeningIsSaidPlainly() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        AgentDockerClient real = new AgentDockerClient(aes, AgentDockerClient.restTemplate(Duration.ofSeconds(5)),
                AgentDockerClient.restTemplate(Duration.ofSeconds(5)));
        server.setIpAddress("127.0.0.1");
        server.setPort(port);

        ServerCheck check = real.check(server);

        assertThat(check.connected()).isFalse();
        assertThat(check.reason()).startsWith("Nothing answered at https://127.0.0.1:" + port);
    }

    @Test
    void aPortThatIsNotTlsIsNamedAsATlsFailure() throws Exception {
        HttpServer plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        plain.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });
        plain.start();
        try {
            AgentDockerClient real = new AgentDockerClient(aes, AgentDockerClient.restTemplate(Duration.ofSeconds(5)),
                    AgentDockerClient.restTemplate(Duration.ofSeconds(5)));
            server.setIpAddress("127.0.0.1");
            server.setPort(plain.getAddress().getPort());

            ServerCheck check = real.check(server);

            assertThat(check.connected()).isFalse();
            assertThat(check.reason()).contains("TLS handshake").contains("HTTPS port");
        } finally {
            plain.stop(0);
        }
    }

    @Test
    void noStoredTokenIsSaidBeforeCalling() {
        server.setApiToken(null);

        assertThat(client.check(server).reason()).contains("No API token is stored for lab-1");
        assertThat(client.inspect(tracker, server)).isEqualTo(Optional.empty());
    }
}
