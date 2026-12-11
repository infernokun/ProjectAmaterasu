package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.FlagType;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A lab's clock, scoreboard freeze, answers while stopped or paused, answer rate, regex flags and unlock chains. */
@SpringBootTest
@AutoConfigureMockMvc
class LabRulesIntegrationTest extends IntegrationSupport {
    @Autowired CTFAnswerRepository answerRepository;

    private User player;
    private User facilitator;
    private Room room;
    private CTFEntity first;

    @BeforeEach
    void setUp() {
        player = user(Role.MEMBER, null);
        facilitator = user(Role.FACILITATOR, null);
        room = room(facilitator.getId());
        first = withFlag(challenge(room, "First", null, 0), "AMA{one}", FlagType.STATIC);
    }

    private CTFEntity withFlag(CTFEntity challenge, String value, FlagType type) {
        Flag flag = new Flag();
        flag.setFlag(value);
        flag.setType(type);
        flag.setCtfEntity(challenge);
        challenge.setFlags(new ArrayList<>(List.of(flag)));
        return ctfEntityRepository.save(challenge);
    }

    private MvcResult answer(CTFEntity challenge, String flag, String token) throws Exception {
        return send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", challenge.getId(), "flag", flag), token)
                .andReturn();
    }

    private int attempts(CTFEntity challenge) {
        return answerRepository.findByCtfEntityId(challenge.getId()).stream().mapToInt(a -> a.getAttempts()).sum();
    }

    private JsonNode overview(String token) throws Exception {
        return data(call(get("/api/room/" + room.getId() + "/overview"), token).andExpect(status().isOk()).andReturn());
    }

    @Test
    void answersOverTheRateLimitGet429WithTheWaitAndAreNotAttempts() throws Exception {
        room.setAnswersPerMinute(2);
        roomRepository.save(room);
        String member = token(player);

        assertThat(answer(first, "nope", member).getResponse().getStatus()).isEqualTo(200);
        assertThat(answer(first, "nope", member).getResponse().getStatus()).isEqualTo(200);
        MvcResult limited = answer(first, "AMA{one}", member);

        assertThat(limited.getResponse().getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(limited.getResponse().getHeader("Retry-After"))).isBetween(1L, 60L);
        assertThat(data(limited).get("retryAfterSeconds").asLong()).isBetween(1L, 60L);
        assertThat(attempts(first)).isEqualTo(2);
    }

    /** Gives the lab an environment, so it takes answers only while it runs. */
    private void withEnvironment(LabRunState state, boolean pauseStopsAnswers) {
        Lab box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.DOCKER_COMPOSE).ready(true)
                .published(true).build());
        room.setEnvironment(box);
        room.setEnvironmentMode(EnvironmentMode.SHARED);
        room.setLabState(state);
        room.setPauseStopsAnswers(pauseStopsAnswers);
        room = roomRepository.save(room);
    }

    private String message(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("message").asText();
    }

    @Test
    void aLabWithAnEnvironmentRefusesAnswersWhileStoppedAndWhilePausedWithItsQuestions() throws Exception {
        withEnvironment(LabRunState.STOPPED, true);
        String member = token(player);

        MvcResult stopped = answer(first, "AMA{one}", member);
        assertThat(stopped.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(stopped)).isEqualTo("This lab has not started. Answers open once your instructor starts it.");
        assertThat(attempts(first)).isZero();
        assertThat(overview(member).get("room").get("submissionsPaused").asBoolean()).isTrue();
        assertThat(overview(member).get("room").get("labState").asText()).isEqualTo("STOPPED");

        room.setLabState(LabRunState.PAUSED);
        room = roomRepository.save(room);
        MvcResult paused = answer(first, "AMA{one}", member);
        assertThat(paused.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(paused)).contains("paused");
        assertThat(attempts(first)).isZero();
        JsonNode controls = data(call(get("/api/room/" + room.getId() + "/manage/controls"), token(facilitator))
                .andExpect(status().isOk()).andReturn());
        assertThat(controls.get("answersClosed").asBoolean()).isTrue();
        assertThat(controls.get("labState").asText()).isEqualTo("PAUSED");
        assertThat(controls.get("pauseStopsAnswers").asBoolean()).isTrue();

        room.setLabState(LabRunState.RUNNING);
        room = roomRepository.save(room);
        assertThat(answer(first, "AMA{one}", member).getResponse().getStatus()).isEqualTo(200);
        // The old switch is gone; the lab's state decides
        send(put("/api/room/" + room.getId() + "/manage/pause"), Map.of("paused", true), token(facilitator))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isGreaterThanOrEqualTo(400));
    }

    @Test
    void aLabWhosePauseLeavesQuestionsOpenTakesAnswersWhilePaused() throws Exception {
        withEnvironment(LabRunState.PAUSED, false);
        String member = token(player);

        assertThat(overview(member).get("room").get("submissionsPaused").asBoolean()).isFalse();
        assertThat(answer(first, "AMA{one}", member).getResponse().getStatus()).isEqualTo(200);
        assertThat(attempts(first)).isEqualTo(1);
        JsonNode controls = data(call(get("/api/room/" + room.getId() + "/manage/controls"), token(facilitator))
                .andExpect(status().isOk()).andReturn());
        assertThat(controls.get("answersClosed").asBoolean()).isFalse();
        assertThat(controls.get("pauseStopsAnswers").asBoolean()).isFalse();
    }

    @Test
    void labsWithoutAnEnvironmentHaveNoRunStateAndAlwaysTakeAnswers() throws Exception {
        String member = token(player);
        assertThat(overview(member).get("room").get("submissionsPaused").asBoolean()).isFalse();
        assertThat(overview(member).get("room").has("labState")).isFalse();
        assertThat(answer(first, "AMA{one}", member).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void beforeTheLabOpensPlayersSeeNoQuestionsAndCannotAnswer() throws Exception {
        room.setOpensAt(Instant.now().plus(1, ChronoUnit.HOURS));
        roomRepository.save(room);
        String member = token(player);

        JsonNode view = overview(member);
        assertThat(view.get("room").get("phase").asText()).isEqualTo("UPCOMING");
        assertThat(view.get("room").get("opensAt").asText()).isNotBlank();
        assertThat(view.get("challenges")).isEmpty();
        MvcResult refused = answer(first, "AMA{one}", member);
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(refused.getResponse().getContentAsString()).contains("opens at");
        // Staff still see the questions to check them
        assertThat(overview(token(facilitator)).get("challenges")).hasSize(1);
    }

    @Test
    void afterTheLabClosesAnswersAreRefused() throws Exception {
        room.setClosesAt(Instant.now().minus(1, ChronoUnit.MINUTES));
        roomRepository.save(room);

        MvcResult refused = answer(first, "AMA{one}", token(player));

        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(refused.getResponse().getContentAsString()).contains("This lab closed at");
        assertThat(attempts(first)).isZero();
    }

    @Test
    void authorsSetTheClockAndRulesAndRejectAClockThatClosesFirst() throws Exception {
        String admin = admin();
        Instant opens = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Map<String, Object> rules = new HashMap<>();
        rules.put("opensAt", opens.toString());
        rules.put("closesAt", opens.plus(2, ChronoUnit.HOURS).toString());
        rules.put("answersPerMinute", 5);
        JsonNode saved = data(send(put("/api/room/" + room.getId()), Map.of("rules", rules), admin)
                .andExpect(status().isOk()).andReturn());
        assertThat(Instant.parse(saved.get("opensAt").asText())).isEqualTo(opens);
        assertThat(saved.get("answersPerMinute").asInt()).isEqualTo(5);

        rules.put("closesAt", opens.minus(1, ChronoUnit.HOURS).toString());
        send(put("/api/room/" + room.getId()), Map.of("rules", rules), admin).andExpect(status().isBadRequest());

        // Leaving rules out keeps them
        send(put("/api/room/" + room.getId()), Map.of("scenario", "Still here"), admin).andExpect(status().isOk());
        assertThat(roomRepository.findById(room.getId()).orElseThrow().getOpensAt()).isEqualTo(opens);
    }

    @Test
    void afterTheFreezePlayersSeeTheOldStandingsAndStaffSeeLive() throws Exception {
        String member = token(player);
        String staff = token(facilitator);
        send(put("/api/room/" + room.getId() + "/manage/freeze"), Map.of("freezeAt", Instant.now().minusSeconds(5).toString()), staff)
                .andExpect(status().isOk());
        assertThat(answer(first, "AMA{one}", member).getResponse().getStatus()).isEqualTo(200);

        JsonNode frozen = data(call(get("/api/room/" + room.getId() + "/standings"), member).andExpect(status().isOk()).andReturn());
        assertThat(frozen.get("frozenAt").isNull()).isFalse();
        assertThat(frozen.get("players")).isEmpty();
        assertThat(overview(member).get("room").get("frozen").asBoolean()).isTrue();
        assertThat(overview(member).get("challenges").get(0).get("solves").asInt()).isZero();
        assertThat(data(call(get("/api/room/" + room.getId() + "/challenges/" + first.getId() + "/solves"), member)
                .andReturn())).isEmpty();
        JsonNode oldBoard = data(call(get("/api/room/scoreboard/" + room.getId() + "/users"), member)
                .andExpect(status().isOk()).andReturn());
        assertThat(oldBoard.get(0).get("points").asInt()).isZero();
        assertThat(oldBoard.get(0).get("pointsHistory").isNull()).isTrue();

        JsonNode live = data(call(get("/api/room/" + room.getId() + "/standings"), staff).andExpect(status().isOk()).andReturn());
        assertThat(live.get("frozenAt").isNull()).isTrue();
        assertThat(live.get("players").get(0).get("points").asInt()).isEqualTo(100);

        send(put("/api/room/" + room.getId() + "/manage/freeze"), new HashMap<>(), staff).andExpect(status().isOk());
        JsonNode unfrozen = data(call(get("/api/room/" + room.getId() + "/standings"), member).andReturn());
        assertThat(unfrozen.get("players").get(0).get("points").asInt()).isEqualTo(100);
    }

    @Test
    void aQuestionWaitsForItsPrerequisitesAndHidesItsDetails() throws Exception {
        CTFEntity second = challenge(room, "Second", null, 1);
        second.setDescription("Secret details");
        second.setRelatedChallengeIds(new ArrayList<>(List.of(first.getId())));
        second = withFlag(second, "AMA{two}", FlagType.STATIC);
        String member = token(player);

        JsonNode locked = overview(member).get("challenges").get(1);
        assertThat(locked.get("state").asText()).isEqualTo("LOCKED");
        assertThat(locked.get("description").isNull()).isTrue();
        assertThat(locked.get("requires").get(0).get("title").asText()).isEqualTo("First");
        MvcResult refused = answer(second, "AMA{two}", member);
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(refused.getResponse().getContentAsString()).contains("Solve First first");

        answer(first, "AMA{one}", member);
        JsonNode open = overview(member).get("challenges").get(1);
        assertThat(open.get("state").asText()).isEqualTo("OPEN");
        assertThat(open.get("requires")).isEmpty();
        assertThat(open.get("description").asText()).isEqualTo("Secret details");
        assertThat(answer(second, "AMA{two}", member).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void savingAPrerequisiteLoopIsRejected() throws Exception {
        CTFEntity second = challenge(room, "Second", null, 1);
        second.setRelatedChallengeIds(new ArrayList<>(List.of(first.getId())));
        second = withFlag(second, "AMA{two}", FlagType.STATIC);
        String admin = admin();
        Map<String, Object> body = new HashMap<>();
        body.put("question", "First");
        body.put("relatedChallengeIds", List.of(second.getId()));
        body.put("flags", List.of(Map.of("flag", "AMA{one}")));

        MvcResult rejected = send(put("/api/ctf-entity/" + first.getId()), body, admin).andExpect(status().isBadRequest()).andReturn();
        assertThat(rejected.getResponse().getContentAsString()).contains("loop");
        body.put("relatedChallengeIds", List.of(first.getId()));
        send(put("/api/ctf-entity/" + first.getId()), body, admin).andExpect(status().isBadRequest());
    }

    @Test
    void regexFlagsMatchTheWholeAnswerAndInvalidPatternsAreRejected() throws Exception {
        CTFEntity pattern = withFlag(challenge(room, "Port", null, 1), "port\\s*(80|8080)", FlagType.REGEX);
        pattern.getFlags().getFirst().setCaseSensitive(false);
        pattern = ctfEntityRepository.save(pattern);
        String member = token(player);

        assertThat(data(answer(pattern, "port 8080x", member)).get("correct").asBoolean()).isFalse();
        assertThat(data(answer(pattern, " PORT 8080 ", member)).get("correct").asBoolean()).isTrue();

        Map<String, Object> body = new HashMap<>();
        body.put("question", "Broken");
        body.put("roomId", room.getId());
        body.put("flags", List.of(Map.of("flag", "([a-z]", "type", "REGEX")));
        MvcResult rejected = send(post("/api/ctf-entity"), body, admin()).andExpect(status().isBadRequest()).andReturn();
        assertThat(rejected.getResponse().getContentAsString()).contains("Invalid regex");
    }

    @Test
    void retryAfterHeaderIsSetOnlyForTheAnswerLimit() throws Exception {
        room.setAnswersPerMinute(1);
        roomRepository.save(room);
        String member = token(player);
        send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", first.getId(), "flag", "x"), member)
                .andExpect(status().isOk()).andExpect(header().doesNotExist("Retry-After"));
        send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", first.getId(), "flag", "x"), member)
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
    }

    @Test
    void authorsTryAnAnswerAgainstUnsavedFlags() throws Exception {
        room.setSurroundTag("AMA{x}");
        roomRepository.save(room);
        Map<String, Object> body = new HashMap<>();
        body.put("roomId", room.getId());
        body.put("answer", "AMA{Port 80}");
        body.put("flags", List.of(
                Map.of("flag", "nope", "type", "STATIC"),
                Map.of("flag", "port \\d+", "type", "REGEX", "caseSensitive", false, "surroundWithTag", true)));

        send(post("/api/ctf-entity/test-answer"), body, token(player)).andExpect(status().isForbidden());
        JsonNode result = data(send(post("/api/ctf-entity/test-answer"), body, admin()).andExpect(status().isOk()).andReturn());
        assertThat(result.get("matches").asBoolean()).isTrue();
        assertThat(result.get("flagIndex").asInt()).isEqualTo(1);

        body.put("flags", List.of(Map.of("flag", "(", "type", "REGEX")));
        send(post("/api/ctf-entity/test-answer"), body, admin()).andExpect(status().isBadRequest());
    }
}
