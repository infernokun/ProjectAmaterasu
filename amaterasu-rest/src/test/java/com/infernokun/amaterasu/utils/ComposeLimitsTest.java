package com.infernokun.amaterasu.utils;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A Compose copy held to its lab's per-copy spec. */
class ComposeLimitsTest {
    private static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                mem_limit: 512m
                cpus: 0.5
              db:
                image: postgres:17
                deploy:
                  resources:
                    limits:
                      memory: 1g
              worker:
                image: worker:1
                scale: 2
              bastion:
                image: amaterasu-labs/bastion:1.0
            """;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> service(String compose, String name) {
        Map<String, Object> data = new Yaml().load(compose);
        return (Map<String, Object>) ((Map<String, Object>) data.get("services")).get(name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deployLimits(Map<String, Object> service) {
        return (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) service.get("deploy")).get("resources")).get("limits");
    }

    @Test
    void servicesWithoutLimitsShareWhatTheSpecLeavesPerContainer() {
        // 4 GB less 1.5 GB of explicit limits over 3 unlimited containers; 2 cores less 0.5 over 4 containers
        String limited = ComposeLimits.fit(COMPOSE, 4.0, 2.0);
        assertThat(service(limited, "worker")).containsEntry("mem_limit", "853m").containsEntry("cpus", 0.37);
        assertThat(service(limited, "bastion")).containsEntry("mem_limit", "853m").containsEntry("cpus", 0.37);
        // Explicit limits are kept; a service with deploy limits gets the rest there, where Compose wants it
        assertThat(service(limited, "web")).containsEntry("mem_limit", "512m").containsEntry("cpus", 0.5);
        assertThat(service(limited, "db")).doesNotContainKeys("mem_limit", "cpus");
        assertThat(deployLimits(service(limited, "db"))).containsEntry("memory", "1g").containsEntry("cpus", 0.37);
        // The copy's total stays within the spec
        ComposeFacts.Memory memory = ComposeFacts.memory(limited, 0);
        assertThat(memory.unlimited()).isEmpty();
        assertThat(memory.totalBytes()).isLessThanOrEqualTo(4L * 1024 * 1024 * 1024);
        ComposeFacts.Cpus cpus = ComposeFacts.cpus(limited, 0);
        assertThat(cpus.unlimited()).isEmpty();
        assertThat(cpus.total()).isLessThanOrEqualTo(2.0);
    }

    @Test
    void aShareNeverGoesBelowTheFloorOrAboveTheAgentsMaximum() {
        String tight = ComposeLimits.fit(COMPOSE, 1.0, 0.5);
        assertThat(service(tight, "bastion")).containsEntry("mem_limit", "64m").containsEntry("cpus", 0.1);
        String roomy = ComposeLimits.fit("services:\n  box:\n    image: x\n", 64.0, 32.0);
        assertThat(service(roomy, "box")).containsEntry("mem_limit", "4096m").containsEntry("cpus", 4.0);
    }

    @Test
    void onlyTheFiguresTheSpecSetsAreFilledIn() {
        String memoryOnly = ComposeLimits.fit(COMPOSE, 4.0, null);
        assertThat(service(memoryOnly, "bastion")).containsEntry("mem_limit", "853m").doesNotContainKey("cpus");
        String cpuPeriod = ComposeLimits.fit("services:\n  box:\n    image: x\n    cpu_period: 50000\n", null, 1.5);
        assertThat(service(cpuPeriod, "box")).containsEntry("cpu_quota", 75000).doesNotContainKey("cpus");
    }

    @Test
    void withoutASpecOrAnythingToFillTheFileIsLeftAsItIs() {
        assertThat(ComposeLimits.fit(COMPOSE, null, null)).isSameAs(COMPOSE);
        String limited = "services:\n  web:\n    image: x\n    mem_limit: 1g\n    cpus: 1\n";
        assertThat(ComposeLimits.fit(limited, 2.0, 2.0)).isSameAs(limited);
        assertThat(ComposeLimits.fit("not: [yaml", 2.0, 2.0)).isEqualTo("not: [yaml");
        assertThat(ComposeLimits.fit(null, 2.0, 2.0)).isNull();
    }
}
