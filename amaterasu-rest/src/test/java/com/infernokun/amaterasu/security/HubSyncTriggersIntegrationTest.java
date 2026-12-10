package com.infernokun.amaterasu.security;

import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.services.accounts.HubDirectorySync;
import com.infernokun.amaterasu.services.accounts.HubSyncEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Which account changes ask the event directory to catch up, and which of them hand it the password. */
@SpringBootTest
@AutoConfigureMockMvc
@RecordApplicationEvents
class HubSyncTriggersIntegrationTest extends IntegrationSupport {
    @Autowired ApplicationEvents applicationEvents;
    @Autowired HubDirectorySync hubDirectorySync;

    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        adminToken = admin();
        applicationEvents.clear();
    }

    private List<HubSyncEvent> syncs(String userId) {
        return applicationEvents.stream(HubSyncEvent.class).filter(event -> event.userIds().contains(userId)).toList();
    }

    @Test
    void offByDefault() {
        assertThat(hubDirectorySync.enabled()).isFalse();
    }

    @Test
    void signInHandsOverThePasswordAndAFailedOneDoesNot() throws Exception {
        User ana = user(Role.MEMBER, null);
        send(post("/api/auth/login"), Map.of("username", ana.getUsername(), "password", "wrong-password"), null)
                .andExpect(status().isUnauthorized());
        assertThat(syncs(ana.getId())).isEmpty();

        token(ana);
        assertThat(syncs(ana.getId())).singleElement().extracting(HubSyncEvent::password).isEqualTo(PASSWORD);
    }

    @Test
    void registrationHandsOverThePassword() throws Exception {
        String username = unique("reg");
        send(post("/api/auth/register"), Map.of("username", username, "password", "Str0ng-password"), null)
                .andExpect(status().isOk());
        User made = userRepository.findByUsernameIgnoreCase(username).orElseThrow();
        assertThat(syncs(made.getId())).singleElement().extracting(HubSyncEvent::password).isEqualTo("Str0ng-password");
    }

    @Test
    void adminCreateAndResetHandOverThePassword() throws Exception {
        String username = unique("made");
        send(post("/api/user"), Map.of("username", username, "password", "Str0ng-password", "role", "MEMBER"), adminToken)
                .andExpect(status().isCreated());
        User made = userRepository.findByUsernameIgnoreCase(username).orElseThrow();
        assertThat(syncs(made.getId())).singleElement().extracting(HubSyncEvent::password).isEqualTo("Str0ng-password");

        applicationEvents.clear();
        send(put("/api/user/" + made.getId() + "/password"), Map.of("password", "An0ther-password"), adminToken)
                .andExpect(status().isOk());
        assertThat(syncs(made.getId())).singleElement().extracting(HubSyncEvent::password).isEqualTo("An0ther-password");
    }

    @Test
    void changingYourOwnPasswordHandsOverTheNewOne() throws Exception {
        User ana = user(Role.MEMBER, null);
        String token = token(ana);
        applicationEvents.clear();
        send(post("/api/auth/password"), Map.of("currentPassword", PASSWORD, "newPassword", "newpassword1"), token)
                .andExpect(status().isOk());
        assertThat(syncs(ana.getId())).singleElement().extracting(HubSyncEvent::password).isEqualTo("newpassword1");
    }

    @Test
    void roleChangesAndTeamRenamesSyncWithoutAPassword() throws Exception {
        Team team = team();
        User ana = user(Role.MEMBER, team);
        send(put("/api/user/" + ana.getId() + "/role"), Map.of("role", "FACILITATOR"), adminToken).andExpect(status().isOk());
        assertThat(syncs(ana.getId())).singleElement().extracting(HubSyncEvent::password).isNull();

        applicationEvents.clear();
        send(put("/api/team/" + team.getId()), Map.of("description", "Same name"), adminToken).andExpect(status().isOk());
        assertThat(syncs(ana.getId())).isEmpty();
        send(put("/api/team/" + team.getId()), Map.of("name", unique("renamed")), adminToken).andExpect(status().isOk());
        assertThat(syncs(ana.getId())).singleElement().extracting(HubSyncEvent::password).isNull();
    }
}
