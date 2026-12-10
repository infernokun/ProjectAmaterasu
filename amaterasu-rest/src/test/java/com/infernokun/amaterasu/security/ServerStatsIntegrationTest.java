package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.components.ServerStatsCleanup;
import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.RemoteServerStatsRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.SecurityOnionClient;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.alt.RemoteCommandService;
import com.infernokun.amaterasu.services.cron.RemoteStatsService;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerStatsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A server has one stats row, whoever checks it, and a stray second row cannot break the servers list. */
@SpringBootTest
@AutoConfigureMockMvc
class ServerStatsIntegrationTest extends IntegrationSupport {
    @Autowired RemoteServerService remoteServerService;
    @Autowired RemoteServerStatsService remoteServerStatsService;
    @Autowired RemoteCommandService remoteCommandService;
    @Autowired AmaterasuConfig amaterasuConfig;
    @Autowired ServerStatsCleanup cleanup;
    @Autowired JdbcTemplate jdbc;

    private int rows(RemoteServer server) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM remote_server_stats WHERE remote_server_id = ?",
                Integer.class, server.getId());
    }

    /** A stats checker with its own lock, as in another application context or instance. */
    private RemoteStatsService checker(RemoteServerStatsRepository repository, ProxmoxService proxmox,
                                       AgentDockerClient agent) {
        return new RemoteStatsService(remoteServerService, remoteServerStatsService, remoteCommandService, repository,
                objectMapper, amaterasuConfig, proxmox, agent, org.mockito.Mockito.mock(SecurityOnionClient.class));
    }

    private static RemoteServerStats reported(org.mockito.invocation.InvocationOnMock call) {
        return RemoteServerStats.builder().hostname("host").status(LabStatus.ACTIVE).totalRam(32f).availableRam(30f).build();
    }

    @Test
    void twoCheckersFindingNoRowForANewProxmoxServerLeaveOneRow() throws Exception {
        twoCheckersRace(server(ServerType.PROXMOX, false));
    }

    @Test
    void twoCheckersFindingNoRowForANewAgentHostLeaveOneRow() throws Exception {
        RemoteServer server = server(ServerType.DOCKER_HOST, false);
        server.setDockerConnection(DockerConnection.AGENT);
        twoCheckersRace(remoteServerRepository.save(server));
    }

    private void twoCheckersRace(RemoteServer server) throws Exception {
        ProxmoxService proxmox = mock(ProxmoxService.class);
        when(proxmox.nodeStats(any())).thenAnswer(ServerStatsIntegrationTest::reported);
        AgentDockerClient agent = mock(AgentDockerClient.class);
        when(agent.nodeStats(any())).thenAnswer(ServerStatsIntegrationTest::reported);
        // Both look before either saves, as when two schedulers fire on the same minute
        CyclicBarrier bothLooked = new CyclicBarrier(2);
        AtomicInteger lookups = new AtomicInteger();
        RemoteServerStatsRepository racing = (RemoteServerStatsRepository) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{RemoteServerStatsRepository.class}, (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(remoteServerStatsRepository, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("findByRemoteServerId") && lookups.incrementAndGet() <= 2) {
                        bothLooked.await(10, TimeUnit.SECONDS);
                    }
                    return result;
                });
        RemoteStatsService a = checker(racing, proxmox, agent);
        RemoteStatsService b = checker(racing, proxmox, agent);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> runs = List.of(pool.submit(() -> a.refresh(server)), pool.submit(() -> b.refresh(server)));
            for (Future<?> run : runs) {
                run.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(rows(server)).isEqualTo(1);
        RemoteServerStats stats = remoteServerStatsRepository.findByRemoteServerId(server.getId()).orElseThrow();
        assertThat(stats.getStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(stats.getTotalRam()).isEqualTo(32f);
        // The database refuses a second row outright
        RemoteServerStats second = new RemoteServerStats();
        second.setRemoteServer(server);
        assertThatThrownBy(() -> remoteServerStatsRepository.save(second))
                .isInstanceOf(DataIntegrityViolationException.class);
        call(get("/api/remote-server"), admin()).andExpect(status().isOk());
    }

    @Test
    void aDuplicateRowStillListsTheNewestAndIsRemovedAtStartup() throws Exception {
        RemoteServer server = server(ServerType.DOCKER_HOST, true);
        // H2 keeps the unique index while the foreign key uses it, so both go for the test
        String foreignKey = jdbc.queryForObject("SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS"
                + " WHERE TABLE_NAME = 'REMOTE_SERVER_STATS' AND CONSTRAINT_TYPE = 'FOREIGN KEY'", String.class);
        jdbc.execute("ALTER TABLE remote_server_stats DROP CONSTRAINT " + foreignKey);
        jdbc.execute("ALTER TABLE remote_server_stats DROP CONSTRAINT uk_remote_server_stats_server");
        try {
            RemoteServerStats older = new RemoteServerStats();
            older.setRemoteServer(server);
            older.setStatus(LabStatus.OFFLINE);
            older.setUpdatedAt(LocalDateTime.now().minusHours(1));
            remoteServerStatsRepository.save(older);
            assertThat(rows(server)).isEqualTo(2);

            JsonNode servers = data(call(get("/api/remote-server"), admin()).andExpect(status().isOk()).andReturn());
            JsonNode listed = null;
            for (JsonNode each : servers) {
                if (each.get("id").asText().equals(server.getId())) {
                    listed = each;
                }
            }
            assertThat(listed).isNotNull();
            assertThat(listed.get("remoteServerStats").get("status").asText()).isEqualTo("ACTIVE");
            assertThat(remoteServerStatsRepository.findByRemoteServerId(server.getId()).orElseThrow().getStatus())
                    .isEqualTo(LabStatus.ACTIVE);

            assertThat(cleanup.removeDuplicateStats()).isEqualTo(1);
            assertThat(rows(server)).isEqualTo(1);
            assertThat(remoteServerStatsRepository.findByRemoteServerId(server.getId()).orElseThrow().getStatus())
                    .isEqualTo(LabStatus.ACTIVE);
        } finally {
            cleanup.removeDuplicateStats();
            jdbc.execute("ALTER TABLE remote_server_stats ADD CONSTRAINT uk_remote_server_stats_server"
                    + " UNIQUE (remote_server_id)");
            jdbc.execute("ALTER TABLE remote_server_stats ADD CONSTRAINT " + foreignKey
                    + " FOREIGN KEY (remote_server_id) REFERENCES remote_server (id)");
        }
    }

    @Test
    void deletingAServerRemovesItsStats() throws Exception {
        RemoteServer server = server(ServerType.DOCKER_HOST, true);
        assertThat(rows(server)).isEqualTo(1);
        call(delete("/api/remote-server/" + server.getId()), admin()).andExpect(status().isOk());
        assertThat(rows(server)).isZero();
        assertThat(remoteServerRepository.findById(server.getId())).isEmpty();
    }
}
