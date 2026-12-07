package com.infernokun.amaterasu.services.alt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The web app's Proxmox setup guide serves create-user.sh. Its roles must grant, at each ACL path,
 * exactly the privileges the server check asks for.
 */
class ProxmoxSetupGuideTest {

    private static final Path SCRIPT = Path.of("..", "amaterasu-web", "src", "assets", "server-setup", "proxmox", "create-user.sh");
    private static final Pattern ROLE = Pattern.compile("pveum role add (\\S+) --privs \"([^\"]+)\"");
    private static final Pattern ACL = Pattern.compile("pveum acl modify \"?([^\"\\s]+)\"? --users \\S+ --roles (\\S+)");

    @Test
    void theGuidesRolesGrantExactlyThePrivilegesTheCheckNeeds() throws IOException {
        String script = Files.readString(SCRIPT);
        Map<String, Set<String>> roles = new HashMap<>();
        for (Matcher m = ROLE.matcher(script); m.find(); ) {
            roles.put(m.group(1), new LinkedHashSet<>(Arrays.asList(m.group(2).trim().split("\\s+"))));
        }
        Map<String, Set<String>> granted = new LinkedHashMap<>();
        for (Matcher m = ACL.matcher(script); m.find(); ) {
            String path = m.group(1).replace("$NODE", "pve-test");
            granted.computeIfAbsent(path, p -> new LinkedHashSet<>()).addAll(roles.getOrDefault(m.group(2), Set.of()));
        }

        Map<String, Set<String>> needed = new LinkedHashMap<>();
        for (Map<String, List<String>> part : List.of(ProxmoxService.readPrivileges("pve-test"), ProxmoxService.deployPrivileges("pve-test"))) {
            part.forEach((path, privileges) -> needed.computeIfAbsent(path, p -> new LinkedHashSet<>()).addAll(privileges));
        }

        assertThat(granted).isEqualTo(needed);
    }

    @Test
    void theTokenKeepsTheUsersPermissions() throws IOException {
        assertThat(Files.readString(SCRIPT)).contains("pveum user token add").contains("--privsep 0");
    }
}
