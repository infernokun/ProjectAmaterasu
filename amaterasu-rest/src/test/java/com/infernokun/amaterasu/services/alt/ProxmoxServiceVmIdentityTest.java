package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * PVE hands the lowest free id to the next clone, so a copy's VM ids are checked against the mark each clone carries
 * before anything stops, destroys or starts them.
 */
class ProxmoxServiceVmIdentityTest {
    static final String API = "https://10.0.0.205:8006/api2/json";
    static final String NODE = API + "/nodes/proxmox2";
    static final String UPID = "UPID:proxmox2:0001:0002:0003:qmtask:105:amaterasu@pve!labs:";

    private MockRestServiceServer node;
    private ProxmoxService proxmox;
    private RemoteServer server;
    private LabTracker tracker;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        node = MockRestServiceServer.bindTo(restTemplate).build();
        AESUtil aes = mock(AESUtil.class);
        when(aes.decrypt("encrypted")).thenReturn("amaterasu@pve!labs=secret");
        proxmox = new ProxmoxService(aes, restTemplate);
        server = RemoteServer.builder().name("pve-a").ipAddress("10.0.0.205").nodeName("proxmox2")
                .serverType(ServerType.PROXMOX).apiToken("encrypted").build();
        server.setId("server-1");
        tracker = ProxmoxServiceTeardownTest.tracker(server);
        tracker.setBridges(new ArrayList<>());
    }

    private void ok(String url, HttpMethod method, String body) {
        node.expect(requestTo(url)).andExpect(method(method)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private void status(int vmid, String name, String state) {
        ok(NODE + "/qemu/" + vmid + "/status/current", HttpMethod.GET,
                "{\"data\":{\"vmid\":" + vmid + ",\"name\":\"" + name + "\",\"status\":\"" + state + "\"}}");
    }

    private void config(int vmid, String name, String description) {
        ok(NODE + "/qemu/" + vmid + "/config", HttpMethod.GET, "{\"data\":{\"name\":\"" + name + "\""
                + (description != null ? ",\"description\":\"" + description.replace("\n", "\\n") + "\"" : "") + "}}");
    }

    private void task(String exitstatus) {
        ok(NODE + "/tasks/" + UPID + "/status", HttpMethod.GET,
                "{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"" + exitstatus + "\"}}");
    }

    @Test
    void theMarkNamesTheCopy() {
        assertThat(ProxmoxService.cloneDescription(tracker)).isEqualTo("Pivot for Red Fox\namaterasu-copy: lt1");
        assertThat(ProxmoxService.copyMarkOf("Pivot for Red Fox\namaterasu-copy: lt1\n")).isEqualTo("lt1");
        assertThat(ProxmoxService.copyMarkOf("Pivot for Red Fox")).isNull();
        assertThat(ProxmoxService.copyMarkOf(null)).isNull();
    }

    @Test
    void teardownLeavesAVmThatNowBelongsToAnotherCopyAlone() {
        status(105, "vm105", "stopped");
        status(106, "Blue-Other-target", "running");
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "Blue-Other-target", "Other for Blue\namaterasu-copy: lt9");
        // Only 105 is destroyed; 106 is never stopped
        ok(NODE + "/qemu/105?purge=1&destroy-unreferenced-disks=1", HttpMethod.DELETE, "{\"data\":\"" + UPID + "\"}");
        task("OK");

        LabActionResult result = proxmox.teardownProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
        assertThat(tracker.getVms()).isEmpty();
    }

    @Test
    void aVmClonedBeforeMarksIsKnownByItsName() {
        status(105, "vm105", "stopped");
        status(106, "vm106", "stopped");
        config(105, "vm105", "Pivot for Red Fox");
        // Unmarked and renamed: not the VM the copy made
        config(106, "someone-elses", null);
        ok(NODE + "/qemu/105?purge=1&destroy-unreferenced-disks=1", HttpMethod.DELETE, "{\"data\":\"" + UPID + "\"}");
        task("OK");

        assertThat(proxmox.teardownProxmoxLab(tracker, server).isSuccessful()).isTrue();
        node.verify();
    }

    @Test
    void pauseDropsAReusedIdAndShutsDownOnlyTheCopysOwn() {
        status(105, "vm105", "running");
        status(106, "vm106", "running");
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "vm106", "Pivot for Red Fox\namaterasu-copy: lt7");
        ok(NODE + "/qemu/105/status/shutdown", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":105,\"status\":\"stopped\"},{\"vmid\":106,\"status\":\"running\"}]}");
        status(105, "vm105", "stopped");

        LabActionResult result = proxmox.pauseProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
        assertThat(tracker.getVms()).extracting(ProxmoxVM::getVmid).containsExactly(105);
    }

    private void deployed(boolean... configured) {
        List<ProxmoxVM> vms = new ArrayList<>();
        for (int i = 0; i < configured.length; i++) {
            vms.add(ProxmoxVM.builder().vmid(105 + i).name("vm" + (105 + i)).status("stopped")
                    .configured(configured[i]).deploymentSize(2).build());
        }
        tracker.setVms(vms);
    }

    @Test
    void aDeploymentIsCompleteWhenEveryCloneWasSetUpAndNoneIsGone() {
        deployed(true, true);
        assertThat(ProxmoxService.deploymentComplete(tracker)).isTrue();
        deployed(true, false);
        assertThat(ProxmoxService.deploymentComplete(tracker)).as("a clone without its NICs or password").isFalse();
        deployed(true);
        assertThat(ProxmoxService.deploymentComplete(tracker)).as("a clone that never got made, or is gone").isFalse();
        deployed();
        assertThat(ProxmoxService.deploymentComplete(tracker)).isFalse();
        // Deployed before this was kept: as many VMs as the lab has templates
        tracker.setVms(new ArrayList<>(List.of(ProxmoxServiceTeardownTest.vm(105, "stopped"))));
        assertThat(ProxmoxService.deploymentComplete(tracker)).isTrue();
        tracker.setVms(new ArrayList<>(List.of(ProxmoxServiceTeardownTest.vm(105, "stopped"),
                ProxmoxServiceTeardownTest.vm(106, "stopped"))));
        assertThat(ProxmoxService.deploymentComplete(tracker)).isFalse();
    }

    @Test
    void startingAHalfDeployedVmCopyTearsItDownAndDeploysAgain() {
        deployed(true, false);
        status(105, "vm105", "running");
        status(106, "vm106", "stopped");
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "vm106", "Pivot for Red Fox\namaterasu-copy: lt1");
        // The teardown, then the deploy (which stops here: the template is gone)
        status(105, "vm105", "running");
        status(106, "vm106", "stopped");
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "vm106", "Pivot for Red Fox\namaterasu-copy: lt1");
        ok(NODE + "/qemu/105/status/stop", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        // Both destroys go out before either is waited for
        ok(NODE + "/qemu/105?purge=1&destroy-unreferenced-disks=1", HttpMethod.DELETE, "{\"data\":\"" + UPID + "\"}");
        ok(NODE + "/qemu/106?purge=1&destroy-unreferenced-disks=1", HttpMethod.DELETE, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        task("OK");
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":200,\"name\":\"other\",\"status\":\"running\"}]}");

        LabActionResult result = proxmox.resumeProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("did not finish deploying; deploying it again")
                .contains("Templates not found on pve-a: [9000]");
        assertThat(tracker.getVms()).isEmpty();
    }

    @Test
    void aHalfDeployedMixedCopyIsLeftForARebuild() {
        tracker.getLabStarted().setLabType(LabType.MIXED);
        deployed(true, false);
        status(105, "vm105", "stopped");
        status(106, "vm106", "stopped");
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "vm106", "Pivot for Red Fox\namaterasu-copy: lt1");

        LabActionResult result = proxmox.resumeProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("rebuild it");
    }

    @Test
    void pauseShutsEveryVmDownAtOnceAndWaitsOnlyForTheOnesThatExist() {
        tracker.getVms().add(ProxmoxServiceTeardownTest.vm(107, "running"));
        status(105, "vm105", "running");
        status(106, "vm106", "running");
        // 107 was deleted by hand
        node.expect(requestTo(NODE + "/qemu/107/status/current")).andRespond(ProxmoxServiceTeardownTest.doesNotExist(107));
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "vm106", "Pivot for Red Fox\namaterasu-copy: lt1");
        ok(NODE + "/qemu/105/status/shutdown", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        ok(NODE + "/qemu/106/status/shutdown", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        task("WARNINGS: 1");
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":105,\"status\":\"stopped\"},{\"vmid\":106,\"status\":\"stopped\"}]}");
        status(105, "vm105", "stopped");
        status(106, "vm106", "stopped");

        LabActionResult result = proxmox.pauseProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
        assertThat(tracker.getVms()).extracting(ProxmoxVM::getVmid).containsExactly(105, 106);
    }

    @Test
    void aCloneWhoseIdWasTakenMeanwhileGetsAnother() {
        Lab lab = Lab.builder().name("Pivot").labType(LabType.VIRTUAL_MACHINE).vmIds(List.of(9001)).build();
        tracker.setLabStarted(lab);
        tracker.setVms(new ArrayList<>());
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":9001,\"name\":\"tpl-target\",\"status\":\"stopped\",\"template\":1}]}");
        ok(NODE + "/qemu/9001/config", HttpMethod.GET, "{\"data\":{\"name\":\"tpl-target\"}}");
        ok(API + "/cluster/nextid", HttpMethod.GET, "{\"data\":\"105\"}");
        node.expect(requestTo(NODE + "/qemu/9001/clone")).andExpect(method(HttpMethod.POST)).andRespond(
                org.springframework.test.web.client.response.MockRestResponseCreators.withServerError().body(
                        "{\"data\":null,\"message\":\"unable to create VM 105: config file already exists\\n\"}")
                        .contentType(MediaType.APPLICATION_JSON));
        ok(API + "/cluster/nextid", HttpMethod.GET, "{\"data\":\"106\"}");
        ok(NODE + "/qemu/9001/clone", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        ok(NODE + "/qemu/106/config", HttpMethod.PUT, "{\"data\":null}");
        ok(NODE + "/qemu/106/status/start", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":106,\"status\":\"running\"}]}");
        status(106, "Red-Fox-Pivot-tpl-target", "running");

        LabActionResult result = proxmox.deployProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
        assertThat(tracker.getVms()).extracting(ProxmoxVM::getVmid).containsExactly(106);
    }

    @Test
    void theConnectionPoolLeavesRoomForConsolesDuringDeploys() {
        var pool = ProxmoxService.connectionManager(null);
        assertThat(pool.getDefaultMaxPerRoute()).isEqualTo(ProxmoxService.MAX_CONNECTIONS_PER_NODE).isGreaterThanOrEqualTo(50);
        assertThat(pool.getMaxTotal()).isEqualTo(ProxmoxService.MAX_CONNECTIONS);
        assertThat(ProxmoxService.CONNECTION_WAIT.toSeconds()).isLessThanOrEqualTo(10);
        pool.close();
    }

    @Test
    void resumeStartsVmsWhoseStartLoggedWarnings() {
        deployed(true, true);
        status(105, "vm105", "stopped");
        status(106, "vm106", "stopped");
        config(105, "vm105", "Pivot for Red Fox\namaterasu-copy: lt1");
        config(106, "vm106", "Pivot for Red Fox\namaterasu-copy: lt1");
        ok(NODE + "/qemu/105/status/start", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("WARNINGS: 1");
        ok(NODE + "/qemu/106/status/start", HttpMethod.POST, "{\"data\":\"" + UPID + "\"}");
        task("OK");
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":105,\"status\":\"running\"},{\"vmid\":106,\"status\":\"running\"}]}");
        status(105, "vm105", "running");
        status(106, "vm106", "running");

        LabActionResult result = proxmox.resumeProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).as(result.getOutput()).isTrue();
    }

    @Test
    void aCloneWhoseTaskFailedIsNotKeptOnTheCopy() {
        Lab lab = Lab.builder().name("Pivot").labType(LabType.VIRTUAL_MACHINE).vmIds(List.of(9001)).build();
        tracker.setLabStarted(lab);
        tracker.setVms(new ArrayList<>());
        List<String> clonePosts = new ArrayList<>();
        ok(NODE + "/qemu", HttpMethod.GET, "{\"data\":[{\"vmid\":9001,\"name\":\"tpl-target\",\"status\":\"stopped\",\"template\":1}]}");
        ok(NODE + "/qemu/9001/config", HttpMethod.GET, "{\"data\":{\"name\":\"tpl-target\"}}");
        ok(API + "/cluster/nextid", HttpMethod.GET, "{\"data\":\"105\"}");
        node.expect(requestTo(NODE + "/qemu/9001/clone")).andExpect(method(HttpMethod.POST))
                .andExpect(request -> clonePosts.add(((MockClientHttpRequest) request).getBodyAsString()))
                .andRespond(withSuccess("{\"data\":\"" + UPID + "\"}", MediaType.APPLICATION_JSON));
        task("clone failed: storage 'local-lvm' has no space left");

        LabActionResult result = proxmox.deployProxmoxLab(tracker, server);

        node.verify();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getOutput()).contains("Clone of tpl-target failed");
        // PVE freed 105; a later stop of this copy must not reach whatever gets it next
        assertThat(tracker.getVms()).isEmpty();
        assertThat(clonePosts).singleElement().asString().contains("amaterasu-copy: lt1");
    }
}
