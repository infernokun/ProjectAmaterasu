package com.infernokun.amaterasu.utils;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ComposeFactsTest {
    private static final long MB = 1024L * 1024;

    @Test
    void findsTheBastionByMapOrListLabel() {
        assertThat(ComposeFacts.bastionService("services:\n  a:\n    image: x\n  entry:\n    image: y\n    labels:\n"
                + "      amaterasu.bastion: \"true\"\n")).contains("entry");
        assertThat(ComposeFacts.bastionService("services:\n  entry:\n    image: y\n    labels: [\"amaterasu.bastion=TRUE\"]\n"))
                .contains("entry");
        assertThat(ComposeFacts.bastionService("services:\n  a:\n    labels: {amaterasu.bastion: \"false\"}\n")).isEmpty();
        assertThat(ComposeFacts.bastionService("not: [yaml")).isEmpty();
        assertThat(ComposeFacts.bastionService(null)).isEmpty();
    }

    @Test
    void theLoginIsTheAuthorsAmaterasuUserOrPlayer() {
        String labelled = "services:\n  entry:\n    image: y\n    labels: {amaterasu.bastion: \"true\"}\n";
        assertThat(ComposeFacts.bastionUser(labelled)).isEqualTo("player");
        assertThat(ComposeFacts.bastionUser(labelled + "    environment: {AMATERASU_USER: analyst}\n")).isEqualTo("analyst");
        assertThat(ComposeFacts.bastionUser(labelled + "    environment: [\"AMATERASU_USER=ops.1\"]\n")).isEqualTo("ops.1");
        assertThat(ComposeFacts.bastionUser(labelled + "    environment: {AMATERASU_USER: \"-x; rm\"}\n")).isEqualTo("player");
        assertThat(ComposeFacts.validUser("player")).isTrue();
        assertThat(ComposeFacts.validUser("-oops")).isFalse();
        assertThat(ComposeFacts.validUser("a b")).isFalse();
    }

    @Test
    void memorySumsLimitsAndCountsTheDefaultForTheRest() {
        String compose = """
                services:
                  web:
                    image: x
                    mem_limit: 512m
                  db:
                    image: y
                    deploy:
                      resources:
                        limits:
                          memory: 1g
                  worker:
                    image: z
                    scale: 2
                    mem_limit: 128MB
                  bastion:
                    image: b
                """;
        ComposeFacts.Memory memory = ComposeFacts.memory(compose, 256 * MB);
        assertThat(memory.perService()).containsEntry("web", 512 * MB).containsEntry("db", 1024 * MB)
                .containsEntry("worker", 256 * MB).containsEntry("bastion", 256 * MB);
        assertThat(memory.unlimited()).containsExactly("bastion");
        assertThat(memory.totalBytes()).isEqualTo((512 + 1024 + 256 + 256) * MB);
    }

    @Test
    void byteValuesFollowCompose() {
        assertThat(ComposeFacts.bytes(1048576)).isEqualTo(MB);
        assertThat(ComposeFacts.bytes("1.5g")).isEqualTo(1536 * MB);
        assertThat(ComposeFacts.bytes("300M")).isEqualTo(300 * MB);
        assertThat(ComposeFacts.bytes("64kb")).isEqualTo(64 * 1024L);
        assertThat(ComposeFacts.bytes("2048")).isEqualTo(2048L);
        assertThat(ComposeFacts.bytes("lots")).isNull();
    }
}
