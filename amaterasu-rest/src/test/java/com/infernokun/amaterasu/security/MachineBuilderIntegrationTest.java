package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.LabMachineFileRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuildResult;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuilderBase;
import com.infernokun.amaterasu.services.alt.DockerHostClient.ComposeCheck;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.Resource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Environments built from base machines: who may build them, their files, and a build that makes them ready. */
@SpringBootTest
@AutoConfigureMockMvc
class MachineBuilderIntegrationTest extends IntegrationSupport {
    private static final String LINUX = "amaterasu-labs/base-linux:1.0";
    private static final String WEB = "amaterasu-labs/base-web:1.0";

    @MockitoBean AgentDockerClient agent;
    @Autowired LabMachineFileRepository machineFiles;

    private RemoteServer host;
    private String creator;
    private String member;
    /** Each build call's tag and the bytes of its context. */
    private final List<Map.Entry<String, byte[]>> builds = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        host = server(ServerType.DOCKER_HOST, true);
        host.setDockerConnection(DockerConnection.AGENT);
        host = remoteServerRepository.save(host);
        creator = token(user(Role.CREATOR, null));
        member = token(user(Role.MEMBER, null));
        when(agent.bases(any())).thenReturn(List.of(
                new BuilderBase(LINUX, "linux", "Linux box", "Players SSH in here", "bastion", "/home/player", null, true),
                new BuilderBase(WEB, "web", "Web server", "Apache and PHP", "service", "/var/www/html", "80", false)));
        doAnswer(call -> {
            Resource context = call.getArgument(3);
            builds.add(Map.entry(call.getArgument(2), context.getContentAsByteArray()));
            return new BuildResult(call.getArgument(2), "sha256:1", 10L, List.of("built " + call.getArgument(2)));
        }).when(agent).buildImage(any(), anyString(), anyString(), any());
        when(agent.validate(any(), anyString(), any())).thenReturn(new ComposeCheck(true, List.of(), List.of(), List.of(), List.of()));
    }

    private String environment() throws Exception {
        JsonNode lab = data(send(post("/api/labs").param("remoteServerId", host.getId()),
                Map.of("name", unique("machines"), "labType", "DOCKER_COMPOSE", "capacity", 2, "machines", true), creator)
                .andExpect(status().isCreated()).andReturn());
        assertThat(lab.get("machineBuilder").asBoolean()).isTrue();
        assertThat(lab.get("ready").asBoolean()).isFalse();
        return lab.get("id").asText();
    }

    private ResultActions upload(String token, String labId, String name, byte[] bytes) throws Exception {
        return mvc.perform(multipart("/api/labs/" + labId + "/machine-files")
                .file(new MockMultipartFile("file", name, "text/plain", bytes))
                .header("Authorization", "Bearer " + token));
    }

    private static Map<String, Object> machine(String name, String base, String role, String setup, List<Map<String, Object>> files) {
        Map<String, Object> machine = new java.util.HashMap<>();
        machine.put("name", name);
        machine.put("base", base);
        machine.put("role", role);
        machine.put("setup", setup);
        machine.put("files", files);
        return machine;
    }

    @Test
    void onlyAuthorsReachTheBuilder() throws Exception {
        String labId = environment();
        call(get("/api/labs/builder/bases").param("remoteServerId", host.getId()), member).andExpect(status().isForbidden());
        call(get("/api/labs/" + labId + "/blueprint"), member).andExpect(status().isForbidden());
        send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of()), member).andExpect(status().isForbidden());
        upload(member, labId, "a.txt", new byte[]{1}).andExpect(status().isForbidden());
        call(post("/api/labs/" + labId + "/build"), member).andExpect(status().isForbidden());
        call(delete("/api/labs/" + labId + "/machine-files/x"), member).andExpect(status().isForbidden());
        call(get("/api/labs/" + labId + "/blueprint"), null).andExpect(status().isUnauthorized());

        JsonNode bases = data(call(get("/api/labs/builder/bases").param("remoteServerId", host.getId()), creator)
                .andExpect(status().isOk()).andReturn());
        assertThat(bases.get(0).get("image").asText()).isEqualTo(LINUX);
        assertThat(bases.get(0).get("files").asText()).isEqualTo("/home/player");
        verify(agent, never()).buildImage(any(), anyString(), anyString(), any());
    }

    @Test
    void aBuildWritesTheComposeFileAndMakesTheEnvironmentReady() throws Exception {
        String labId = environment();
        byte[] notes = "the backup key is in /opt\n".getBytes(StandardCharsets.UTF_8);
        String fileId = data(upload(creator, labId, "notes.txt", notes).andExpect(status().isCreated()).andReturn()).get("id").asText();

        JsonNode saved = data(send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(
                machine("box", LINUX, "bastion", "#!/bin/sh\nuseradd -m alice\n",
                        List.of(Map.of("id", fileId, "path", "/home/player/notes.txt", "owner", "player", "mode", "0600"))),
                machine("web", WEB, "service", null, List.of()))), creator).andExpect(status().isOk()).andReturn());
        assertThat(saved.get("version").asInt()).isEqualTo(1);
        assertThat(saved.get("changedSinceBuild").asBoolean()).isTrue();
        assertThat(saved.get("files").get(0).get("name").asText()).isEqualTo("notes.txt");
        assertThat(saved.get("compose").isNull()).isTrue();
        // Never built: the minute check does not make it ready
        call(get("/api/labs/check/" + labId + "/" + host.getId()), creator).andExpect(status().isOk());
        assertThat(labRepository.findById(labId).orElseThrow().isReady()).isFalse();

        JsonNode built = data(call(post("/api/labs/" + labId + "/build"), creator).andExpect(status().isOk()).andReturn());
        assertThat(built.get("built").asBoolean()).isTrue();
        assertThat(built.get("message").asText()).isEqualTo("Built version 1");
        JsonNode blueprint = built.get("blueprint");
        assertThat(blueprint.get("builtVersion").asInt()).isEqualTo(1);
        assertThat(blueprint.get("changedSinceBuild").asBoolean()).isFalse();
        assertThat(blueprint.get("ready").asBoolean()).isTrue();
        assertThat(blueprint.get("machines").get(0).get("accounts").asBoolean()).isTrue();
        // One section per agent host when there are several
        assertThat(blueprint.get("buildLog").get("web")).anySatisfy(line -> assertThat(line.asText()).startsWith("built amaterasu-built/"));
        String compose = blueprint.get("compose").asText();
        String boxTag = blueprint.get("images").get("box").asText();
        assertThat(boxTag).matches("amaterasu-built/[a-z0-9]{1,16}-box:1");
        assertThat(compose).contains("image: " + boxTag, "amaterasu.bastion: \"true\"", "internal: true");

        assertThat(builds).extracting(Map.Entry::getKey).contains(boxTag);
        byte[] boxContext = builds.stream().filter(build -> build.getKey().equals(boxTag)).findFirst().orElseThrow().getValue();
        String tar = new String(boxContext, StandardCharsets.ISO_8859_1);
        assertThat(tar).contains("root/home/player/notes.txt", "the backup key is in /opt", "setup.sh", "useradd -m alice",
                "\"owner\":\"player\"", "\"mode\":\"0600\"");

        JsonNode lab = data(call(get("/api/labs/" + labId), creator).andExpect(status().isOk()).andReturn());
        assertThat(lab.get("ready").asBoolean()).isTrue();
        assertThat(lab.has("blueprint")).isFalse();
        assertThat(lab.has("composeContent")).isFalse();

        // A change needs a new build; the old images go when it is done
        JsonNode changed = data(send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(
                machine("box", LINUX, "bastion", "#!/bin/sh\nuseradd -m bob\n",
                        List.of(Map.of("id", fileId, "path", "/home/player/notes.txt", "owner", "player", "mode", "0600"))),
                machine("web", WEB, "service", null, List.of()))), creator).andExpect(status().isOk()).andReturn());
        assertThat(changed.get("version").asInt()).isEqualTo(2);
        assertThat(changed.get("changedSinceBuild").asBoolean()).isTrue();
        assertThat(labRepository.findById(labId).orElseThrow().isReady()).isFalse();
        call(get("/api/labs/check/" + labId + "/" + host.getId()), creator).andExpect(status().isOk());
        assertThat(labRepository.findById(labId).orElseThrow().isReady()).isFalse();

        JsonNode rebuilt = data(call(post("/api/labs/" + labId + "/build"), creator).andExpect(status().isOk()).andReturn());
        assertThat(rebuilt.get("blueprint").get("builtVersion").asInt()).isEqualTo(2);
        verify(agent, atLeastOnce()).removeImage(any(), eq(boxTag));
    }

    @Test
    void aFailedBuildKeepsThePreviousOne() throws Exception {
        String labId = environment();
        send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(machine("box", LINUX, "bastion", null, List.of()))),
                creator).andExpect(status().isOk());
        data(call(post("/api/labs/" + labId + "/build"), creator).andExpect(status().isOk()).andReturn());
        String compose = labRepository.findById(labId).orElseThrow().getComposeContent();

        send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(machine("box", LINUX, "bastion", "exit 1", List.of()))),
                creator).andExpect(status().isOk());
        doThrow(new AgentException("build_failed", "setup.sh exited with 1", List.of("+ exit 1")))
                .when(agent).buildImage(any(), anyString(), anyString(), any());

        JsonNode failed = data(call(post("/api/labs/" + labId + "/build"), creator).andExpect(status().isOk()).andReturn());
        assertThat(failed.get("built").asBoolean()).isFalse();
        assertThat(failed.get("machine").asText()).isEqualTo("box");
        assertThat(failed.get("message").asText()).isEqualTo("setup.sh exited with 1");
        assertThat(failed.get("log").get(0).asText()).isEqualTo("+ exit 1");
        assertThat(failed.get("blueprint").get("builtVersion").asInt()).isEqualTo(1);
        assertThat(failed.get("blueprint").get("version").asInt()).isEqualTo(2);
        assertThat(labRepository.findById(labId).orElseThrow().getComposeContent()).isEqualTo(compose);
        verify(agent, never()).removeImage(any(), anyString());
    }

    @Test
    void filesAreCheckedRemovedAndGoWithTheEnvironment() throws Exception {
        String labId = environment();
        send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(machine("web", WEB, "service", null, List.of()))),
                creator).andExpect(status().isBadRequest());
        send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(machine("box", LINUX, "bastion", null,
                List.of(Map.of("id", "nope", "path", "/a"))))), creator).andExpect(status().isBadRequest());
        upload(creator, labId, "\u0001", new byte[]{1}).andExpect(status().isBadRequest());
        String stripped = data(upload(creator, labId, "../../etc/evil", new byte[]{1}).andExpect(status().isCreated()).andReturn())
                .get("name").asText();
        assertThat(stripped).isEqualTo("evil");

        String fileId = data(upload(creator, labId, "dump.sql", "select 1;".getBytes(StandardCharsets.UTF_8))
                .andExpect(status().isCreated()).andReturn()).get("id").asText();
        send(put("/api/labs/" + labId + "/blueprint"), Map.of("machines", List.of(machine("box", LINUX, "bastion", null,
                List.of(Map.of("id", fileId, "path", "/home/player/dump.sql"))))), creator).andExpect(status().isOk());
        // Saving drops uploads no machine uses
        assertThat(machineFiles.listByLab(labId)).extracting(file -> file.name()).containsExactly("dump.sql");

        JsonNode after = data(call(delete("/api/labs/" + labId + "/machine-files/" + fileId), creator).andExpect(status().isOk()).andReturn());
        assertThat(after.get("files")).isEmpty();
        assertThat(after.get("machines").get(0).get("files")).isEmpty();

        upload(creator, labId, "again.txt", new byte[]{1}).andExpect(status().isCreated());
        assertThat(machineFiles.listByLab(labId)).hasSize(1);
        call(delete("/api/labs/" + labId), creator).andExpect(status().isOk());
        assertThat(machineFiles.listByLab(labId)).isEmpty();
    }

    @Test
    void aPastedComposeEnvironmentHasNoMachines() throws Exception {
        String labId = lab(com.infernokun.amaterasu.models.enums.LabType.DOCKER_COMPOSE, false).getId();
        call(get("/api/labs/" + labId + "/blueprint"), creator).andExpect(status().isBadRequest());
    }
}
