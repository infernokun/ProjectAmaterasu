package com.infernokun.amaterasu.services.cron;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.accounts.CopyStartedEvent;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.assertj.core.api.Assertions.assertThat;

/** The minute poll marks a lab DEGRADED only for VMs Proxmox says are gone, never for a failed read. */
class ProxmoxLabStatsServiceTest {
    private static final String NODE = "https://10.0.0.205:8006/api2/json/nodes/proxmox2";

    private MockRestServiceServer node;
    private LabTrackerService trackers;
    private ProxmoxLabStatsService stats;
    private ProxmoxService proxmox;
    private LabTracker tracker;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        node = MockRestServiceServer.bindTo(restTemplate).build();
        AESUtil aes = mock(AESUtil.class);
        when(aes.decrypt("encrypted")).thenReturn("amaterasu@pve!labs=secret");
        trackers = mock(LabTrackerService.class);
        proxmox = new ProxmoxService(aes, restTemplate);
        stats = new ProxmoxLabStatsService(proxmox, trackers, new LabActionGuard());

        RemoteServer server = RemoteServer.builder().name("pve-a").ipAddress("10.0.0.205").nodeName("proxmox2")
                .serverType(ServerType.PROXMOX).apiToken("encrypted").build();
        server.setId("server-1");
        tracker = LabTracker.builder().labStatus(LabStatus.ACTIVE)
                .labStarted(Lab.builder().name("Pivot").labType(LabType.VIRTUAL_MACHINE).build())
                .labOwner(Team.builder().name("Red Fox").build()).remoteServer(server)
                .vms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(105).status("running").build(),
                        ProxmoxVM.builder().vmid(106).status("running").build())))
                .build();
        tracker.setId("lt1");
        when(trackers.findAllLabTrackers()).thenReturn(List.of(tracker));
    }

    private static String running(int vmid) {
        return "{\"data\":{\"vmid\":" + vmid + ",\"status\":\"running\"}}";
    }

    @Test
    void aFailedReadLeavesTheLabAlone() {
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(running(105), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/106/status/current")).andRespond(withStatus(HttpStatusCode.valueOf(595)));

        stats.updateActiveProxmoxLabStats();

        node.verify();
        verify(trackers, never()).updateVmsIfStatus(any(), anyList(), any(), any());
    }

    @Test
    void anExpiredTokenLeavesTheLabAlone() {
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        stats.updateActiveProxmoxLabStats();

        verify(trackers, never()).updateVmsIfStatus(any(), anyList(), any(), any());
    }

    @Test
    void aVmThatDoesNotExistDegradesTheLab() {
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(running(105), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/106/status/current")).andRespond(withServerError()
                .body("{\"data\":null,\"message\":\"Configuration file 'nodes/proxmox2/qemu-server/106.conf' does not exist\\n\"}"));

        stats.updateActiveProxmoxLabStats();

        // The gone id is dropped: PVE hands it to the next clone, which a later stop must not touch
        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> vms.size() == 1 && vms.get(0).getVmid() == 105),
                eq(LabStatus.DEGRADED), eq(LabStatus.ACTIVE));
    }

    @Test
    void anIdNowHeldByAnotherCopysVmIsDroppedAndDegradesTheLab() {
        tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(105).name("Red-Fox-Pivot-target").status("running").build(),
                ProxmoxVM.builder().vmid(106).name("Red-Fox-Pivot-kali").status("running").build())));
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(
                "{\"data\":{\"vmid\":105,\"name\":\"Red-Fox-Pivot-target\",\"status\":\"running\"}}", MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/106/status/current")).andRespond(withSuccess(
                "{\"data\":{\"vmid\":106,\"name\":\"Blue-Pivot-kali\",\"status\":\"running\"}}", MediaType.APPLICATION_JSON));
        // Only the VM whose name changed is checked against its mark
        node.expect(requestTo(NODE + "/qemu/106/config")).andRespond(withSuccess(
                "{\"data\":{\"name\":\"Blue-Pivot-kali\",\"description\":\"Pivot for Blue\\namaterasu-copy: lt2\"}}",
                MediaType.APPLICATION_JSON));

        stats.updateActiveProxmoxLabStats();

        node.verify();
        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> vms.size() == 1 && vms.get(0).getVmid() == 105),
                eq(LabStatus.DEGRADED), eq(LabStatus.ACTIVE));
    }

    @Test
    void aRenamedVmThatIsStillTheCopysStays() {
        tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(105).name("Red-Fox-Pivot-target").status("running").build())));
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(
                "{\"data\":{\"vmid\":105,\"name\":\"target-renamed\",\"status\":\"running\"}}", MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/105/config")).andRespond(withSuccess(
                "{\"data\":{\"name\":\"target-renamed\",\"description\":\"Pivot for Red Fox\\namaterasu-copy: lt1\\n\"}}",
                MediaType.APPLICATION_JSON));

        stats.updateActiveProxmoxLabStats();

        node.verify();
        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> vms.size() == 1), eq(LabStatus.ACTIVE), eq(LabStatus.ACTIVE));
    }

    private static final String AGENT_INTERFACES = "{\"data\":{\"result\":["
            + "{\"name\":\"lo\",\"hardware-address\":\"00:00:00:00:00:00\",\"ip-addresses\":[{\"ip-address\":\"127.0.0.1\",\"ip-address-type\":\"ipv4\",\"prefix\":8}]},"
            + "{\"name\":\"eth1\",\"hardware-address\":\"bc:24:11:c3:00:47\",\"ip-addresses\":[{\"ip-address\":\"172.16.0.1\",\"ip-address-type\":\"ipv4\",\"prefix\":24}]},"
            + "{\"name\":\"eth0\",\"hardware-address\":\"bc:24:11:fa:35:62\",\"ip-addresses\":[{\"ip-address\":\"10.0.0.42\",\"ip-address-type\":\"ipv4\",\"prefix\":24},"
            + "{\"ip-address\":\"fe80::be24:11ff:fefa:3562\",\"ip-address-type\":\"ipv6\",\"prefix\":64}]}]}}";

    @Test
    void theCronFillsInTheBastionAddressAndReadiness() {
        tracker.setVms(new ArrayList<>(List.of(
                ProxmoxVM.builder().vmid(105).status("running").role("bastion").ciuser("player").guestAgent(true).ready(false)
                        .macs(Map.of("net0", "bc:24:11:fa:35:62", "net1", "bc:24:11:c3:00:47")).build(),
                ProxmoxVM.builder().vmid(106).status("running").guestAgent(true).ready(false).build(),
                ProxmoxVM.builder().vmid(107).status("running").build())));
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(running(105), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/106/status/current")).andRespond(withSuccess(running(106), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/107/status/current")).andRespond(withSuccess(running(107), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/105/agent/network-get-interfaces"))
                .andRespond(withSuccess(AGENT_INTERFACES, MediaType.APPLICATION_JSON));
        // 106's agent is still starting; 107 has no agent and is never asked
        node.expect(requestTo(NODE + "/qemu/106/agent/network-get-interfaces")).andRespond(withServerError()
                .body("{\"data\":null,\"message\":\"QEMU guest agent is not running\\n\"}").contentType(MediaType.APPLICATION_JSON));

        stats.updateActiveProxmoxLabStats();

        node.verify();
        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> {
            ProxmoxVM bastion = vms.get(0);
            return bastion.getVmid() == 105 && "10.0.0.42".equals(bastion.getAccessAddress())
                    && "172.16.0.0/24".equals(bastion.getLabSubnet()) && Boolean.TRUE.equals(bastion.getReady())
                    && "bastion".equals(bastion.getRole()) && "player".equals(bastion.getCiuser())
                    && Boolean.FALSE.equals(vms.get(1).getReady()) && vms.get(2).getReady() == null;
        }), eq(LabStatus.ACTIVE), eq(LabStatus.ACTIVE));
    }

    @Test
    void aReadyBastionWithAnAddressIsNotAskedAgain() {
        tracker.setVms(new ArrayList<>(List.of(
                ProxmoxVM.builder().vmid(105).status("running").role("bastion").guestAgent(true).ready(true)
                        .accessAddress("10.0.0.42").macs(Map.of("net0", "bc:24:11:fa:35:62")).build())));
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(running(105), MediaType.APPLICATION_JSON));

        stats.updateActiveProxmoxLabStats();

        node.verify();
        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> "10.0.0.42".equals(vms.get(0).getAccessAddress())
                && Boolean.TRUE.equals(vms.get(0).getReady())), eq(LabStatus.ACTIVE), eq(LabStatus.ACTIVE));
    }

    @Test
    void aStoppedVmIsNotReady() {
        tracker.setVms(new ArrayList<>(List.of(
                ProxmoxVM.builder().vmid(105).status("running").guestAgent(true).ready(true).build())));
        node.expect(requestTo(NODE + "/qemu/105/status/current"))
                .andRespond(withSuccess("{\"data\":{\"vmid\":105,\"status\":\"stopped\"}}", MediaType.APPLICATION_JSON));

        stats.updateActiveProxmoxLabStats();

        node.verify();
        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> Boolean.FALSE.equals(vms.get(0).getReady())),
                eq(LabStatus.ACTIVE), eq(LabStatus.ACTIVE));
        assertThat(tracker.getVms().get(0).getReady()).isTrue();
    }

    @Test
    void runningVmsKeepTheLabActive() {
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(running(105), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/106/status/current")).andRespond(withSuccess(running(106), MediaType.APPLICATION_JSON));

        stats.updateActiveProxmoxLabStats();

        verify(trackers).updateVmsIfStatus(eq(tracker), argThat(vms -> vms.size() == 2), eq(LabStatus.ACTIVE), eq(LabStatus.ACTIVE));
    }

    @Test
    void aLoginVmWhoseAgentAnswersAtLastSyncsTheCopysPlayerLogins() {
        List<Object> published = new ArrayList<>();
        stats = new ProxmoxLabStatsService(proxmox, trackers, new LabActionGuard(), published::add);
        tracker.setVms(new ArrayList<>(List.of(
                ProxmoxVM.builder().vmid(105).status("running").guestAgent(true).ready(false).accounts(true).build())));
        node.expect(requestTo(NODE + "/qemu/105/status/current")).andRespond(withSuccess(running(105), MediaType.APPLICATION_JSON));
        node.expect(requestTo(NODE + "/qemu/105/agent/network-get-interfaces"))
                .andRespond(withSuccess(AGENT_INTERFACES, MediaType.APPLICATION_JSON));
        when(trackers.updateVmsIfStatus(any(), anyList(), any(), any())).thenReturn(true);

        stats.updateActiveProxmoxLabStats();

        node.verify();
        assertThat(published).singleElement().isEqualTo(new CopyStartedEvent("lt1"));
    }
}
