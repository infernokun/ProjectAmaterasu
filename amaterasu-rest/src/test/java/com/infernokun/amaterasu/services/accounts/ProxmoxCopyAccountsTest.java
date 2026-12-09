package com.infernokun.amaterasu.services.accounts;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVMConfig;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.utils.AESUtil;
import com.infernokun.amaterasu.utils.PlayerLogins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.manyTimes;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Player logins in VMs through the Proxmox guest agent, against a mocked Proxmox API: the account script per OS, the
 * password only as stdin, retries while a guest boots, and failures that name the VM.
 */
class ProxmoxCopyAccountsTest {
    static final String NODE = "https://10.0.0.205:8006/api2/json/nodes/proxmox2";
    static final String PASSWORD = "k7mq-x3vt-9hwp-r2nd";
    static final String AGENT_NOT_RUNNING = "{\"data\":null,\"message\":\"QEMU guest agent is not running\\n\"}";

    private final ObjectMapper json = new ObjectMapper();
    private MockRestServiceServer node;
    private ProxmoxService proxmox;
    private ProxmoxCopyAccounts accounts;
    private LabTracker tracker;
    private final List<JsonNode> execs = new ArrayList<>();
    private ListAppender<ILoggingEvent> logs;
    private Level appLevel;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        node = MockRestServiceServer.bindTo(restTemplate).build();
        AmaterasuConfig config = new AmaterasuConfig();
        config.setEncryptionKey("test-encryption-key-at-least-32-characters");
        AESUtil aes = new AESUtil(config);
        proxmox = new ProxmoxService(aes, restTemplate);
        accounts = new ProxmoxCopyAccounts(proxmox, 2, 5, 10);
        RemoteServer server = RemoteServer.builder().name("pve-a").ipAddress("10.0.0.205").nodeName("proxmox2")
                .serverType(ServerType.PROXMOX).apiToken(aes.encrypt("amaterasu@pve!labs=secret")).build();
        server.setId("server-1");
        tracker = LabTracker.builder().labStatus(LabStatus.ACTIVE)
                .labStarted(Lab.builder().name("Triage").labType(LabType.VIRTUAL_MACHINE).build())
                .labOwner(Team.builder().name("Red Fox").build()).remoteServer(server)
                .vms(new ArrayList<>(List.of(
                        vm(201, "pmg-jump", true, false),
                        vm(202, "pmg-fs01", true, true),
                        vm(203, "pmg-db", false, false))))
                .build();
        tracker.setId("lt1");

        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
        Logger app = (Logger) LoggerFactory.getLogger("com.infernokun");
        appLevel = app.getLevel();
        app.setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.infernokun")).setLevel(appLevel);
    }

    private static ProxmoxVM vm(int vmid, String name, boolean accounts, boolean windows) {
        return ProxmoxVM.builder().vmid(vmid).name(name).status("running").guestAgent(true).ready(true)
                .accounts(accounts).windows(windows).build();
    }

    private RequestMatcher capture() {
        return request -> execs.add(json.readTree(((MockClientHttpRequest) request).getBodyAsString()));
    }

    private void execOk(int vmid, int pid) {
        node.expect(requestTo(NODE + "/qemu/" + vmid + "/agent/exec")).andExpect(method(HttpMethod.POST))
                .andExpect(capture())
                .andRespond(withSuccess("{\"data\":{\"pid\":" + pid + "}}", MediaType.APPLICATION_JSON));
        exited(vmid, pid, 0, "ready\n");
    }

    private void exited(int vmid, int pid, int code, String out) {
        node.expect(requestTo(NODE + "/qemu/" + vmid + "/agent/exec-status?pid=" + pid))
                .andRespond(withSuccess("{\"data\":{\"exited\":1,\"exitcode\":" + code + ",\"out-data\":"
                        + json.valueToTree(out) + "}}", MediaType.APPLICATION_JSON));
    }

    private void assertNoPasswordLogged() {
        assertThat(logs.list).noneMatch(event -> event.getFormattedMessage().contains(PASSWORD));
    }

    @Test
    void onlyVmsFromTemplatesTaggedAccountsTakeLogins() {
        assertThat(accounts.supports(tracker)).isTrue();
        assertThat(PlayerLogins.accountVms(tracker)).extracting(ProxmoxVM::getVmid).containsExactly(201, 202);
        assertThat(accounts.maxNameLength(tracker)).isEqualTo(20);

        tracker.getVms().forEach(vm -> vm.setAccounts(false));
        assertThat(accounts.supports(tracker)).isFalse();
    }

    @Test
    void aTemplatesTagAndOsTypeMakeTheCloneTakeLogins() {
        ProxmoxVMConfig config = new ProxmoxVMConfig();
        config.setTags("bastion;accounts");
        config.setAgent("enabled=1");
        config.setOstype("win11");
        assertThat(config.isAccounts()).isTrue();
        assertThat(config.isWindows()).isTrue();
        config.setAgent("0");
        assertThat(config.isAccounts()).as("needs the guest agent").isFalse();
    }

    @Test
    void addRunsTheScriptForEachOsWithThePasswordOnStdinOnly() {
        execOk(201, 11);
        execOk(202, 12);

        accounts.apply(tracker, CopyAccounts.Action.ADD, "p-ana", PASSWORD, "team");

        node.verify();
        assertThat(execs).hasSize(2);
        assertThat(json.convertValue(execs.get(0).get("command"), List.class))
                .containsExactly("/usr/local/bin/amaterasu-account", "add", "p-ana", "--group", "team");
        assertThat(json.convertValue(execs.get(1).get("command"), List.class)).containsExactly(
                "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-File", "C:\\ProgramData\\Amaterasu\\amaterasu-account.ps1",
                "add", "p-ana", "-Group", "team");
        assertThat(execs).allSatisfy(exec -> {
            assertThat(exec.get("input-data").asText()).isEqualTo(PASSWORD + "\n");
            assertThat(exec.get("command").toString()).doesNotContain(PASSWORD);
        });
        assertNoPasswordLogged();
    }

    @Test
    void lockAndUnlockSendNoStdin() {
        execOk(201, 21);
        execOk(202, 22);
        execOk(201, 23);
        execOk(202, 24);
        accounts.apply(tracker, CopyAccounts.Action.LOCK, "p-ana", null, null);
        accounts.apply(tracker, CopyAccounts.Action.UNLOCK, "p-ana", null, null);

        node.verify();
        assertThat(execs).extracting(exec -> exec.has("input-data")).containsOnly(false);
        assertThat(execs.get(0).get("command").toString()).contains("\"lock\",\"p-ana\"").doesNotContain("--group");
        assertThat(execs.get(3).get("command").toString()).contains("\"unlock\",\"p-ana\"").doesNotContain("-Group");
    }

    @Test
    void aGuestStillBootingIsTriedAgainUntilItsAgentAnswers() {
        node.expect(times(2), requestTo(NODE + "/qemu/201/agent/exec"))
                .andRespond(withServerError().body(AGENT_NOT_RUNNING).contentType(MediaType.APPLICATION_JSON));
        execOk(201, 31);
        execOk(202, 32);

        accounts.apply(tracker, CopyAccounts.Action.ADD, "p-ana", PASSWORD, null);

        node.verify();
        assertNoPasswordLogged();
    }

    @Test
    void theWaitIsBoundedAndTheFailureNamesTheVm() {
        node.expect(manyTimes(), requestTo(NODE + "/qemu/201/agent/exec"))
                .andRespond(withServerError().body(AGENT_NOT_RUNNING).contentType(MediaType.APPLICATION_JSON));
        accounts = new ProxmoxCopyAccounts(proxmox, 0, 5, 1);
        tracker.getVms().get(1).setAccounts(false);

        long started = System.nanoTime();
        assertThatThrownBy(() -> accounts.apply(tracker, CopyAccounts.Action.ADD, "p-ana", PASSWORD, null))
                .isInstanceOf(CopyAccounts.Failed.class)
                .hasMessageContaining("pmg-jump").hasMessageContaining("guest agent is not running")
                .hasMessageNotContaining(PASSWORD);
        assertThat(System.nanoTime() - started).isLessThan(5_000_000_000L);
        assertNoPasswordLogged();
    }

    @Test
    void aScriptThatFailsFailsTheActionWithItsLastLine() {
        node.expect(requestTo(NODE + "/qemu/201/agent/exec"))
                .andRespond(withSuccess("{\"data\":{\"pid\":41}}", MediaType.APPLICATION_JSON));
        exited(201, 41, 1, "amaterasu-account: useradd p-ana failed\n");
        execOk(202, 42);

        assertThatThrownBy(() -> accounts.apply(tracker, CopyAccounts.Action.ADD, "p-ana", PASSWORD, null))
                .isInstanceOf(CopyAccounts.Failed.class)
                .hasMessage("Could not add p-ana on pmg-jump (amaterasu-account: useradd p-ana failed)");
        node.verify();
    }

    @Test
    void aMissingPermissionIsNotRetriedAndSaysWhatTheTokenNeeds() {
        node.expect(times(1), requestTo(NODE + "/qemu/201/agent/exec")).andRespond(withStatus(HttpStatus.FORBIDDEN)
                .body("{\"data\":null,\"message\":\"Permission check failed (/vms/201, VM.Monitor)\"}")
                .contentType(MediaType.APPLICATION_JSON));
        tracker.getVms().get(1).setAccounts(false);

        assertThatThrownBy(() -> accounts.apply(tracker, CopyAccounts.Action.LOCK, "p-ana", null, null))
                .isInstanceOf(CopyAccounts.Failed.class).hasMessageContaining("VM.GuestAgent.Unrestricted");
        node.verify();
    }

    @Test
    void aCommandIsWaitedForUntilItExits() {
        node.expect(requestTo(NODE + "/qemu/201/agent/exec"))
                .andRespond(withSuccess("{\"data\":{\"pid\":51}}", MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/201/agent/exec-status?pid=51"))
                .andRespond(withSuccess("{\"data\":{\"exited\":0}}", MediaType.APPLICATION_JSON));
        exited(201, 51, 0, "p-ana: locked\n");
        tracker.getVms().get(1).setAccounts(false);

        accounts.apply(tracker, CopyAccounts.Action.LOCK, "p-ana", null, null);
        node.verify();
    }

    @Test
    void runningNeedsEveryLoginVmsAgentToHaveAnswered() {
        assertThat(accounts.running(tracker)).isTrue();
        tracker.getVms().get(1).setReady(false);
        assertThat(accounts.running(tracker)).as("Windows still booting").isFalse();
        tracker.getVms().get(1).setReady(true);
        tracker.getVms().get(2).setReady(false);
        assertThat(accounts.running(tracker)).as("a VM without logins does not count").isTrue();
        tracker.setLabStatus(LabStatus.PAUSED);
        assertThat(accounts.running(tracker)).isFalse();
    }
}
