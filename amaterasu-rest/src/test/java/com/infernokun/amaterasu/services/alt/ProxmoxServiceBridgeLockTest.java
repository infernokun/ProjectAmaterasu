package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.infernokun.amaterasu.services.alt.ProxmoxFixtures.changedVmbr0Address;
import static com.infernokun.amaterasu.services.alt.ProxmoxFixtures.diff;
import static com.infernokun.amaterasu.services.alt.ProxmoxFixtures.network;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Bridge work waits only for other bridge work on the same node. */
class ProxmoxServiceBridgeLockTest {
    private final ExecutorService threads = Executors.newFixedThreadPool(3);
    private MockRestServiceServer nodes;
    private ProxmoxService proxmox;
    private RemoteServer pveA;
    private RemoteServer pveB;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        nodes = MockRestServiceServer.bindTo(restTemplate).ignoreExpectOrder(true).build();
        AESUtil aes = mock(AESUtil.class);
        when(aes.decrypt("encrypted")).thenReturn("amaterasu@pve!labs=secret");
        proxmox = new ProxmoxService(aes, restTemplate);
        pveA = server("lock-a", "10.0.0.201");
        pveB = server("lock-b", "10.0.0.202");
    }

    @AfterEach
    void tearDown() {
        threads.shutdownNow();
    }

    private static RemoteServer server(String id, String ip) {
        RemoteServer server = RemoteServer.builder().name(id).ipAddress(ip).nodeName("pve")
                .serverType(ServerType.PROXMOX).apiToken("encrypted").build();
        server.setId(id);
        return server;
    }

    /** A teardown with no VMs left goes straight to its bridges: one network read, stopped by a pending edit. */
    private void expectNetwork(RemoteServer server) {
        nodes.expect(requestTo("https://" + server.getIpAddress() + ":8006/api2/json/nodes/pve/network"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(network(diff(changedVmbr0Address()), "abr0"), MediaType.APPLICATION_JSON));
    }

    private Future<LabActionResult> teardown(RemoteServer server) {
        LabTracker tracker = ProxmoxServiceTeardownTest.tracker(server);
        tracker.setVms(new ArrayList<>());
        return threads.submit(() -> proxmox.teardownProxmoxLab(tracker, server));
    }

    @Test
    void sameServerWaitsAndOtherServerDoesNot() throws Exception {
        assertThat(ProxmoxService.bridgeLock(pveA)).isSameAs(ProxmoxService.bridgeLock(server("lock-a", "10.9.9.9")))
                .isNotSameAs(ProxmoxService.bridgeLock(pveB));

        expectNetwork(pveA);
        expectNetwork(pveB);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // Bridge work in progress on pveA
        threads.submit(() -> {
            synchronized (ProxmoxService.bridgeLock(pveA)) {
                held.countDown();
                release.await();
            }
            return null;
        });
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();

        LabActionResult onB = teardown(pveB).get(5, TimeUnit.SECONDS);
        assertThat(onB.getOutput()).contains("unapplied network changes");

        Future<LabActionResult> onA = teardown(pveA);
        assertThatThrownBy(() -> onA.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

        release.countDown();
        assertThat(onA.get(5, TimeUnit.SECONDS).getOutput()).contains("unapplied network changes");
        nodes.verify();
    }
}
