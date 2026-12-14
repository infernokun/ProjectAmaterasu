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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    void aCheckSendsTheCodeAndReadsTheVerdict() {
        agent.expect(requestTo(BASE + "/v1/labs/t1/check")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.checkId").value("get-hero"))
                .andExpect(jsonPath("$.code").value("print(1)"))
                .andExpect(jsonPath("$.player").value("ana"))
                .andExpect(jsonPath("$.team").value(""))
                .andExpect(jsonPath("$.timeoutSeconds").value(30))
                .andRespond(withSuccess("{\"pass\": false, \"message\": \"No GET seen\", \"output\": \"1\\n\", \"durationMs\": 812}",
                        MediaType.APPLICATION_JSON));

        AgentDockerClient.CheckResult result = client.runCheck(tracker, server, "get-hero", "print(1)", "ana", null, 30);

        agent.verify();
        assertThat(result).isEqualTo(new AgentDockerClient.CheckResult(false, "No GET seen", "1\n", 812));
    }

    @Test
    void aCheckThatCannotRunIsAnAgentError() {
        agent.expect(requestTo(BASE + "/v1/labs/t1/check")).andExpect(jsonPath("$.code").doesNotExist())
                .andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\": {\"code\": \"timeout\", \"message\": \"The checker ran for more than 30 s\", \"details\": []}}"));

        assertThatThrownBy(() -> client.runCheck(tracker, server, "fixed", null, "ana", "Red", 30))
                .isInstanceOf(AgentDockerClient.AgentException.class)
                .satisfies(e -> assertThat(((AgentDockerClient.AgentException) e).code()).isEqualTo("timeout"));
    }

    @Test
    void anAccountActionSendsThePasswordInTheBodyAndReadsEachService() {
        agent.expect(requestTo(BASE + "/v1/labs/t1/accounts")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.action").value("add"))
                .andExpect(jsonPath("$.username").value("p-ana"))
                .andExpect(jsonPath("$.password").value("w2ce-8kfa"))
                .andExpect(jsonPath("$.group").value("team"))
                .andRespond(withSuccess("{\"action\": \"add\", \"username\": \"p-ana\", \"ok\": false, \"services\": ["
                        + "{\"service\": \"bastion\", \"ok\": true, \"exitCode\": 0, \"output\": \"added p-ana\"},"
                        + "{\"service\": \"ws01\", \"ok\": false, \"exitCode\": null, \"output\": \"timed out\"}]}",
                        MediaType.APPLICATION_JSON));

        List<AgentDockerClient.AccountResult> results = client.accounts(tracker, server, "add", "p-ana", "w2ce-8kfa", "team");

        agent.verify();
        assertThat(results).containsExactly(new AgentDockerClient.AccountResult("bastion", true, 0, "added p-ana"),
                new AgentDockerClient.AccountResult("ws01", false, null, "timed out"));
    }

    @Test
    void countsOpenSshSessionsAndRefusesAnAnswerWithoutACount() {
        agent.expect(requestTo(BASE + "/v1/labs/t1/sessions")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"sessions\": 2, \"services\": [{\"service\": \"bastion\", \"ok\": true, \"sessions\": 2}]}",
                        MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/sessions"))
                .andRespond(withSuccess("{\"services\": []}", MediaType.APPLICATION_JSON));

        assertThat(client.sessions(tracker, server)).isEqualTo(2);
        assertThatThrownBy(() -> client.sessions(tracker, server)).isInstanceOf(AgentDockerClient.AgentException.class);
        agent.verify();
    }

    @Test
    void lockSendsNoPasswordOrGroup() {
        agent.expect(requestTo(BASE + "/v1/labs/t1/accounts")).andExpect(jsonPath("$.action").value("lock"))
                .andExpect(jsonPath("$.password").doesNotExist()).andExpect(jsonPath("$.group").doesNotExist())
                .andRespond(withSuccess("{\"ok\": true, \"services\": [{\"service\": \"bastion\", \"ok\": true, \"exitCode\": 0}]}",
                        MediaType.APPLICATION_JSON));

        assertThat(client.accounts(tracker, server, "lock", "p-ana", null, null)).hasSize(1);
        agent.verify();
    }

    @Test
    void newAccountContainersStartANewGenerationButAResumeDoesNot() {
        tracker.getLabStarted().setComposeContent("services:\n  bastion:\n    image: b:1\n    labels:\n"
                + "      amaterasu.bastion: \"true\"\n      amaterasu.accounts: \"true\"\n  db:\n    image: d:1\n");
        String status = "{\"state\": \"running\", \"services\": [{\"service\": \"bastion\", \"state\": \"running\", \"id\": \"%s\"},"
                + "{\"service\": \"db\", \"state\": \"running\", \"id\": \"%s\"}]}";
        for (String[] ids : new String[][]{{"aaa", "d1"}, {"aaa", "d2"}, {"bbb", "d2"}}) {
            agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                    .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
            agent.expect(requestTo(BASE + "/v1/labs/t1/up"))
                    .andRespond(withSuccess(status.formatted(ids[0], ids[1]), MediaType.APPLICATION_JSON));
        }

        client.start(tracker, server, "services: {}");
        assertThat(tracker.currentGeneration()).isEqualTo(1);
        // Only the db container is new: the logins in the bastion are still there
        client.start(tracker, server, "services: {}");
        assertThat(tracker.currentGeneration()).isEqualTo(1);
        client.start(tracker, server, "services: {}");
        assertThat(tracker.currentGeneration()).isEqualTo(2);
        agent.verify();
    }

    @Test
    void anAgentWithoutContainerIdsLeavesTheGenerationAlone() {
        tracker.getLabStarted().setComposeContent("services:\n  bastion:\n    image: b:1\n    labels: [\"amaterasu.accounts=true\"]\n");
        assertThat(AgentDockerClient.containersMark(tracker, new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()))
                .isNull();
        tracker.noteContainers(null);
        assertThat(tracker.currentGeneration()).isZero();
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

    private static final String BASTION_COMPOSE = "services:\n  entry:\n    image: amaterasu-labs/bastion:1.0\n"
            + "    labels: {amaterasu.bastion: \"true\"}\n";
    private static final String BASTION_STATUS = """
            {"project": "t1", "state": "running", "services": [
              {"name": "t1-entry-1", "state": "running", "service": "entry", "image": "amaterasu-labs/bastion:1.0"}],
             "bastion": {"service": "entry", "address": "192.168.20.11", "port": 22004,
                         "labSubnets": ["10.200.3.0/24", "10.200.4.0/24"]}}""";

    @Test
    void aBastionGetsANewPasswordForAFreshCopyAndKeepsItWhenResumed() {
        when(aes.encrypt(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> "enc:" + call.getArgument(0));
        when(aes.decrypt(org.mockito.ArgumentMatchers.startsWith("enc:")))
                .thenAnswer(call -> ((String) call.getArgument(0)).substring(4));
        String[] sent = new String[1];
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.bastion.user").value("player"))
                .andExpect(request -> sent[0] = com.jayway.jsonpath.JsonPath.read(
                        ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString(), "$.bastion.password"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/up")).andRespond(withSuccess(BASTION_STATUS, MediaType.APPLICATION_JSON));

        assertThat(client.start(tracker, server, BASTION_COMPOSE).isSuccessful()).isTrue();

        assertThat(sent[0]).matches("[a-z2-9]{4}(-[a-z2-9]{4}){3}");
        assertThat(tracker.getAccessPassword()).isEqualTo("enc:" + sent[0]);
        assertThat(tracker.getDockerBastion()).isEqualTo(new com.infernokun.amaterasu.models.DockerBastion(
                "entry", "192.168.20.11", 22004, "10.200.3.0/24, 10.200.4.0/24", "player"));

        agent.reset();
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.bastion.password").value(sent[0]))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/up")).andRespond(withSuccess(BASTION_STATUS, MediaType.APPLICATION_JSON));
        assertThat(client.start(tracker, server, BASTION_COMPOSE).isSuccessful()).isTrue();
        agent.verify();

        agent.reset();
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{\"removed\": true}", MediaType.APPLICATION_JSON));
        assertThat(client.teardown(tracker, server).isSuccessful()).isTrue();
        assertThat(tracker.getAccessPassword()).isNull();
        assertThat(tracker.getDockerBastion()).isNull();
    }

    @Test
    void aLabWithoutBastionSendsNoCredentials() {
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.bastion").doesNotExist())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/up")).andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        client.start(tracker, server, "services:\n  web:\n    image: nginx:1.27\n");

        agent.verify();
        assertThat(tracker.getAccessPassword()).isNull();
        assertThat(tracker.getDockerBastion()).isNull();
    }

    @Test
    void aRefreshReadsTheBastionAgain() {
        tracker.setDockerBastion(new com.infernokun.amaterasu.models.DockerBastion("entry", "10.0.0.1", 22000, null, "analyst"));
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andRespond(withSuccess(BASTION_STATUS, MediaType.APPLICATION_JSON));

        assertThat(client.inspect(tracker, server)).hasValueSatisfying(services -> assertThat(services).hasSize(1));
        assertThat(tracker.getDockerBastion().accessPort()).isEqualTo(22004);
        assertThat(tracker.getDockerBastion().username()).isEqualTo("analyst");
    }

    @Test
    void theExecSocketCarriesServiceCommandAndUser() {
        assertThat(AgentDockerClient.execUri(server, "t1", "entry", "", "su - player").toString())
                .isEqualTo("wss://10.0.0.21:8443/v1/labs/t1/exec?service=entry&cmd=su%20-%20player");
        assertThat(AgentDockerClient.execUri(server, "t1", "web", "www-data", "/bin/sh").toString())
                .isEqualTo("wss://10.0.0.21:8443/v1/labs/t1/exec?service=web&cmd=%2Fbin%2Fsh&user=www-data");
        assertThat(client.authorization(server)).isEqualTo("Bearer agent-token");
    }

    @Test
    void anAgentThatCannotIsolateTheHostWarns() {
        agent.expect(requestTo(BASE + "/v1/health")).andRespond(withSuccess("""
                {"status": "ok", "agent": {"version": "0.1.0"},
                 "isolation": {"enabled": true, "enforced": false, "rules": [], "problems": ["INPUT ...: Permission denied"]}}""",
                MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/stats")).andRespond(withSuccess("{\"totalRam\": 8}", MediaType.APPLICATION_JSON));

        RemoteServerStats stats = client.nodeStats(server);

        assertThat(stats.getStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(stats.getWarning()).contains("not kept off this host").contains("Permission denied");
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
    void basesAreLabelledImagesInBuilderOrder() {
        agent.expect(requestTo(BASE + "/v1/images")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"images": [
                          {"id": "sha256:1", "repoTags": ["nginx:1.27"], "size": 1, "created": "x", "labels": {}},
                          {"id": "sha256:2", "repoTags": ["amaterasu-labs/base-postgres:1.0"], "labels": {"amaterasu.base": "postgres",
                            "amaterasu.base.name": "Database", "amaterasu.base.files": "/docker-entrypoint-initdb.d", "amaterasu.base.port": "5432"}},
                          {"id": "sha256:3", "repoTags": ["acme/base-ftp:2"], "labels": {"amaterasu.base": "ftp", "amaterasu.base.name": "FTP server"}},
                          {"id": "sha256:4", "repoTags": ["amaterasu-labs/base-linux:1.0"], "labels": {"amaterasu.base": "linux",
                            "amaterasu.base.name": "Linux box", "amaterasu.base.description": "Players SSH in here",
                            "amaterasu.base.role": "bastion", "amaterasu.base.files": "/home/player", "amaterasu.base.accounts": "true"}},
                          {"id": "sha256:5", "repoTags": [], "labels": {"amaterasu.base": "linux"}},
                          {"id": "sha256:6", "repoTags": ["amaterasu-labs/base-web:1.0"], "labels": {"amaterasu.base": "web",
                            "amaterasu.base.name": "Web server", "amaterasu.base.files": "/var/www/html", "amaterasu.base.port": "80"}}]}""",
                        MediaType.APPLICATION_JSON));

        List<AgentDockerClient.BuilderBase> bases = client.bases(server);

        assertThat(bases).extracting(AgentDockerClient.BuilderBase::image).containsExactly("amaterasu-labs/base-linux:1.0",
                "amaterasu-labs/base-web:1.0", "amaterasu-labs/base-postgres:1.0", "acme/base-ftp:2");
        assertThat(bases.getFirst()).isEqualTo(new AgentDockerClient.BuilderBase("amaterasu-labs/base-linux:1.0", "linux",
                "Linux box", "Players SSH in here", "bastion", "/home/player", null, true));
        assertThat(bases.get(1).role()).isEqualTo("service");
        assertThat(bases.get(1).port()).isEqualTo("80");
        assertThat(bases.get(1).accounts()).isFalse();
    }

    @Test
    void aBuildSendsTheTarToTheBuildCallAndReadsTheLog() {
        byte[] tar = new byte[1024];
        tar[0] = 'r';
        agent.expect(requestTo(BASE + "/v1/images/build?base=amaterasu-labs/base-web:1.0&tag=amaterasu-built/abc-web:2"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer agent-token"))
                .andExpect(header("Content-Type", "application/x-tar"))
                .andExpect(content().bytes(tar))
                .andRespond(withSuccess("{\"image\": \"amaterasu-built/abc-web:2\", \"id\": \"sha256:9\", \"size\": 1200, "
                        + "\"base\": \"amaterasu-labs/base-web:1.0\", \"baseLabels\": {}, \"log\": [\"Step 1/3\", \"done\"]}",
                        MediaType.APPLICATION_JSON));

        AgentDockerClient.BuildResult result = client.buildImage(server, "amaterasu-labs/base-web:1.0",
                "amaterasu-built/abc-web:2", new org.springframework.core.io.ByteArrayResource(tar));

        agent.verify();
        assertThat(result).isEqualTo(new AgentDockerClient.BuildResult("amaterasu-built/abc-web:2", "sha256:9", 1200L,
                List.of("Step 1/3", "done")));
    }

    @Test
    void aFailedBuildCarriesItsLog() {
        agent.expect(requestTo(BASE + "/v1/images/build?base=amaterasu-labs/base-web:1.0&tag=amaterasu-built/abc-web:2"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\": {\"code\": \"build_failed\", \"message\": \"setup.sh exited with 1\", "
                                + "\"details\": [\"+ useradd alice\", \"useradd: command not found\"]}}"));

        assertThatThrownBy(() -> client.buildImage(server, "amaterasu-labs/base-web:1.0", "amaterasu-built/abc-web:2",
                new org.springframework.core.io.ByteArrayResource(new byte[512])))
                .isInstanceOfSatisfying(AgentDockerClient.AgentException.class, e -> {
                    assertThat(e.code()).isEqualTo("build_failed");
                    assertThat(e.getMessage()).isEqualTo("setup.sh exited with 1");
                    assertThat(e.details()).containsExactly("+ useradd alice", "useradd: command not found");
                });
    }

    @Test
    void removingAnImageNamesIt() {
        agent.expect(requestTo(BASE + "/v1/images?ref=amaterasu-built/abc-web:1")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{\"removed\": [\"amaterasu-built/abc-web:1\"]}", MediaType.APPLICATION_JSON));
        client.removeImage(server, "amaterasu-built/abc-web:1");
        agent.verify();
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

    /** A TCP server on a free port that runs what it is given for each connection, until closed. */
    private static ServerSocket fakePort(SocketHandler handler) throws Exception {
        ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(() -> {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    handler.handle(client);
                } catch (Exception ignored) {
                    // Closed by the test, or the client hung up
                }
            }
        }, "fake-agent-port");
        acceptor.setDaemon(true);
        acceptor.start();
        return socket;
    }

    private interface SocketHandler {
        void handle(Socket client) throws Exception;
    }

    private ServerCheck checkOn(ServerSocket port, Duration timeout) {
        AgentDockerClient real = new AgentDockerClient(aes, AgentDockerClient.restTemplate(timeout),
                AgentDockerClient.restTemplate(timeout));
        server.setIpAddress("127.0.0.1");
        server.setPort(port.getLocalPort());
        return real.check(server);
    }

    @Test
    void aPortThatIsNotTlsIsNamedAsATlsFailure() throws Exception {
        // Answers in plain HTTP the moment the client connects, so nothing here depends on timing
        try (ServerSocket plain = fakePort(client -> {
            client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
        })) {
            ServerCheck check = checkOn(plain, Duration.ofSeconds(60));

            assertThat(check.connected()).isFalse();
            assertThat(check.reason()).contains("TLS handshake").contains("HTTPS port");
        }
    }

    @Test
    void aPortThatSaysNothingIsNamedAsATlsFailureNotASlowAgent() throws Exception {
        // A plain HTTP server waiting for a request line never answers a TLS hello
        try (ServerSocket silent = fakePort(client -> Thread.sleep(30_000))) {
            ServerCheck check = checkOn(silent, Duration.ofSeconds(1));

            assertThat(check.connected()).isFalse();
            assertThat(check.reason()).contains("TLS handshake").contains("HTTPS port").doesNotContain("did not answer in time");
        }
    }

    @Test
    void anAgentThatTakesTlsButNeverAnswersIsATimeout(@TempDir Path dir) throws Exception {
        Path keystore = dir.resolve("agent.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "agent", "-keyalg", "EC", "-dname", "CN=agent", "-validity", "1",
                "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        assertThat(keytool.waitFor()).isZero();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = java.nio.file.Files.newInputStream(keystore)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);

        try (SSLServerSocket hung = (SSLServerSocket) tls.getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try (SSLSocket client = (SSLSocket) hung.accept()) {
                    client.startHandshake();
                    Thread.sleep(30_000);
                } catch (Exception ignored) {
                    // Closed by the test
                }
            }, "hung-agent");
            acceptor.setDaemon(true);
            acceptor.start();

            ServerCheck check = checkOn(hung, Duration.ofSeconds(2));

            assertThat(check.reason()).isEqualTo("The agent at https://127.0.0.1:" + hung.getLocalPort() + " did not answer in time");
        }
    }

    @Test
    void noStoredTokenIsSaidBeforeCalling() {
        server.setApiToken(null);

        assertThat(client.check(server).reason()).contains("No API token is stored for lab-1");
        assertThat(client.inspect(tracker, server)).isEqualTo(Optional.empty());
    }

    @Test
    void containerStatsInOneCallAndAnOlderAgentSaysNotFound() {
        agent.expect(requestTo(BASE + "/v1/stats/containers")).andExpect(header("Authorization", "Bearer agent-token"))
                .andRespond(withSuccess("""
                        {"containers": [{"id": "c1", "name": "t1-web-1", "project": "t1", "service": "web", "managed": true,
                          "tracker": "t1", "state": "running", "limits": {"memory": 536870912, "cpus": 1.0},
                          "usage": {"cpuPercent": 50.0, "memoryBytes": 1048576}}]}""", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/stats/containers")).andRespond(withStatus(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\": {\"code\": \"not_found\", \"message\": \"Not Found\", \"details\": []}}"));

        var containers = client.containerStats(server);
        assertThat(containers).hasSize(1);
        assertThat(containers.get(0).cpuCores()).isEqualTo(0.5);
        assertThat(containers.get(0).tracker()).isEqualTo("t1");
        assertThatThrownBy(() -> client.containerStats(server))
                .isInstanceOfSatisfying(AgentDockerClient.AgentException.class, e -> assertThat(e.code()).isEqualTo("not_found"));
        agent.verify();
    }

    @Test
    void anOlderAgentIsReadCopyByCopy() {
        agent.expect(requestTo(BASE + "/v1/labs")).andRespond(withSuccess(
                "{\"labs\": [{\"project\": \"t1\", \"state\": \"running\"}]}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        assertThat(client.projects(server)).containsExactly("t1");
        var containers = client.copyContainers(server, "t1");
        assertThat(containers).hasSize(1);
        assertThat(containers.get(0).service()).isEqualTo("web");
        assertThat(containers.get(0).tracker()).isEqualTo("t1");
        assertThat(containers.get(0).cpuCores()).isNull();
        agent.verify();
    }

    // --- resume ------------------------------------------------------------------------------------------

    @Test
    void aPausedCopyResumesAsItIsWithoutTheLabFile() {
        tracker.setLabStatus(LabStatus.PAUSED);
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(STATUS.replace("running", "exited"), MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/start")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        LabActionResult result = client.start(tracker, server, "services: {changed: {}}");

        agent.verify();
        assertThat(result.isSuccessful()).isTrue();
        assertThat(tracker.getServices().getFirst().getState()).isEqualTo("running");
    }

    @Test
    void aFailedResumeKeepsTheCopyAndItsPassword() {
        tracker.setLabStatus(LabStatus.PAUSED);
        tracker.setAccessPassword("enc:kept");
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/start")).andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\": {\"code\": \"timeout\", \"message\": \"docker compose took more than 300 s\", \"details\": []}}"));
        agent.expect(requestTo(BASE + "/v1/labs/t1/logs?tail=200")).andRespond(withSuccess("{\"logs\": \"web-1 | slow\"}",
                MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        LabActionResult result = client.start(tracker, server, "services: {}");

        agent.verify();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("took more than 300 s").contains("left as it was").contains("web-1 | slow");
        assertThat(tracker.getAccessPassword()).isEqualTo("enc:kept");
        assertThat(tracker.getServices()).hasSize(1);
    }

    @Test
    void aResumeThatCannotReachTheAgentRemovesNothing() {
        tracker.setLabStatus(LabStatus.FAILED);
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\": {\"code\": \"docker_unavailable\", \"message\": \"The docker CLI could not be started\", \"details\": []}}"));

        LabActionResult result = client.start(tracker, server, "services: {}");

        agent.verify();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("left as it was");
    }

    @Test
    void aPausedCopyTheHostNoLongerHasIsDeployedAgain() {
        tracker.setLabStatus(LabStatus.PAUSED);
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.GET)).andRespond(withStatus(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\": {\"code\": \"not_found\", \"message\": \"x\", \"details\": []}}"));
        agent.expect(requestTo(BASE + "/v1/labs/t1")).andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/labs/t1/up")).andRespond(withSuccess(STATUS, MediaType.APPLICATION_JSON));

        assertThat(client.start(tracker, server, "services: {}").isSuccessful()).isTrue();
        agent.verify();
    }

    @Test
    void lowDiskOnTheHostIsAWarningNotOffline() {
        agent.expect(requestTo(BASE + "/v1/health")).andRespond(withSuccess("""
                {"status": "ok", "agent": {"version": "0.3.0"}, "warnings": ["Only 1.2 GiB of disk is free"]}""",
                MediaType.APPLICATION_JSON));
        agent.expect(requestTo(BASE + "/v1/stats")).andRespond(withSuccess("{\"totalRam\": 8}", MediaType.APPLICATION_JSON));

        RemoteServerStats stats = client.nodeStats(server);

        assertThat(stats.getStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(stats.getWarning()).contains("Only 1.2 GiB of disk is free");
    }

    // --- TLS pinning and connection pools, against a real HTTPS server -------------------------------------

    private static SSLContext selfSigned(Path dir, String name) throws Exception {
        Path keystore = dir.resolve(name + ".p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "agent", "-keyalg", "EC", "-dname", "CN=" + name, "-validity", "1",
                "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        assertThat(keytool.waitFor()).isZero();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = java.nio.file.Files.newInputStream(keystore)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        return tls;
    }

    /** An HTTPS agent answering every path with a healthy body; /stop waits a while. Records tokens and concurrency. */
    private static final class FakeAgent implements AutoCloseable {
        final com.sun.net.httpserver.HttpsServer https;
        final List<String> tokens = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger mostInFlight = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();

        FakeAgent(SSLContext tls, int port) throws Exception {
            https = com.sun.net.httpserver.HttpsServer.create(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port), 50);
            https.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls));
            https.setExecutor(threads);
            https.createContext("/", exchange -> {
                tokens.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/stop")) {
                    mostInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    inFlight.decrementAndGet();
                }
                byte[] body = (path.endsWith("/check") ? "{\"pass\": true}" : "{\"status\": \"ok\", \"services\": []}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            https.start();
        }

        int port() {
            return https.getAddress().getPort();
        }

        @Override
        public void close() {
            https.stop(0);
            threads.shutdownNow();
        }
    }

    private AgentDockerClient realClient(AgentCertificatePins pins) {
        return new AgentDockerClient(aes, pins, AgentDockerClient.restTemplate(Duration.ofSeconds(5)),
                AgentDockerClient.restTemplate(Duration.ofSeconds(10)), AgentDockerClient.restTemplate(Duration.ofSeconds(30)));
    }

    @Test
    void theFirstCertificateIsPinnedAndAnotherOneGetsNoToken(@TempDir Path dir) throws Exception {
        AgentDockerClient real = realClient(AgentCertificatePins.inMemory());
        server.setIpAddress("127.0.0.1");
        int port;
        try (FakeAgent first = new FakeAgent(selfSigned(dir, "first"), 0)) {
            port = first.port();
            server.setPort(port);
            assertThat(real.check(server).connected()).isTrue();
            assertThat(real.check(server).connected()).isTrue();
            assertThat(first.tokens).containsOnly("Bearer agent-token").hasSize(2);
        }
        try (FakeAgent impostor = new FakeAgent(selfSigned(dir, "second"), port)) {
            ServerCheck check = real.check(server);

            assertThat(check.connected()).isFalse();
            assertThat(check.reason()).contains("different TLS certificate").contains("enter its API token again");
            assertThat(impostor.tokens).isEmpty();
        }
    }

    @Test
    void anUnsavedServerIsCheckedWithoutBeingPinned(@TempDir Path dir) throws Exception {
        AgentCertificatePins pins = AgentCertificatePins.inMemory();
        AgentDockerClient real = realClient(pins);
        server.setId(null);
        server.setApiToken("typed-token");
        server.setIpAddress("127.0.0.1");
        try (FakeAgent agentHost = new FakeAgent(selfSigned(dir, "unsaved"), 0)) {
            server.setPort(agentHost.port());
            assertThat(real.check(server).connected()).isTrue();
        }
        server.setId("s1");
        assertThat(pins.expectation(server).firstContact()).isTrue();
    }

    @Test
    void quickCallsDoNotWaitBehindManyLifecycleCalls(@TempDir Path dir) throws Exception {
        AgentDockerClient real = realClient(AgentCertificatePins.inMemory());
        server.setIpAddress("127.0.0.1");
        try (FakeAgent agentHost = new FakeAgent(selfSigned(dir, "pool"), 0)) {
            server.setPort(agentHost.port());
            assertThat(real.check(server).connected()).isTrue();
            java.util.concurrent.ExecutorService players = java.util.concurrent.Executors.newFixedThreadPool(10);
            List<java.util.concurrent.CompletableFuture<LabActionResult>> pauses = new java.util.ArrayList<>();
            for (int i = 0; i < 10; i++) {
                LabTracker copy = LabTracker.builder().labStarted(tracker.getLabStarted()).build();
                copy.setId("t" + i);
                pauses.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> real.pause(copy, server), players));
            }
            Thread.sleep(500);
            long started = System.nanoTime();
            assertThat(real.check(server).connected()).isTrue();
            assertThat(real.runCheck(tracker, server, "c1", "x", "ana", "Red", 30).passed()).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(900));
            pauses.forEach(pause -> assertThat(pause.join().isSuccessful()).isTrue());
            players.shutdown();
            assertThat(agentHost.mostInFlight.get()).isEqualTo(10);
        }
    }

    @Test
    void fingerprintsAreTheAgentsForm() {
        assertThat(PinnedTls.normalize("ab:cd:ef")).isEqualTo("AB:CD:EF");
        assertThat(PinnedTls.normalize("abcdef")).isEqualTo("AB:CD:EF");
        assertThat(new PinnedTls.Expectation(" ").firstContact()).isTrue();
    }
}
