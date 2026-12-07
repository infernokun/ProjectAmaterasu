package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.console.ConsoleSessions;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A Docker copy's bastion login and terminals: who reads the password, and who may open which service. */
@SpringBootTest
@AutoConfigureMockMvc
class DockerBastionAccessIntegrationTest extends IntegrationSupport {
    private static final String PASSWORD = "a7mq-x3vt-9hwp-r2nd";

    @Autowired AESUtil aesUtil;
    @Autowired ConsoleSessions consoleSessions;

    private Team owner;
    private LabTracker tracker;

    @BeforeEach
    void setUp() {
        owner = team();
        Lab lab = lab(LabType.DOCKER_COMPOSE, true);
        lab.setComposeContent("services:\n  bastion:\n    image: amaterasu-labs/bastion:1.0\n    labels:\n"
                + "      amaterasu.bastion: \"true\"\n  shop:\n    image: shop:1\n");
        lab = labRepository.save(lab);
        RemoteServer server = server(ServerType.DOCKER_HOST, true);
        server.setDockerConnection(DockerConnection.AGENT);
        server = remoteServerRepository.save(server);
        tracker = tracker(lab, owner, LabStatus.ACTIVE, server);
        tracker.setServices(new ArrayList<>(List.of(service("bastion", "running"), service("shop", "running"))));
        tracker.setDockerBastion(new DockerBastion("bastion", "192.168.20.11", 22004, "10.200.3.0/24", "player"));
        tracker.setAccessPassword(aesUtil.encrypt(PASSWORD));
        tracker = labTrackerRepository.save(tracker);
    }

    private static DockerServiceInfo service(String name, String state) {
        DockerServiceInfo info = new DockerServiceInfo();
        info.setName("copy-" + name + "-1");
        info.setService(name);
        info.setState(state);
        return info;
    }

    private String terminal(String service) {
        return "/api/lab-tracker/" + tracker.getId() + "/services/" + service + "/terminal";
    }

    @Test
    void theOwningTeamReadsTheBastionLoginWithItsPort() throws Exception {
        JsonNode login = data(call(get("/api/lab-tracker/" + tracker.getId() + "/access"), token(user(Role.MEMBER, owner)))
                .andExpect(status().isOk()).andReturn());
        assertThat(login.get("username").asText()).isEqualTo("player");
        assertThat(login.get("password").asText()).isEqualTo(PASSWORD);
        assertThat(login.get("address").asText()).isEqualTo("192.168.20.11");
        assertThat(login.get("port").asInt()).isEqualTo(22004);
        assertThat(login.get("labSubnet").asText()).isEqualTo("10.200.3.0/24");
        assertThat(login.get("bastion").asText()).isEqualTo("bastion");
    }

    @Test
    void anotherTeamCannotReadItAndTheTrackerShowsOnlyTheAddress() throws Exception {
        call(get("/api/lab-tracker/" + tracker.getId() + "/access"), token(user(Role.MEMBER, team())))
                .andExpect(status().isForbidden());
        String body = call(get("/api/lab-tracker/" + tracker.getId()), token(user(Role.MEMBER, owner)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("\"accessPort\":22004").contains("192.168.20.11").doesNotContain(PASSWORD);
    }

    @Test
    void playersGetATerminalOnTheBastionAsItsUser() throws Exception {
        User member = user(Role.MEMBER, owner);
        JsonNode session = data(call(post(terminal("bastion")), token(member)).andExpect(status().isOk()).andReturn());
        assertThat(session.get("user").asText()).isEqualTo("player");
        String id = session.get("sessionId").asText();
        assertThat(session.get("path").asText()).isEqualTo("/socket-handler/terminal/" + id);
        assertThat(consoleSessions.claim(id, member.getId())).hasValueSatisfying(pending -> {
            assertThat(pending.terminal().service()).isEqualTo("bastion");
            assertThat(pending.terminal().command()).isEqualTo("su - player");
            assertThat(pending.terminal().trackerId()).isEqualTo(tracker.getId());
        });
    }

    @Test
    void playersCannotOpenOtherServicesNorOtherTeamsTerminals() throws Exception {
        call(post(terminal("shop")), token(user(Role.MEMBER, owner))).andExpect(status().isForbidden());
        call(post(terminal("bastion")), token(user(Role.MEMBER, team()))).andExpect(status().isForbidden());
        call(post(terminal("bastion")), null).andExpect(status().isUnauthorized());
    }

    @Test
    void adminsOpenAnyServiceAsTheImagesUser() throws Exception {
        JsonNode session = data(call(post(terminal("shop")), admin()).andExpect(status().isOk()).andReturn());
        assertThat(session.get("user").asText()).isEqualTo("root");
        call(post(terminal("missing")), admin()).andExpect(status().isNotFound());
    }

    @Test
    void stoppedServicesAndSshHostsHaveNoTerminal() throws Exception {
        tracker.setServices(new ArrayList<>(List.of(service("bastion", "exited"))));
        tracker = labTrackerRepository.save(tracker);
        call(post(terminal("bastion")), admin()).andExpect(status().isConflict());

        RemoteServer ssh = server(ServerType.DOCKER_HOST, true);
        tracker.setRemoteServer(ssh);
        tracker.setServices(new ArrayList<>(List.of(service("bastion", "running"))));
        tracker = labTrackerRepository.save(tracker);
        call(post(terminal("bastion")), admin()).andExpect(status().isConflict());
    }
}
