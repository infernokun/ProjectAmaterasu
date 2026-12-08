package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabSegment;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVMConfig;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** A mixed copy's shared networks: SDN VXLAN vnets in one zone whose peers include the Docker host. */
class ProxmoxServiceSegmentsTest {
    static final String API = "https://192.168.10.11:8006/api2/json";
    static final String OK = "{\"data\":null}";

    private MockRestServiceServer pve;
    private ProxmoxService proxmox;
    private RemoteServer server;
    private LabTracker tracker;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        pve = MockRestServiceServer.bindTo(restTemplate).build();
        AESUtil aes = mock(AESUtil.class);
        when(aes.decrypt("encrypted")).thenReturn("root@pam!amaterasu=secret");
        proxmox = new ProxmoxService(aes, restTemplate);
        server = RemoteServer.builder().name("proxmox1").ipAddress("192.168.10.11").nodeName("proxmox1")
                .serverType(ServerType.PROXMOX).apiToken("encrypted").build();
        server.setId("pve-1");
        tracker = LabTracker.builder().build();
        tracker.setId("lt1");
    }

    private static Map<String, String> networks(String... bridges) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String bridge : bridges) {
            map.put(bridge, bridge);
        }
        return map;
    }

    @Test
    void makesTheZoneAndOneVnetPerNetworkSkippingTakenVnis() {
        pve.expect(requestTo(API + "/cluster/sdn/zones")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/zones")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"peers\":\"192.168.10.11,192.168.10.13\"")))
                .andExpect(content().string(containsString("\"type\":\"vxlan\"")))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[{\"vnet\":\"amx00001\",\"tag\":4100001,\"zone\":\"amlabs\"}]}",
                        MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"tag\":4100003")))
                .andExpect(content().string(containsString("\"vnet\":\"amx00003\"")))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"tag\":4100004")))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn")).andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        List<String> out = new ArrayList<>();
        List<LabSegment> made = proxmox.createSegments(server, tracker, networks("vmbr201", "vmbr202"),
                "192.168.10.13", Set.of(4100002), out);

        pve.verify();
        assertThat(made).containsExactly(new LabSegment("vmbr201", "vmbr201", "amx00003", 4100003),
                new LabSegment("vmbr202", "vmbr202", "amx00004", 4100004));
        assertThat(tracker.getSegments()).isEqualTo(made);
    }

    @Test
    void addsANewDockerHostToTheZonesPeers() {
        pve.expect(requestTo(API + "/cluster/sdn/zones")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[{\"zone\":\"amlabs\",\"type\":\"vxlan\",\"peers\":\"192.168.10.11,192.168.10.14\"}]}",
                        MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/zones/amlabs")).andExpect(method(HttpMethod.PUT))
                .andExpect(content().string(containsString("\"peers\":\"192.168.10.11,192.168.10.14,192.168.10.13\"")))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn")).andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        assertThat(proxmox.createSegments(server, tracker, networks("vmbr201"), "192.168.10.13", Set.of(), new ArrayList<>()))
                .hasSize(1);
        pve.verify();
    }

    @Test
    void aFailedVnetUndoesTheOnesMade() {
        pve.expect(requestTo(API + "/cluster/sdn/zones")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[{\"zone\":\"amlabs\",\"type\":\"vxlan\",\"peers\":\"192.168.10.11,192.168.10.13\"}]}",
                        MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());
        // the undo: the first vnet is removed again
        pve.expect(requestTo(API + "/cluster/sdn/vnets")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[{\"vnet\":\"amx00001\",\"tag\":4100001}]}", MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn/vnets/amx00001")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
        pve.expect(requestTo(API + "/cluster/sdn")).andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));

        assertThat(proxmox.createSegments(server, tracker, networks("vmbr201", "vmbr202"), "192.168.10.13", Set.of(),
                new ArrayList<>())).isEmpty();
        pve.verify();
        assertThat(tracker.getSegments()).isEmpty();
    }

    @Test
    void refusesAZoneOfTheSameNameThatIsNotVxlan() {
        pve.expect(requestTo(API + "/cluster/sdn/zones")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"data\":[{\"zone\":\"amlabs\",\"type\":\"simple\"}]}", MediaType.APPLICATION_JSON));
        List<String> out = new ArrayList<>();
        assertThat(proxmox.createSegments(server, tracker, networks("vmbr201"), "192.168.10.13", Set.of(), out)).isEmpty();
        assertThat(out).anyMatch(line -> line.contains("not a VXLAN zone"));
    }

    @Test
    void lanNicsOnAVnetTakeItsMtu() {
        ProxmoxVMConfig config = new ProxmoxVMConfig();
        config.setDynamicProperties("net0", "virtio=BC:24:11:00:00:01,bridge=vmbr201,firewall=1");
        config.setDynamicProperties("net1", "virtio=BC:24:11:00:00:02,bridge=vmbr202");
        Map<String, Object> out = ProxmoxService.labNetworkConfig(config,
                Map.of("vmbr201", "amx00003", "vmbr202", "abr4"), Set.of("amx00003"));
        assertThat(out.get("net0")).isEqualTo("virtio,bridge=amx00003,firewall=1,mtu=1");
        assertThat(out.get("net1")).isEqualTo("virtio,bridge=abr4");
    }
}
