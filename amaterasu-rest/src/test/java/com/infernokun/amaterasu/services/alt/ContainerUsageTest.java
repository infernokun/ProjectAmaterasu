package com.infernokun.amaterasu.services.alt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView.Container;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Containers read from the agent's answers and from docker over SSH. */
class ContainerUsageTest {
    private static final long MIB = 1L << 20;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void sizesInDockersUnits() {
        assertThat(ContainerUsage.size("64MiB")).isEqualTo(64 * MIB);
        assertThat(ContainerUsage.size("1.2kB")).isEqualTo(1200);
        assertThat(ContainerUsage.size("0B")).isZero();
        assertThat(ContainerUsage.size(" 1.5GiB ")).isEqualTo(3L << 29);
        assertThat(ContainerUsage.size("--")).isNull();
        assertThat(ContainerUsage.percent("150.25%")).isEqualTo(150.25);
        assertThat(ContainerUsage.percent("--")).isNull();
    }

    @Test
    void agentEntriesInCores() throws Exception {
        Container c = ContainerUsage.fromAgent(mapper.readTree("""
                {"id": "9d2e", "name": "t1-web-1", "project": "t1", "service": "web", "managed": true, "tracker": "t1",
                 "image": "nginx:1", "state": "running", "health": "healthy", "startedAt": "2026-12-07T19:00:01Z",
                 "ipAddresses": ["10.200.3.2"], "networks": ["t1_default"],
                 "limits": {"memory": 536870912, "memorySwap": 536870912, "pids": 256, "cpus": 1.0},
                 "usage": {"cpuPercent": 150.0, "memoryBytes": 67108864, "memoryLimitBytes": 536870912,
                           "netRxBytes": 1200, "netTxBytes": 3000000}}"""));
        assertThat(c.cpuCores()).isEqualTo(1.5);
        assertThat(c.cpuLimitCores()).isEqualTo(1.0);
        assertThat(c.memoryBytes()).isEqualTo(64 * MIB);
        assertThat(c.memoryLimitBytes()).isEqualTo(512 * MIB);
        assertThat(c.tracker()).isEqualTo("t1");
        assertThat(c.managed()).isTrue();
        assertThat(c.ipAddresses()).containsExactly("10.200.3.2");

        Container stopped = ContainerUsage.fromAgent(mapper.readTree("""
                {"id": "1", "name": "x", "project": "monitoring", "managed": false, "state": "exited",
                 "limits": {"memory": null, "cpus": null}, "usage": null}"""));
        assertThat(stopped.tracker()).isNull();
        assertThat(stopped.cpuCores()).isNull();
        assertThat(stopped.memoryLimitBytes()).isNull();
    }

    @Test
    void anOlderAgentsStatusHasNoUsage() throws Exception {
        Container c = ContainerUsage.fromStatus(mapper.readTree("""
                {"name": "t1-web-1", "id": "9d2e", "state": "running", "service": "web", "image": "nginx:1",
                 "ipAddresses": [], "health": null, "limits": {"memory": 536870912, "cpus": 1.0}}"""), "t1");
        assertThat(c.tracker()).isEqualTo("t1");
        assertThat(c.cpuCores()).isNull();
        assertThat(c.memoryLimitBytes()).isEqualTo(512 * MIB);
    }

    @Test
    void sshReadsInspectAndStats() {
        String inspect = """
                [{"Id": "aaa", "Name": "/t1-web-1", "State": {"Status": "running", "StartedAt": "2026-12-11T10:00:00Z",
                   "Health": {"Status": "healthy"}},
                  "Config": {"Image": "nginx:1", "Labels": {"com.docker.compose.project": "t1", "com.docker.compose.service": "web"}},
                  "HostConfig": {"Memory": 536870912, "NanoCpus": 500000000},
                  "NetworkSettings": {"Networks": {"t1_default": {"IPAddress": "172.18.0.2"}}}},
                 {"Id": "bbb", "Name": "/t1-db-1", "State": {"Status": "exited"},
                  "Config": {"Image": "postgres:17", "Labels": {"com.docker.compose.project": "t1"}},
                  "HostConfig": {"Memory": 0, "CpuQuota": 200000, "CpuPeriod": 100000}, "NetworkSettings": {"Networks": {}}},
                 {"Id": "ccc", "Name": "/registry", "State": {"Status": "running"}, "Config": {"Image": "registry:2", "Labels": {}},
                  "HostConfig": {}, "NetworkSettings": {}}]""";
        String stats = """
                {"ID":"aaa","CPUPerc":"25.00%","MemUsage":"64MiB / 512MiB","NetIO":"1.2kB / 3MB","PIDs":"3"}
                WARNING: something
                {"ID":"ccc","CPUPerc":"1.00%","MemUsage":"10MiB / 15.6GiB","NetIO":"0B / 0B","PIDs":"1"}
                """;
        List<Container> containers = ContainerUsage.fromDocker(inspect, stats);
        assertThat(containers).hasSize(3);
        Container web = containers.get(0);
        assertThat(web.tracker()).isEqualTo("t1");
        assertThat(web.name()).isEqualTo("t1-web-1");
        assertThat(web.health()).isEqualTo("healthy");
        assertThat(web.cpuCores()).isEqualTo(0.25);
        assertThat(web.cpuLimitCores()).isEqualTo(0.5);
        assertThat(web.memoryBytes()).isEqualTo(64 * MIB);
        assertThat(web.memoryLimitBytes()).isEqualTo(512 * MIB);
        assertThat(web.netRxBytes()).isEqualTo(1200);
        assertThat(web.ipAddresses()).containsExactly("172.18.0.2");
        Container db = containers.get(1);
        assertThat(db.cpuCores()).isNull();
        assertThat(db.cpuLimitCores()).isEqualTo(2.0);
        assertThat(db.memoryLimitBytes()).isNull();
        Container registry = containers.get(2);
        assertThat(registry.tracker()).isNull();
        assertThat(registry.managed()).isFalse();
        assertThat(registry.memoryLimitBytes()).isNull();
        assertThat(ContainerUsage.fromDocker("", "")).isEmpty();
    }
}
