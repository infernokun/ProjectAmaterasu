package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Container;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.DockerService;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.lab.ResourceUsageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Staff see what lab copies use: per copy for a lab, per lab and unowned for a server. */
@SpringBootTest
@AutoConfigureMockMvc
class ResourceUsageIntegrationTest extends IntegrationSupport {
    private static final long MIB = 1L << 20;
    private static final long GIB = 1L << 30;

    @MockitoBean AgentDockerClient agent;
    @MockitoBean ProxmoxService proxmox;
    @MockitoBean DockerService ssh;
    @Autowired ResourceUsageService resourceUsage;

    private User facilitator;
    private RemoteServer dock;
    private RemoteServer pve;
    private Lab webLab;
    private Lab vmLab;

    @BeforeEach
    void setUp() {
        facilitator = user(Role.FACILITATOR, null);
        dock = server(ServerType.DOCKER_HOST, true);
        dock.setDockerConnection(DockerConnection.AGENT);
        dock = remoteServerRepository.save(dock);
        pve = server(ServerType.PROXMOX, true);
        webLab = lab(LabType.DOCKER_COMPOSE, true);
        vmLab = lab(LabType.VIRTUAL_MACHINE, true);
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(resourceUsage, "timeout", Duration.ofSeconds(10));
    }

    private Room room(EnvironmentMode mode, Lab environment) {
        return roomRepository.save(Room.builder().name(unique("lab")).environment(environment).environmentMode(mode)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private LabTracker copy(Lab lab, Team team, LabStatus status, RemoteServer on) {
        LabTracker tracker = tracker(lab, team, status, on);
        tracker.setServices(new ArrayList<>(List.of(new DockerServiceInfo("stored-web", "running", "web", "nginx:1",
                new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), null))));
        return labTrackerRepository.save(tracker);
    }

    private static Container container(String id, String service, String tracker, boolean managed, String state,
                                       Double cpu, Long memory) {
        boolean running = "running".equals(state);
        return new Container(id, (tracker != null ? tracker : "x") + "-" + service + "-1", service, tracker != null ? tracker : "monitoring",
                tracker, managed, "nginx:1", state, null, null, List.of("10.200.0.2"), running ? cpu : null, 1.0,
                running ? memory : null, 512 * MIB, null, null);
    }

    private JsonNode labResources(Room room, String token) throws Exception {
        return data(call(get("/api/room/" + room.getId() + "/manage/resources"), token).andExpect(status().isOk()).andReturn());
    }

    private JsonNode serverResources(RemoteServer server) throws Exception {
        return data(call(get("/api/remote-server/" + server.getId() + "/resources"), admin()).andExpect(status().isOk()).andReturn());
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        return StreamSupport.stream(array.spliterator(), false).filter(node -> value.equals(node.path(field).asText()))
                .findFirst().orElseThrow(() -> new AssertionError("No " + field + " " + value + " in " + array));
    }

    private static boolean is(RemoteServer expected, RemoteServer actual) {
        return actual != null && expected.getId().equals(actual.getId());
    }

    @Test
    void eachCopyGetsItsOwnContainersAndTheLabSumsThem() throws Exception {
        Room room = room(EnvironmentMode.PER_TEAM, webLab);
        Team red = team();
        Team blue = team();
        LabTracker redCopy = copy(webLab, red, LabStatus.ACTIVE, dock);
        LabTracker blueCopy = copy(webLab, blue, LabStatus.PAUSED, dock);
        User solo = user(Role.MEMBER, null);
        LabTracker soloCopy = labTrackerRepository.save(LabTracker.builder().labStarted(webLab).ownerUserId(solo.getId())
                .labStatus(LabStatus.ACTIVE).remoteServer(dock).build());
        when(agent.containerStats(argThat(server -> is(dock, server)))).thenReturn(List.of(
                container("c1", "web", redCopy.getId(), true, "running", 0.25, 64 * MIB),
                container("c2", "db", redCopy.getId(), true, "running", 0.5, 128 * MIB),
                container("c3", "web", blueCopy.getId(), true, "exited", null, null),
                container("c4", "web", soloCopy.getId(), true, "running", 0.25, 32 * MIB),
                container("c5", "grafana", null, false, "running", 1.0, GIB)));

        JsonNode view = labResources(room, token(facilitator));

        JsonNode summary = view.get("summary");
        assertThat(summary.get("copies").asInt()).isEqualTo(3);
        assertThat(summary.get("running").asInt()).isEqualTo(2);
        assertThat(summary.get("paused").asInt()).isEqualTo(1);
        assertThat(summary.get("usage").get("containers").asInt()).isEqualTo(4);
        assertThat(summary.get("usage").get("cpuCores").asDouble()).isEqualTo(1.0);
        assertThat(summary.get("usage").get("cpuLimitCores").asDouble()).isEqualTo(4.0);
        assertThat(summary.get("usage").get("memoryBytes").asLong()).isEqualTo(224 * MIB);
        assertThat(summary.get("usage").get("memoryLimitBytes").asLong()).isEqualTo(4 * 512 * MIB);

        JsonNode redView = find(view.get("copies"), "trackerId", redCopy.getId());
        assertThat(redView.get("label").asText()).isEqualTo(red.getName());
        assertThat(redView.get("kind").asText()).isEqualTo("team");
        assertThat(redView.get("server").asText()).isEqualTo(dock.getName());
        assertThat(redView.get("containers")).hasSize(2);
        assertThat(redView.get("usage").get("memoryBytes").asLong()).isEqualTo(192 * MIB);
        assertThat(redView.get("note").isNull()).isTrue();
        JsonNode blueView = find(view.get("copies"), "trackerId", blueCopy.getId());
        assertThat(blueView.get("status").asText()).isEqualTo("PAUSED");
        assertThat(blueView.get("containers").get(0).get("cpuCores").isNull()).isTrue();
        JsonNode soloView = find(view.get("copies"), "trackerId", soloCopy.getId());
        assertThat(soloView.get("label").asText()).isEqualTo(solo.getUsername());
        assertThat(soloView.get("kind").asText()).isEqualTo("player");
        assertThat(view.get("servers")).hasSize(1);
        assertThat(view.get("servers").get(0).get("reachable").asBoolean()).isTrue();
        assertThat(view.get("servers").get(0).get("usage").asBoolean()).isTrue();
    }

    @Test
    void aServerListsItsLabsAndWhatNoCopyOwns() throws Exception {
        Team red = team();
        LabTracker redCopy = copy(webLab, red, LabStatus.ACTIVE, dock);
        LabTracker stopped = copy(webLab, team(), LabStatus.STOPPED, dock);
        when(agent.containerStats(argThat(server -> is(dock, server)))).thenReturn(List.of(
                container("c1", "web", redCopy.getId(), true, "running", 0.25, 64 * MIB),
                container("c2", "web", stopped.getId(), true, "exited", null, null),
                container("c3", "web", "gone-copy", true, "running", 0.1, 16 * MIB),
                container("c5", "grafana", null, false, "running", 1.0, GIB)));

        JsonNode view = serverResources(dock);

        assertThat(view.get("serverName").asText()).isEqualTo(dock.getName());
        assertThat(view.get("othersListed").asBoolean()).isTrue();
        JsonNode lab = find(view.get("labs"), "labId", webLab.getId());
        assertThat(lab.get("copies")).hasSize(1);
        assertThat(lab.get("copies").get(0).get("trackerId").asText()).isEqualTo(redCopy.getId());
        assertThat(lab.get("usage").get("cpuCores").asDouble()).isEqualTo(0.25);
        assertThat(view.get("summary").get("copies").asInt()).isEqualTo(1);
        // Leftovers of a stopped or deleted copy and containers Amaterasu never made
        List<String> others = new ArrayList<>();
        view.get("otherContainers").forEach(node -> others.add(node.get("id").asText()));
        assertThat(others).containsExactlyInAnyOrder("c2", "c3", "c5");
        assertThat(view.get("host").get("cpus").asInt()).isZero();
    }

    @Test
    void vmsComeFromTheNodeListAndTemplatesStandApart() throws Exception {
        Room room = room(EnvironmentMode.SHARED, vmLab);
        LabTracker shared = labTrackerRepository.save(LabTracker.builder().labStarted(vmLab).roomId(room.getId())
                .labStatus(LabStatus.ACTIVE).remoteServer(pve)
                .vms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(150).name("bastion").status("running").build(),
                        ProxmoxVM.builder().vmid(151).name("target").status("running").build()))).build());
        when(proxmox.getVMs(argThat(server -> is(pve, server)))).thenReturn(List.of(
                ProxmoxVM.builder().vmid(150).name("bastion").status("running").cpu(0.5).cpus(2).mem(GIB).maxmem(2 * GIB)
                        .uptime(600).build(),
                ProxmoxVM.builder().vmid(151).name("target").status("stopped").cpus(1).maxmem(GIB).build(),
                ProxmoxVM.builder().vmid(9003).name("tpl-bastion").status("stopped").template(true).cpus(1).maxmem(GIB).build(),
                ProxmoxVM.builder().vmid(300).name("someones-vm").status("running").cpu(0.1).cpus(4).mem(GIB).maxmem(4 * GIB)
                        .build()));

        JsonNode copy = labResources(room, token(facilitator)).get("copies").get(0);
        assertThat(copy.get("trackerId").asText()).isEqualTo(shared.getId());
        assertThat(copy.get("kind").asText()).isEqualTo("shared");
        assertThat(copy.get("vms")).hasSize(2);
        JsonNode bastion = find(copy.get("vms"), "vmid", "150");
        assertThat(bastion.get("cpuCores").asDouble()).isEqualTo(1.0);
        assertThat(bastion.get("cpuLimitCores").asDouble()).isEqualTo(2.0);
        assertThat(bastion.get("node").asText()).isEqualTo("pve");
        assertThat(bastion.get("uptimeSeconds").asLong()).isEqualTo(600);
        assertThat(find(copy.get("vms"), "vmid", "151").get("memoryBytes").isNull()).isTrue();
        assertThat(copy.get("usage").get("memoryLimitBytes").asLong()).isEqualTo(3 * GIB);

        JsonNode view = serverResources(pve);
        assertThat(view.get("labs").get(0).get("copies").get(0).get("label").asText()).isEqualTo("Shared copy · " + room.getName());
        assertThat(view.get("otherVms")).hasSize(1);
        assertThat(view.get("otherVms").get(0).get("vmid").asInt()).isEqualTo(300);
        assertThat(view.get("templates")).hasSize(1);
        assertThat(view.get("templates").get(0).get("template").asBoolean()).isTrue();
    }

    @Test
    void anOlderAgentShowsStateAndLimitsWithoutUsage() throws Exception {
        Room room = room(EnvironmentMode.PER_TEAM, webLab);
        LabTracker redCopy = copy(webLab, team(), LabStatus.ACTIVE, dock);
        when(agent.containerStats(any())).thenThrow(new AgentException("not_found", "Not Found", List.of()));
        when(agent.projects(argThat(server -> is(dock, server)))).thenReturn(List.of(redCopy.getId(), "broken"));
        when(agent.copyContainers(argThat(server -> is(dock, server)), argThat(redCopy.getId()::equals))).thenReturn(List.of(
                container("c1", "web", redCopy.getId(), true, "running", null, null)));
        when(agent.copyContainers(any(), argThat("broken"::equals))).thenThrow(new AgentException("timeout", "slow", List.of()));

        JsonNode view = labResources(room, token(facilitator));
        JsonNode copy = find(view.get("copies"), "trackerId", redCopy.getId());
        assertThat(copy.get("containers")).hasSize(1);
        assertThat(copy.get("containers").get(0).get("state").asText()).isEqualTo("running");
        assertThat(copy.get("containers").get(0).get("memoryLimitBytes").asLong()).isEqualTo(512 * MIB);
        assertThat(copy.get("containers").get(0).get("cpuCores").isNull()).isTrue();
        assertThat(copy.get("note").asText()).isEqualTo("Usage needs agent 0.2.0+");
        assertThat(view.get("servers").get(0).get("reachable").asBoolean()).isTrue();
        assertThat(view.get("servers").get(0).get("usage").asBoolean()).isFalse();

        JsonNode server = serverResources(dock);
        assertThat(server.get("othersListed").asBoolean()).isFalse();
        assertThat(server.get("reach").get("note").asText()).isEqualTo("Usage needs agent 0.2.0+");
    }

    @Test
    void aServerThatDoesNotAnswerDoesNotFailTheView() throws Exception {
        Room room = room(EnvironmentMode.PER_TEAM, vmLab);
        LabTracker copy = tracker(vmLab, team(), LabStatus.ACTIVE, pve);
        copy.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(150).name("bastion").status("running").cpus(2)
                .maxmem(2 * GIB).build())));
        labTrackerRepository.save(copy);
        when(proxmox.getVMs(any())).thenThrow(new ResourceAccessException("Connection refused"));

        JsonNode view = labResources(room, token(facilitator));
        JsonNode reach = view.get("servers").get(0);
        assertThat(reach.get("reachable").asBoolean()).isFalse();
        assertThat(reach.get("note").asText()).contains("Connection refused");
        JsonNode vm = find(view.get("copies"), "trackerId", copy.getId()).get("vms").get(0);
        assertThat(vm.get("status").asText()).isEqualTo("running");
        assertThat(vm.get("cpuCores").isNull()).isTrue();
        assertThat(vm.get("memoryLimitBytes").asLong()).isEqualTo(2 * GIB);
        assertThat(find(view.get("copies"), "trackerId", copy.getId()).get("note").asText()).contains("Connection refused");
    }

    @Test
    void aSlowServerIsUnreachableAndTheOthersStillShow() throws Exception {
        ReflectionTestUtils.setField(resourceUsage, "timeout", Duration.ofMillis(300));
        Room room = room(EnvironmentMode.PER_TEAM, webLab);
        LabTracker fast = copy(webLab, team(), LabStatus.ACTIVE, dock);
        RemoteServer slowHost = server(ServerType.DOCKER_HOST, true);
        slowHost.setDockerConnection(DockerConnection.AGENT);
        RemoteServer slow = remoteServerRepository.save(slowHost);
        LabTracker stuck = copy(webLab, team(), LabStatus.ACTIVE, slow);
        when(agent.containerStats(argThat(server -> is(dock, server)))).thenReturn(List.of(
                container("c1", "web", fast.getId(), true, "running", 0.25, 64 * MIB)));
        when(agent.containerStats(argThat(server -> is(slow, server)))).thenAnswer(call -> {
            Thread.sleep(3000);
            return List.of();
        });

        JsonNode view = labResources(room, token(facilitator));
        assertThat(find(view.get("servers"), "serverId", slow.getId()).get("note").asText()).contains("did not answer within");
        assertThat(find(view.get("servers"), "serverId", dock.getId()).get("reachable").asBoolean()).isTrue();
        assertThat(find(view.get("copies"), "trackerId", fast.getId()).get("usage").get("cpuCores").asDouble()).isEqualTo(0.25);
        JsonNode stuckView = find(view.get("copies"), "trackerId", stuck.getId());
        assertThat(stuckView.get("containers").get(0).get("name").asText()).isEqualTo("stored-web");
    }

    @Test
    void sshHostsReadDockerStatsAndMatchCopiesByProject() throws Exception {
        RemoteServer sshHost = server(ServerType.DOCKER_HOST, true);
        Room room = room(EnvironmentMode.PER_TEAM, webLab);
        LabTracker copy = copy(webLab, team(), LabStatus.ACTIVE, sshHost);
        when(ssh.containerStats(argThat(server -> is(sshHost, server)))).thenReturn(List.of(
                new Container("c1", copy.getId() + "-web-1", "web", copy.getId(), copy.getId(), false, "nginx:1", "running",
                        "healthy", null, List.of(), 0.5, null, 64 * MIB, null, null, null)));

        JsonNode found = find(labResources(room, token(facilitator)).get("copies"), "trackerId", copy.getId());
        assertThat(found.get("containers").get(0).get("health").asText()).isEqualTo("healthy");
        assertThat(found.get("usage").get("cpuCores").asDouble()).isEqualTo(0.5);
    }

    @Test
    void onlyStaffWhoRunTheLabAndAdminsSeeResources() throws Exception {
        Room room = room(EnvironmentMode.PER_TEAM, webLab);
        User player = user(Role.MEMBER, null);
        User otherFacilitator = user(Role.FACILITATOR, null);
        String path = "/api/room/" + room.getId() + "/manage/resources";
        call(get(path), token(player)).andExpect(status().isForbidden());
        call(get(path), token(otherFacilitator)).andExpect(status().isForbidden());
        call(get(path), token(facilitator)).andExpect(status().isOk());
        call(get(path), admin()).andExpect(status().isOk());

        String server = "/api/remote-server/" + dock.getId() + "/resources";
        when(agent.containerStats(any())).thenReturn(List.of());
        call(get(server), token(facilitator)).andExpect(status().isForbidden());
        call(get(server), token(player)).andExpect(status().isForbidden());
        call(get(server), admin()).andExpect(status().isOk());
    }
}
