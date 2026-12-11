package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Hint;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.ctf.HintRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Unlocking hints: costs, free hints, and what the answer gives away. */
@SpringBootTest
@AutoConfigureMockMvc
class HintsIntegrationTest extends IntegrationSupport {
    @Autowired HintRepository hintRepository;

    private Hint hint(CTFEntity question, Integer cost, int order) {
        Hint hint = new Hint();
        hint.setHint("Look at the headers " + order);
        hint.setCost(cost);
        hint.setOrderIndex(order);
        hint.setCtfEntity(question);
        return hintRepository.save(hint);
    }

    private MvcResult unlock(Hint hint, Room room, CTFEntity question, User player, String token) throws Exception {
        return call(post("/api/ctf-entity/use-hint?hintId=" + hint.getId() + "&roomId=" + room.getId() + "&userId="
                + player.getId() + "&ctfEntityId=" + question.getId()), token).andReturn();
    }

    @Test
    void aHintWithoutACostIsFreeAndTheAnswerGivesNoFlagAway() throws Exception {
        Room room = room();
        CTFEntity question = challenge(room, "Headers", null, 0);
        Flag flag = new Flag();
        flag.setFlag("AMA{very-secret}");
        flag.setCtfEntity(question);
        question.setFlags(new ArrayList<>(List.of(flag)));
        ctfEntityRepository.save(question);
        Hint free = hint(question, null, 0);
        Hint paid = hint(question, 10, 1);
        User player = user(Role.MEMBER, null);
        join(player, room);
        String token = token(player);

        // Not enough points: nothing is taken and nothing unlocks
        assertThat(unlock(paid, room, question, player, token).getResponse().getStatus()).isEqualTo(400);

        MvcResult unlocked = unlock(free, room, question, player, token);
        assertThat(unlocked.getResponse().getStatus()).isEqualTo(200);
        assertThat(unlocked.getResponse().getContentAsString()).doesNotContain("very-secret");

        JsonNode overview = data(call(get("/api/room/" + room.getId() + "/overview"), token).andExpect(status().isOk()).andReturn());
        JsonNode hints = overview.get("challenges").get(0).get("hints");
        assertThat(hints.get(0).get("unlocked").asBoolean()).isTrue();
        assertThat(hints.get(1).get("unlocked").asBoolean()).isFalse();
        assertThat(overview.get("me").get("points").asInt()).isZero();
    }
}
