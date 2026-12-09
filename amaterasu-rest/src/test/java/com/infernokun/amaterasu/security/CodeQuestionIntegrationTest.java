package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.CheckResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CODE and CHECK questions: the lab's checker judges them in the player's copy through the agent. */
@SpringBootTest
@AutoConfigureMockMvc
class CodeQuestionIntegrationTest extends IntegrationSupport {
    @MockitoBean AgentDockerClient agent;
    @Autowired CTFAnswerRepository answerRepository;

    private User player;
    private User facilitator;
    private Room room;
    private Lab lab;
    private RemoteServer host;
    private LabTracker copy;
    private CTFEntity code;
    private CTFEntity check;

    @BeforeEach
    void setUp() {
        player = user(Role.MEMBER, null);
        facilitator = user(Role.FACILITATOR, null);
        lab = labRepository.save(Lab.builder().name(unique("apis")).labType(LabType.DOCKER_COMPOSE).capacity(5)
                .ready(true).published(true).build());
        host = server(ServerType.DOCKER_HOST, true);
        host.setDockerConnection(DockerConnection.AGENT);
        host = remoteServerRepository.save(host);
        room = roomRepository.save(Room.builder().name(unique("lab")).scenario("## APIs").environment(lab)
                .environmentMode(EnvironmentMode.SHARED).facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
        copy = labTrackerRepository.save(LabTracker.builder().labStarted(lab).labStatus(LabStatus.ACTIVE)
                .remoteServer(host).roomId(room.getId()).build());
        code = challenge(room, "First Contact", null, 0);
        code.setCtfType(CTFType.CODE);
        code.setLanguage("python");
        code.setStarterCode("import requests\n");
        code.setCheckId("get-hero");
        code.setMaxAttempts(2);
        code = ctfEntityRepository.save(code);
        check = challenge(room, "Fix the config", null, 1);
        check.setCtfType(CTFType.CHECK);
        check.setCheckId("fixed-config");
        check = ctfEntityRepository.save(check);
    }

    private MvcResult run(CTFEntity question, String source, String token) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("roomId", room.getId(), "questionId", question.getId()));
        if (source != null) {
            body.put("code", source);
        }
        return send(post("/api/answer/run"), body, token).andReturn();
    }

    private String message(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("message").asText();
    }

    private int attempts(CTFEntity question) {
        return answerRepository.findByCtfEntityId(question.getId()).stream().mapToInt(a -> a.getAttempts()).sum();
    }

    private void verdict(boolean passed, String message, String output) {
        when(agent.runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt()))
                .thenReturn(new CheckResult(passed, message, output, 120));
    }

    @Test
    void aPassingRunScoresLikeAFlagAndKeepsTheCodeForTheEditorAndStaff() throws Exception {
        String member = token(player);
        verdict(true, "GET /heroes/1 seen", "{'name': 'Ana'}\n");

        MvcResult result = run(code, "import requests\nprint(requests.get(BASE + '/heroes/1').json())\n", member);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = data(result);
        assertThat(data.get("passed").asBoolean()).isTrue();
        assertThat(data.get("message").asText()).isEqualTo("GET /heroes/1 seen");
        assertThat(data.get("output").asText()).isEqualTo("{'name': 'Ana'}\n");
        assertThat(data.get("answer").get("correct").asBoolean()).isTrue();
        verify(agent).runCheck(any(LabTracker.class), any(RemoteServer.class), eq("get-hero"),
                eq("import requests\nprint(requests.get(BASE + '/heroes/1').json())\n"), eq(player.getUsername()), eq(""), anyInt());

        JsonNode overview = data(call(get("/api/room/" + room.getId() + "/overview"), member).andExpect(status().isOk()).andReturn());
        JsonNode tile = overview.get("challenges").get(0);
        assertThat(tile.get("kind").asText()).isEqualTo("CODE");
        assertThat(tile.get("language").asText()).isEqualTo("python");
        assertThat(tile.get("starterCode").asText()).isEqualTo("import requests\n");
        assertThat(tile.get("solved").asBoolean()).isTrue();
        assertThat(overview.get("me").get("points").asInt()).isEqualTo(100);

        JsonNode last = data(call(get("/api/answer/code?roomId=" + room.getId() + "&questionId=" + code.getId()), member)
                .andExpect(status().isOk()).andReturn());
        assertThat(last.get("code").asText()).contains("/heroes/1");

        JsonNode submissions = data(call(get("/api/room/" + room.getId() + "/manage/submissions"), token(facilitator))
                .andExpect(status().isOk()).andReturn()).get("items");
        JsonNode attempt = submissions.get(0);
        assertThat(attempt.get("kind").asText()).isEqualTo("CODE");
        assertThat(attempt.get("code").asText()).contains("/heroes/1");
        assertThat(attempt.get("message").asText()).isEqualTo("GET /heroes/1 seen");
        assertThat(attempt.get("correct").asBoolean()).isTrue();

        MvcResult again = run(code, "print(1)", member);
        assertThat(again.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(again)).contains("already solved");
    }

    @Test
    void aFailingRunIsAnAttemptWithTheCheckersMessageAndAttemptsRunOut() throws Exception {
        String member = token(player);
        verdict(false, "No request to /heroes was made", "");

        JsonNode first = data(run(code, "print('hi')", member));
        assertThat(first.get("passed").asBoolean()).isFalse();
        assertThat(first.get("message").asText()).isEqualTo("No request to /heroes was made");
        assertThat(first.get("answer").get("attempts").asInt()).isEqualTo(1);
        run(code, "print('hi')", member);
        assertThat(attempts(code)).isEqualTo(2);

        MvcResult out = run(code, "print('hi')", member);
        assertThat(out.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(out)).contains("Maximum attempts");
        verify(agent, org.mockito.Mockito.times(2)).runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt());
    }

    @Test
    void aCheckSendsNoCodeAndTheTeamName() throws Exception {
        verdict(true, "Config fixed", "");
        JsonNode data = data(run(check, "ignored", token(player)));
        assertThat(data.get("passed").asBoolean()).isTrue();
        verify(agent).runCheck(any(), any(), eq("fixed-config"), isNull(), eq(player.getUsername()), eq(""), anyInt());
    }

    @Test
    void whenTheCheckerCannotJudgeItIsNotAnAttempt() throws Exception {
        String member = token(player);
        when(agent.runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt()))
                .thenThrow(new AgentException("checker_error", "The checker exited with 1", List.of("Traceback")))
                .thenThrow(new AgentException("timeout", "The checker ran for more than 30 s", List.of()))
                .thenThrow(new AgentException("not_found", "No running amaterasu.runner service in t1", List.of()));

        MvcResult error = run(code, "print(1)", member);
        assertThat(error.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(error)).contains("The checker could not run your code");
        assertThat(message(run(code, "print(1)", member))).contains("did not finish in time");
        assertThat(message(run(code, "print(1)", member))).contains("no running checker");
        assertThat(attempts(code)).isZero();
        // The editor still reopens with what was run
        JsonNode last = data(call(get("/api/answer/code?roomId=" + room.getId() + "&questionId=" + code.getId()), member)
                .andReturn());
        assertThat(last.get("code").asText()).isEqualTo("print(1)");
    }

    @Test
    void withoutARunningCopyOrAnAgentHostNothingRuns() throws Exception {
        String member = token(player);
        copy.setLabStatus(LabStatus.PAUSED);
        copy = labTrackerRepository.save(copy);
        assertThat(message(run(code, "print(1)", member))).contains("paused");

        copy.setLabStatus(LabStatus.STOPPED);
        copy = labTrackerRepository.save(copy);
        assertThat(message(run(code, "print(1)", member))).isEqualTo("Start your environment first");

        copy.setLabStatus(LabStatus.ACTIVE);
        copy = labTrackerRepository.save(copy);
        host.setDockerConnection(DockerConnection.SSH);
        host = remoteServerRepository.save(host);
        assertThat(message(run(code, "print(1)", member))).isEqualTo("This question needs a Docker host with the agent");

        verify(agent, never()).runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt());
        assertThat(attempts(code)).isZero();
    }

    @Test
    void labRulesApplyAndFlagsAreRefused() throws Exception {
        String member = token(player);
        send(put("/api/room/" + room.getId() + "/manage/pause"), Map.of("paused", true), token(facilitator))
                .andExpect(status().isOk());
        assertThat(message(run(code, "print(1)", member))).contains("paused");
        send(put("/api/room/" + room.getId() + "/manage/pause"), Map.of("paused", false), token(facilitator))
                .andExpect(status().isOk());

        MvcResult flag = send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", code.getId(), "flag", "x"), member)
                .andReturn();
        assertThat(flag.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(flag)).contains("not with a flag");
        verify(agent, never()).runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt());
    }

    @Test
    void authorsSaveCodeQuestionsWithACheckId() throws Exception {
        String admin = admin();
        Map<String, Object> body = new HashMap<>(Map.of("question", "Second", "roomId", room.getId(), "ctfType", "CODE",
                "checkId", "post-hero", "starterCode", "# go\n", "points", 50));
        JsonNode made = data(send(post("/api/ctf-entity"), body, admin).andExpect(status().isCreated()).andReturn());
        assertThat(made.get("ctfType").asText()).isEqualTo("CODE");
        assertThat(made.get("language").asText()).isEqualTo("python");
        assertThat(made.get("checkId").asText()).isEqualTo("post-hero");

        body.put("checkId", "Bad Id");
        send(post("/api/ctf-entity"), body, admin).andExpect(status().isBadRequest());
        body.put("checkId", "post-hero");
        body.put("language", "ruby");
        send(post("/api/ctf-entity"), body, admin).andExpect(status().isBadRequest());
    }

    @Test
    void anotherTryLetsARunAgainAndRemovedPlayersCannotRunOrReachTheCopy() throws Exception {
        String member = token(player);
        String staff = token(facilitator);
        verdict(false, "Not yet", "");
        run(code, "print('hi')", member);
        run(code, "print('hi')", member);
        assertThat(run(code, "print('hi')", member).getResponse().getStatus()).isEqualTo(400);

        send(post("/api/room/" + room.getId() + "/manage/attempts"), Map.of("userId", player.getId(), "questionId", code.getId(),
                "reason", "The checker was down"), staff).andExpect(status().isOk());
        assertThat(run(code, "print('hi')", member).getResponse().getStatus()).isEqualTo(200);

        send(put("/api/room/" + room.getId() + "/manage/players/" + player.getId() + "/status"),
                Map.of("status", "KICKED", "reason", "Left the event"), staff).andExpect(status().isOk());
        MvcResult refused = run(check, null, member);
        assertThat(refused.getResponse().getStatus()).isEqualTo(400);
        assertThat(message(refused)).contains("no longer answer");
        verify(agent, org.mockito.Mockito.times(3)).runCheck(any(), any(), anyString(), any(), anyString(), anyString(), anyInt());
        call(get("/api/lab-tracker/" + copy.getId() + "/access"), member).andExpect(status().isForbidden());
    }
}
