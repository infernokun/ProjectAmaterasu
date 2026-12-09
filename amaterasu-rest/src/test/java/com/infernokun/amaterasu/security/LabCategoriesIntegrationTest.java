package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.Role;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A lab's categories: saved clean with the lab, shown wherever the lab is, and suggested from the labs the caller sees. */
@SpringBootTest
@AutoConfigureMockMvc
class LabCategoriesIntegrationTest extends IntegrationSupport {

    private static List<String> texts(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asText).toList();
    }

    private JsonNode card(String token, String roomId) throws Exception {
        JsonNode cards = data(call(get("/api/room/cards"), token).andExpect(status().isOk()).andReturn());
        return StreamSupport.stream(cards.spliterator(), false)
                .filter(card -> roomId.equals(card.get("id").asText())).findFirst().orElseThrow();
    }

    @Test
    void categoriesAreCleanedOnCreateReplacedOnEditAndLeftAloneWhenNotSent() throws Exception {
        String creator = token(user(Role.CREATOR, null));
        String tag = unique("c");
        Map<String, Object> body = new HashMap<>(Map.of("name", unique("lab"), "scenario", "## Situation\nHere."));
        body.put("categories", List.of(" Web " + tag, "web " + tag, "", "Blue   team " + tag));
        JsonNode created = data(send(post("/api/room"), body, creator).andExpect(status().isCreated()).andReturn());
        String id = created.get("id").asText();
        assertThat(texts(created.get("categories"))).containsExactly("Web " + tag, "Blue team " + tag);

        // Other fields alone leave the categories as they are
        JsonNode renamed = data(send(put("/api/room/" + id), Map.of("name", unique("lab")), creator).andExpect(status().isOk()).andReturn());
        assertThat(texts(renamed.get("categories"))).containsExactly("Web " + tag, "Blue team " + tag);

        JsonNode edited = data(send(put("/api/room/" + id), Map.of("categories", List.of("Forensics " + tag, "Web " + tag)), creator)
                .andExpect(status().isOk()).andReturn());
        assertThat(texts(edited.get("categories"))).containsExactly("Forensics " + tag, "Web " + tag);
        assertThat(texts(data(call(get("/api/room/" + id), creator).andExpect(status().isOk()).andReturn()).get("categories")))
                .containsExactly("Forensics " + tag, "Web " + tag);

        send(put("/api/room/" + id), Map.of("categories", List.of("x".repeat(41))), creator).andExpect(status().isBadRequest());
        send(put("/api/room/" + id), Map.of("categories", List.of("1", "2", "3", "4", "5", "6", "7", "8", "9")), creator)
                .andExpect(status().isBadRequest());

        JsonNode cleared = data(send(put("/api/room/" + id), Map.of("categories", List.of()), creator).andExpect(status().isOk()).andReturn());
        assertThat(cleared.get("categories")).isEmpty();
    }

    @Test
    void labsListAndOverviewCarryTheCategories() throws Exception {
        String member = token(user(Role.MEMBER, null));
        Room room = room();
        room.setCategories(new ArrayList<>(List.of("Crypto", "Web")));
        roomRepository.save(room);

        assertThat(texts(card(member, room.getId()).get("categories"))).containsExactly("Crypto", "Web");
        JsonNode overview = data(call(get("/api/room/" + room.getId() + "/overview"), member).andExpect(status().isOk()).andReturn());
        assertThat(texts(overview.get("room").get("categories"))).containsExactly("Crypto", "Web");
    }

    @Test
    void suggestionsAreTheDistinctCategoriesOfLabsTheCallerCanSeeSortedIgnoringCase() throws Exception {
        String tag = unique("s");
        Room live = room();
        live.setCategories(new ArrayList<>(List.of("web " + tag, "Crypto " + tag)));
        roomRepository.save(live);
        Room other = room();
        other.setCategories(new ArrayList<>(List.of("Web " + tag, "blue team " + tag)));
        roomRepository.save(other);
        Room draft = room();
        draft.setPublished(false);
        draft.setCategories(new ArrayList<>(List.of("Secret " + tag)));
        roomRepository.save(draft);

        List<String> forMember = texts(data(call(get("/api/room/categories"), token(user(Role.MEMBER, null)))
                .andExpect(status().isOk()).andReturn())).stream().filter(category -> category.endsWith(tag)).toList();
        assertThat(forMember).containsExactly("blue team " + tag, "Crypto " + tag, "web " + tag);

        List<String> forCreator = texts(data(call(get("/api/room/categories"), token(user(Role.CREATOR, null)))
                .andExpect(status().isOk()).andReturn())).stream().filter(category -> category.endsWith(tag)).toList();
        assertThat(forCreator).containsExactly("blue team " + tag, "Crypto " + tag, "Secret " + tag, "web " + tag);
    }
}
