package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.enums.Role;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A lab's admin scenario reaches its staff and never a player, from any endpoint. */
@SpringBootTest
@AutoConfigureMockMvc
class AdminScenarioIntegrationTest extends IntegrationSupport {
    private static final String SECRET = "pgAdmin via ssh -L 5050: admin@lab / s3cret-notes";

    @Test
    void onlyStaffReadTheAdminScenario() throws Exception {
        String creator = token(user(Role.CREATOR, null));
        User facilitatorUser = user(Role.FACILITATOR, null);
        String facilitator = token(facilitatorUser);
        String otherFacilitator = token(user(Role.FACILITATOR, null));
        User playerUser = user(Role.MEMBER, team());
        String player = token(playerUser);
        String teamAdmin = token(user(Role.TEAM_ADMIN, null));
        String developer = token(user(Role.DEVELOPER, null));

        String name = unique("lab");
        JsonNode made = data(send(post("/api/room"), Map.of("name", name, "scenario", "## Situation\nGo.",
                "adminScenario", SECRET), creator).andExpect(status().isCreated()).andReturn());
        String id = made.get("id").asText();
        assertThat(made.toString()).doesNotContain(SECRET).doesNotContain("adminScenario");
        send(put("/api/room/" + id + "/facilitators"), Map.of("userIds", List.of(facilitatorUser.getId())), admin())
                .andExpect(status().isOk());
        CTFEntity question = challenge(roomRepository.findById(id).orElseThrow(), "First", null, 0);
        Flag flag = new Flag();
        flag.setFlag("one");
        flag.setCtfEntity(question);
        question.setFlags(new ArrayList<>(List.of(flag)));
        ctfEntityRepository.save(question);
        send(post("/api/answer"), Map.of("roomId", id, "questionId", question.getId(), "flag", "one"), player)
                .andExpect(status().isOk());

        for (String viewer : List.of(player, teamAdmin, developer)) {
            for (String path : List.of("/api/room", "/api/room/" + id, "/api/room/by?id=" + id, "/api/room/by?name=" + name,
                    "/api/room/cards", "/api/room/" + id + "/overview", "/api/room/" + id + "/standings",
                    "/api/room/" + id + "/environment", "/api/room/" + id + "/files", "/api/room/scoreboard/" + id + "/users",
                    "/api/search?q=" + name + "&limit=20")) {
                MockHttpServletResponse response = call(get(path), viewer).andReturn().getResponse();
                assertThat(response.getStatus()).as(path).isEqualTo(200);
                assertThat(response.getContentAsString()).as(path).doesNotContain(SECRET).doesNotContain("adminScenario");
            }
            call(get("/api/room/" + id + "/admin-scenario"), viewer).andExpect(status().isForbidden());
        }
        String scoreboard = call(get("/api/room/scoreboard/" + id), player).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(scoreboard).doesNotContain(SECRET);

        // A facilitator of another lab is not this lab's staff
        call(get("/api/room/" + id + "/admin-scenario"), otherFacilitator).andExpect(status().isForbidden());
        assertThat(data(call(get("/api/room/" + id + "/overview"), otherFacilitator).andExpect(status().isOk()).andReturn())
                .get("room").has("adminScenario")).isFalse();

        for (String staff : List.of(admin(), creator, facilitator)) {
            assertThat(adminScenario(id, staff)).isEqualTo(SECRET);
            assertThat(data(call(get("/api/room/" + id + "/overview"), staff).andExpect(status().isOk()).andReturn())
                    .get("room").get("adminScenario").asText()).isEqualTo(SECRET);
            String room = call(get("/api/room/" + id), staff).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(room).doesNotContain(SECRET);
        }
        // Questions nest their room
        assertThat(call(get("/api/ctf-entity/room/" + id), creator).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).contains(id).doesNotContain(SECRET);
    }

    @Test
    void anEditWithoutItKeepsItAndABlankOneClearsIt() throws Exception {
        String creator = token(user(Role.CREATOR, null));
        String id = data(send(post("/api/room"), Map.of("name", unique("lab"), "scenario", "Go", "adminScenario", "  notes  "),
                creator).andExpect(status().isCreated()).andReturn()).get("id").asText();
        assertThat(adminScenario(id, creator)).isEqualTo("notes");

        String updated = send(put("/api/room/" + id), Map.of("scenario", "Go again"), creator).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(updated).doesNotContain("notes");
        assertThat(adminScenario(id, creator)).isEqualTo("notes");

        Map<String, Object> explicitNull = new HashMap<>();
        explicitNull.put("adminScenario", null);
        send(put("/api/room/" + id), explicitNull, creator).andExpect(status().isOk());
        assertThat(adminScenario(id, creator)).isEqualTo("notes");

        send(put("/api/room/" + id), Map.of("adminScenario", "Built from compose.yml"), creator).andExpect(status().isOk());
        assertThat(adminScenario(id, creator)).isEqualTo("Built from compose.yml");

        send(put("/api/room/" + id), Map.of("adminScenario", ""), creator).andExpect(status().isOk());
        assertThat(adminScenario(id, creator)).isNull();
        assertThat(roomRepository.findById(id).orElseThrow().getAdminScenario()).isNull();
    }

    @Test
    void playersCannotWriteIt() throws Exception {
        String id = data(send(post("/api/room"), Map.of("name", unique("lab"), "scenario", "Go"),
                token(user(Role.CREATOR, null))).andExpect(status().isCreated()).andReturn()).get("id").asText();
        send(put("/api/room/" + id), Map.of("adminScenario", "mine"), token(user(Role.MEMBER, null)))
                .andExpect(status().isForbidden());
        assertThat(roomRepository.findById(id).orElseThrow().getAdminScenario()).isNull();
    }

    private String adminScenario(String id, String token) throws Exception {
        JsonNode value = data(call(get("/api/room/" + id + "/admin-scenario"), token).andExpect(status().isOk()).andReturn())
                .get("adminScenario");
        return value == null || value.isNull() ? null : value.asText();
    }
}
