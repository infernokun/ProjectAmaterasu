package com.infernokun.amaterasu.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.LabBlueprint.Machine;
import com.infernokun.amaterasu.models.LabBlueprint.MachineFile;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a blueprint may hold, the build context per machine, the tags and the compose file written from them. */
class MachineBlueprintsTest {
    private static final String LINUX = "amaterasu-labs/base-linux:1.0";
    private static final String WEB = "amaterasu-labs/base-web:1.0";

    private static Machine box(MachineFile... files) {
        return new Machine("box", LINUX, "bastion", true, null, List.of(files));
    }

    private static Machine web(String setup, MachineFile... files) {
        return new Machine("web", WEB, "service", false, setup, List.of(files));
    }

    @Test
    void cleansPathsOwnersAndScripts() {
        List<Machine> cleaned = MachineBlueprints.clean(List.of(
                new Machine(" box ", LINUX, "Bastion", true, "  ", List.of(new MachineFile("f1", "//home//player/notes.txt", " ", ""))),
                web("#!/bin/sh\r\nchmod 600 /var/www/html/.env\r\n", new MachineFile("f2", "/var/www/html/index.php", "www-data", "0640"))),
                Set.of("f1", "f2"));

        Machine box = cleaned.get(0);
        assertThat(box.name()).isEqualTo("box");
        assertThat(box.role()).isEqualTo("bastion");
        assertThat(box.setup()).isNull();
        assertThat(box.files()).containsExactly(new MachineFile("f1", "/home/player/notes.txt", null, null));
        assertThat(cleaned.get(1).setup()).isEqualTo("#!/bin/sh\nchmod 600 /var/www/html/.env\n");
    }

    @Test
    void needsExactlyOneMachinePlayersSshInto() {
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(web(null)), Set.of()))
                .hasMessageContaining("Add a Linux box");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(),
                new Machine("box2", LINUX, "bastion", true, null, List.of())), Set.of()))
                .hasMessageContaining("Only one machine");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(), Set.of())).hasMessageContaining("at least one machine");
    }

    @Test
    void refusesBadNamesAndTooManyMachines() {
        for (String name : List.of("Box", "1box", "box_1", "", "a".repeat(32))) {
            assertThatThrownBy(() -> MachineBlueprints.clean(List.of(new Machine(name, LINUX, "bastion", true, null, List.of())), Set.of()))
                    .as(name).hasMessageContaining("is not valid");
        }
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(), web(null), web(null)), Set.of()))
                .hasMessageContaining("Two machines are named web");
        List<Machine> seven = new java.util.ArrayList<>(List.of(box()));
        for (int i = 0; i < 6; i++) {
            seven.add(new Machine("svc" + i, WEB, "service", false, null, List.of()));
        }
        assertThatThrownBy(() -> MachineBlueprints.clean(seven, Set.of())).hasMessageContaining("up to 6 machines");
    }

    @Test
    void refusesBadPathsOwnersModesAndBigScripts() {
        Set<String> ids = Set.of("f1");
        for (String path : List.of("home/player/a", "/home/../etc/shadow", "/home/./a", "/home/player/", "/home/pla\nyer/a", "/")) {
            assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(new MachineFile("f1", path, null, null))), ids))
                    .as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(new MachineFile("f1", "/a", "Root", null))), ids))
                .hasMessageContaining("not a valid user name");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(new MachineFile("f1", "/a", null, "0844"))), ids))
                .hasMessageContaining("octal mode");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(new MachineFile("f1", "/a", null, "64"))), ids))
                .hasMessageContaining("octal mode");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(new MachineFile("gone", "/a", null, null))), ids))
                .hasMessageContaining("no longer uploaded");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(new MachineFile("f1", "/a", null, null),
                new MachineFile("f1", "//a", null, null))), ids)).hasMessageContaining("two files at /a");
        assertThatThrownBy(() -> MachineBlueprints.clean(List.of(box(), web("x".repeat(64 * 1024 + 1))), ids))
                .hasMessageContaining("over 64 KB");
        assertThat(MachineBlueprints.clean(List.of(box(new MachineFile("f1", "/usr/local/bin/backup", "root", "4755"))), ids))
                .isNotEmpty();
    }

    @Test
    void tagsNameTheEnvironmentMachineAndVersion() {
        assertThat(MachineBlueprints.tag("3F2a-91bc-44d0-9e1f-77aa00bb11cc", "web", 3))
                .isEqualTo("amaterasu-built/3f2a91bc44d09e1f-web:3");
        assertThat(MachineBlueprints.tag("---", "box", 1)).isEqualTo("amaterasu-built/lab-box:1");
    }

    @Test
    void theComposeFileHasOneServicePerMachineOnAnInternalNetwork() {
        Map<String, String> images = new LinkedHashMap<>();
        images.put("box", "amaterasu-built/abc-box:3");
        images.put("web", "amaterasu-built/abc-web:3");
        String yml = MachineBlueprints.compose(List.of(box(), web(null)), images);

        assertThat(yml).contains("""
                services:
                  box:
                    image: amaterasu-built/abc-box:3
                    hostname: box
                    labels:
                      amaterasu.bastion: "true"
                      amaterasu.accounts: "true"
                    networks:
                      - lab
                  web:
                    image: amaterasu-built/abc-web:3
                    hostname: web
                    networks:
                      - lab
                networks:
                  lab:
                    internal: true
                """);
        Map<String, Object> parsed = new Yaml().load(yml);
        assertThat(ComposeFacts.bastionService(yml)).contains("box");
        assertThat(ComposeFacts.accountServices(yml)).containsExactly("box");
        assertThat(parsed).containsKeys("services", "networks");
        // The same machines give the same file
        assertThat(MachineBlueprints.compose(List.of(box(), web(null)), images)).isEqualTo(yml);
    }

    @Test
    void aBastionWithoutAccountsIsNotLabelledForThem() {
        String yml = MachineBlueprints.compose(List.of(new Machine("box", LINUX, "bastion", false, null, List.of())),
                Map.of("box", "amaterasu-built/abc-box:1"));
        assertThat(yml).contains("amaterasu.bastion").doesNotContain("amaterasu.accounts");
    }

    @Test
    void theBuildContextHoldsTheFilesTheScriptAndTheManifest() throws Exception {
        byte[] index = "<?php echo 'hi';".getBytes(StandardCharsets.UTF_8);
        byte[] big = new byte[1500];
        Arrays.fill(big, (byte) 'x');
        String deep = "/var/www/html/" + "a".repeat(60) + "/" + "b".repeat(60) + "/flag.txt";
        Machine machine = web("#!/bin/bash\nuseradd -m alice\n",
                new MachineFile("f1", "/var/www/html/index.php", "www-data", "0640"),
                new MachineFile("f2", deep, null, null));
        Map<String, byte[]> files = Map.of("f1", index, "f2", big);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MachineBlueprints.writeContext(machine, new MachineBlueprints.FileSource() {
            @Override
            public long size(String fileId) {
                return files.get(fileId).length;
            }

            @Override
            public void copy(String fileId, OutputStream sink) throws IOException {
                sink.write(files.get(fileId));
            }
        }, out);

        Map<String, Entry> entries = read(out.toByteArray());
        assertThat(entries.keySet()).containsExactly("root/var/www/html/index.php", "root" + deep, "setup.sh",
                "amaterasu-build.json");
        assertThat(entries.get("root/var/www/html/index.php").content()).isEqualTo(index);
        assertThat(entries.get("root/var/www/html/index.php").mode()).isEqualTo(0640);
        assertThat(entries.get("root" + deep).content()).isEqualTo(big);
        assertThat(entries.get("setup.sh").mode()).isEqualTo(0755);
        assertThat(new String(entries.get("setup.sh").content(), StandardCharsets.UTF_8)).startsWith("#!/bin/bash\n");
        assertThat(entries.values()).allMatch(entry -> entry.type() == '0');

        JsonNode manifest = new ObjectMapper().readTree(entries.get("amaterasu-build.json").content());
        assertThat(manifest.path("files")).hasSize(2);
        assertThat(manifest.path("files").get(0).path("path").asText()).isEqualTo("/var/www/html/index.php");
        assertThat(manifest.path("files").get(0).path("owner").asText()).isEqualTo("www-data");
        assertThat(manifest.path("files").get(0).path("mode").asText()).isEqualTo("0640");
        assertThat(manifest.path("files").get(1).path("owner").asText()).isEqualTo("root");
        assertThat(manifest.path("files").get(1).path("mode").asText()).isEqualTo("0644");
    }

    @Test
    void noScriptMeansNoSetupEntry() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MachineBlueprints.writeContext(box(), new MachineBlueprints.FileSource() {
            @Override
            public long size(String fileId) {
                return 0;
            }

            @Override
            public void copy(String fileId, OutputStream sink) {
            }
        }, out);
        assertThat(read(out.toByteArray()).keySet()).containsExactly("amaterasu-build.json");
        assertThat(out.size() % 512).isZero();
    }

    record Entry(int mode, char type, byte[] content) {
    }

    /** A minimal tar reader: ustar headers, PAX paths, checksums. */
    static Map<String, Entry> read(byte[] tar) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        String paxPath = null;
        int at = 0;
        while (at + 512 <= tar.length) {
            byte[] header = Arrays.copyOfRange(tar, at, at + 512);
            if (Arrays.equals(header, new byte[512])) {
                break;
            }
            long sum = 0;
            for (int i = 0; i < 512; i++) {
                sum += i >= 148 && i < 156 ? ' ' : header[i] & 0xff;
            }
            assertThat(octal(header, 148, 8)).as("checksum").isEqualTo(sum);
            assertThat(new String(header, 257, 5, StandardCharsets.US_ASCII)).isEqualTo("ustar");
            String name = cString(header, 0, 100);
            int mode = (int) octal(header, 100, 8);
            long size = octal(header, 124, 12);
            char type = (char) header[156];
            byte[] content = Arrays.copyOfRange(tar, at + 512, at + 512 + (int) size);
            at += 512 + (int) ((size + 511) / 512 * 512);
            if (type == 'x') {
                String record = new String(content, StandardCharsets.UTF_8);
                int length = Integer.parseInt(record.substring(0, record.indexOf(' ')));
                assertThat(length).isEqualTo(content.length);
                paxPath = record.substring(record.indexOf("path=") + 5, record.length() - 1);
                continue;
            }
            entries.put(paxPath != null ? paxPath : name, new Entry(mode, type, content));
            paxPath = null;
        }
        return entries;
    }

    private static String cString(byte[] bytes, int offset, int length) {
        int end = offset;
        while (end < offset + length && bytes[end] != 0) {
            end++;
        }
        return new String(bytes, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] bytes, int offset, int length) {
        String text = cString(bytes, offset, length).trim();
        return text.isEmpty() ? 0 : Long.parseLong(text, 8);
    }
}
