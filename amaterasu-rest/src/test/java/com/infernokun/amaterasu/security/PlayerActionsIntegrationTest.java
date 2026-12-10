package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Hint;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.enums.TeamCredit;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.HintRepository;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.utils.AESUtil;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Staff actions on one player: another try, starting over, removing or banning, and rebuilding a copy. */
@SpringBootTest
@AutoConfigureMockMvc
@RecordApplicationEvents
class PlayerActionsIntegrationTest extends IntegrationSupport {
    @MockitoBean LabActionService labActionService;
    @Autowired CTFAnswerRepository answerRepository;
    @Autowired HintRepository hintRepository;
    @Autowired AESUtil aesUtil;
    @Autowired ApplicationEvents applicationEvents;

    private User facilitator;
    private String staff;

    @BeforeEach
    void setUp() throws Exception {
        facilitator = user(Role.FACILITATOR, null);
        staff = token(facilitator);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setAccessPassword(aesUtil.encrypt("pw-" + tracker.getId()));
            return new LabActionResult(true, tracker, "started");
        });
        when(labActionService.teardownLab(any(), any())).thenAnswer(call -> new LabActionResult(true, call.getArgument(0), "torn down"));
    }

    private Room lab(EnvironmentMode mode, Lab environment) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("Find the flags.").surroundTag("AMATERASU{x}")
                .teamCredit(TeamCredit.SEE_TEAMMATES).teamMode(TeamMode.SITE).environment(environment).environmentMode(mode)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).labState(com.infernokun.amaterasu.models.enums.LabRunState.RUNNING).build());
    }

    private Lab vmLab() {
        return labRepository.save(Lab.builder().name(unique("vm")).labType(LabType.VIRTUAL_MACHINE).capacity(5)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003, 9004))).build());
    }

    private CTFEntity question(Room room, String title, String answer, Integer maxAttempts, int sortOrder) {
        CTFEntity question = challenge(room, title, null, sortOrder);
        question.setPoints(50);
        question.setMaxAttempts(maxAttempts);
        Flag flag = new Flag();
        flag.setFlag(answer);
        flag.setCaseSensitive(true);
        flag.setCtfEntity(question);
        question.setFlags(new ArrayList<>(List.of(flag)));
        return ctfEntityRepository.save(question);
    }

    private int answer(Room room, CTFEntity question, String flag, String token) throws Exception {
        return send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", question.getId(), "flag", flag), token)
                .andReturn().getResponse().getStatus();
    }

    private JsonNode manage(Room room, String path) throws Exception {
        return data(call(get("/api/room/" + room.getId() + "/manage" + path), staff).andExpect(status().isOk()).andReturn());
    }

    private RoomUser seat(Room room, User user) {
        return roomUserRepository.findByRoomId(room.getId()).stream().filter(s -> s.getUser().getId().equals(user.getId()))
                .findFirst().orElseThrow();
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        return StreamSupport.stream(array.spliterator(), false).filter(node -> value.equals(node.path(field).asText()))
                .findFirst().orElse(null);
    }

    private int setStatus(Room room, User player, String status, String token) throws Exception {
        return send(put("/api/room/" + room.getId() + "/manage/players/" + player.getId() + "/status"),
                Map.of("status", status, "reason", "Shared answers"), token).andReturn().getResponse().getStatus();
    }

    @Test
    void anotherTryUnlocksAQuestionAndKeepsHintsScoreAndOtherAnswers() throws Exception {
        Room room = lab(EnvironmentMode.NONE, null);
        CTFEntity warmup = question(room, "Warm up", "Warm", null, 0);
        CTFEntity locked = question(room, "Locked", "Right", 2, 1);
        Hint hint = new Hint();
        hint.setHint("Starts with R");
        hint.setCost(10);
        hint.setOrderIndex(0);
        hint.setCtfEntity(locked);
        hint = hintRepository.save(hint);
        User ana = user(Role.MEMBER, null);
        String anaToken = token(ana);
        assertThat(answer(room, warmup, "Warm", anaToken)).isEqualTo(200);
        call(post("/api/ctf-entity/use-hint").param("hintId", hint.getId()).param("roomId", room.getId())
                .param("userId", ana.getId()).param("ctfEntityId", locked.getId()), anaToken).andExpect(status().isOk());
        answer(room, locked, "wrong", anaToken);
        answer(room, locked, "still wrong", anaToken);
        assertThat(answer(room, locked, "Right", anaToken)).isEqualTo(400);
        JsonNode before = find(manage(room, "/players/" + ana.getId()).get("questions"), "questionId", locked.getId());
        assertThat(before.get("lockedOut").asBoolean()).isTrue();
        assertThat(before.get("attemptLimit").asInt()).isEqualTo(2);

        // Players cannot give themselves attempts, and a reason is needed
        String path = "/api/room/" + room.getId() + "/manage/attempts";
        send(post(path), Map.of("userId", ana.getId(), "questionId", locked.getId(), "reason", "x"), anaToken)
                .andExpect(status().isForbidden());
        send(post(path), Map.of("userId", ana.getId(), "questionId", locked.getId()), staff).andExpect(status().isBadRequest());
        send(post(path), Map.of("userId", ana.getId(), "questionId", locked.getId(), "extra", 0, "reason", "x"), staff)
                .andExpect(status().isBadRequest());
        send(post(path), Map.of("userId", ana.getId(), "questionId", warmup.getId(), "reason", "x"), staff)
                .andExpect(status().isBadRequest());

        applicationEvents.clear();
        JsonNode given = data(send(post(path), Map.of("userId", ana.getId(), "questionId", locked.getId(), "reason", "Typo in the flag"),
                staff).andExpect(status().isOk()).andReturn());
        assertThat(given.get("extra").asInt()).isEqualTo(1);
        assertThat(given.get("limit").asInt()).isEqualTo(3);
        assertThat(given.get("wasLockedOut").asBoolean()).isTrue();
        assertThat(applicationEvents.stream(RoomActivityEvent.class).anyMatch(event -> event.roomId().equals(room.getId()))).isTrue();
        assertThat(events("ATTEMPTS_GIVEN", seat(room, ana).getId())).singleElement()
                .satisfies(event -> assertThat(event.getDetail()).contains("Typo in the flag").contains("Locked"));

        // The player sees the new limit, and the hint and the other solve are still there
        JsonNode overview = data(call(get("/api/room/" + room.getId() + "/overview"), anaToken).andExpect(status().isOk()).andReturn());
        assertThat(find(overview.get("challenges"), "id", locked.getId()).get("maxAttempts").asInt()).isEqualTo(3);
        assertThat(answer(room, locked, "Right", anaToken)).isEqualTo(200);
        assertThat(seat(room, ana).getPoints()).isEqualTo(90);
        JsonNode after = find(manage(room, "/players/" + ana.getId()).get("questions"), "questionId", locked.getId());
        assertThat(after.get("solved").asBoolean()).isTrue();
        assertThat(after.get("hintsUsed").asInt()).isEqualTo(1);
        assertThat(after.get("extraAttempts").asInt()).isEqualTo(1);
        assertThat(find(manage(room, "/players/" + ana.getId()).get("questions"), "questionId", warmup.getId())
                .get("solved").asBoolean()).isTrue();

        // Solved now: no more attempts to give
        send(post(path), Map.of("userId", ana.getId(), "questionId", locked.getId(), "reason", "again"), staff)
                .andExpect(status().isBadRequest());
        assertThat(find(manage(room, "/activity"), "kind", "PLAYER").get("text").asText())
                .isEqualTo("gave " + ana.getUsername() + " more attempts");
    }

    @Test
    void headroomCanBeGivenBeforeAPlayerRunsOut() throws Exception {
        Room room = lab(EnvironmentMode.NONE, null);
        CTFEntity limited = question(room, "Limited", "Right", 1, 0);
        CTFEntity other = question(room, "Other", "Other", null, 1);
        User ben = user(Role.MEMBER, null);
        answer(room, other, "Other", token(ben));
        JsonNode given = data(send(post("/api/room/" + room.getId() + "/manage/attempts"), Map.of("userId", ben.getId(),
                "questionId", limited.getId(), "extra", 2, "reason", "Long question"), staff).andExpect(status().isOk()).andReturn());
        assertThat(given.get("limit").asInt()).isEqualTo(3);
        assertThat(given.get("wasLockedOut").asBoolean()).isFalse();
        String benToken = token(ben);
        answer(room, limited, "a", benToken);
        answer(room, limited, "b", benToken);
        assertThat(answer(room, limited, "Right", benToken)).isEqualTo(200);
    }

    @Test
    void removedPlayersAreOutUntilLetBackInAndBannedOnesLeaveTheBoards() throws Exception {
        Lab environment = lab(LabType.VIRTUAL_MACHINE, true);
        Room room = lab(EnvironmentMode.SHARED, environment);
        LabTracker shared = labTrackerRepository.save(LabTracker.builder().labStarted(environment).roomId(room.getId())
                .labStatus(LabStatus.ACTIVE).accessPassword(aesUtil.encrypt("pw")).build());
        CTFEntity first = question(room, "First", "One", null, 0);
        CTFEntity second = question(room, "Second", "Two", null, 1);
        Hint hint = new Hint();
        hint.setHint("Two");
        hint.setCost(0);
        hint.setOrderIndex(0);
        hint.setCtfEntity(second);
        hint = hintRepository.save(hint);
        User cal = user(Role.MEMBER, null);
        String calToken = token(cal);
        answer(room, first, "One", calToken);
        call(get("/api/lab-tracker/" + shared.getId() + "/access"), calToken).andExpect(status().isOk());

        // Players cannot remove anyone, themselves included
        assertThat(setStatus(room, cal, "KICKED", calToken)).isEqualTo(403);
        send(put("/api/room/" + room.getId() + "/manage/players/" + cal.getId() + "/status"), Map.of("status", "KICKED"), staff)
                .andExpect(status().isBadRequest());
        assertThat(setStatus(room, cal, "JOINED", staff)).isEqualTo(400);

        assertThat(setStatus(room, cal, "KICKED", staff)).isEqualTo(200);
        assertThat(seat(room, cal).getRoomUserStatus()).isEqualTo(RoomUserStatus.KICKED);
        assertThat(answer(room, second, "Two", calToken)).isEqualTo(400);
        call(post("/api/ctf-entity/use-hint").param("hintId", hint.getId()).param("roomId", room.getId())
                .param("userId", cal.getId()).param("ctfEntityId", second.getId()), calToken).andExpect(status().isBadRequest());
        call(get("/api/lab-tracker/" + shared.getId() + "/access"), calToken).andExpect(status().isForbidden());
        // Staff still see them, marked
        JsonNode row = find(manage(room, "/players").get("players"), "userId", cal.getId());
        assertThat(row.get("status").asText()).isEqualTo("KICKED");
        assertThat(manage(room, "/players/" + cal.getId()).get("player").get("status").asText()).isEqualTo("KICKED");
        assertThat(manage(room, "/overview").get("players").asInt()).isZero();
        assertThat(events("PLAYER_REMOVED", seat(room, cal).getId())).hasSize(1);

        // Let back in: everything works again and their points are kept
        assertThat(setStatus(room, cal, "JOINED", staff)).isEqualTo(200);
        assertThat(answer(room, second, "Two", calToken)).isEqualTo(200);
        assertThat(seat(room, cal).getPoints()).isEqualTo(100);
        call(get("/api/lab-tracker/" + shared.getId() + "/access"), calToken).andExpect(status().isOk());
        assertThat(events("PLAYER_RESTORED", seat(room, cal).getId())).hasSize(1);

        // Banned: off the public boards, still on staff's list
        assertThat(setStatus(room, cal, "BANNED", staff)).isEqualTo(200);
        JsonNode standings = data(call(get("/api/room/" + room.getId() + "/standings"), token(user(Role.MEMBER, null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(find(standings.get("players"), "userId", cal.getId())).isNull();
        JsonNode legacy = data(call(get("/api/room/scoreboard/" + room.getId() + "/users"), calToken).andExpect(status().isOk()).andReturn());
        assertThat(find(legacy, "username", cal.getUsername())).isNull();
        assertThat(find(manage(room, "/players").get("players"), "userId", cal.getId()).get("status").asText()).isEqualTo("BANNED");
        assertThat(setStatus(room, cal, "BANNED", staff)).isEqualTo(400);
        call(get("/api/lab-tracker/" + shared.getId() + "/access"), calToken).andExpect(status().isForbidden());
        assertThat(manage(room, "/activity").toString()).contains("banned " + cal.getUsername());
    }

    @Test
    void bannedPlayersCannotBePutOnTheLabsTeams() throws Exception {
        Room room = lab(EnvironmentMode.NONE, null);
        CTFEntity first = question(room, "First", "One", null, 0);
        User dee = user(Role.MEMBER, null);
        answer(room, first, "One", token(dee));
        send(put("/api/room/" + room.getId() + "/teams/mode"), Map.of("teamMode", "LAB"), staff).andExpect(status().isOk());
        JsonNode teams = data(send(post("/api/room/" + room.getId() + "/teams"), Map.of("name", unique("owls")), staff)
                .andExpect(status().isCreated()).andReturn());
        String teamId = teams.get("labTeams").get(0).get("id").asText();
        assertThat(setStatus(room, dee, "BANNED", staff)).isEqualTo(200);
        send(post("/api/room/" + room.getId() + "/teams/" + teamId + "/members"), Map.of("userIds", List.of(dee.getId())), staff)
                .andExpect(status().isBadRequest());
        // Only removed: staff may still place them
        assertThat(setStatus(room, dee, "KICKED", staff)).isEqualTo(200);
        send(post("/api/room/" + room.getId() + "/teams/" + teamId + "/members"), Map.of("userIds", List.of(dee.getId())), staff)
                .andExpect(status().isOk());
    }

    @Test
    void rebuildingACopyKeepsScoresAndStartingOverCanRebuildTheirs() throws Exception {
        Lab environment = vmLab();
        RemoteServer host = server(ServerType.PROXMOX, true);
        Room room = lab(EnvironmentMode.PER_TEAM, environment);
        Team owls = team();
        User eve = user(Role.MEMBER, owls);
        User fay = user(Role.MEMBER, owls);
        String eveToken = token(eve);
        CTFEntity first = question(room, "First", "One", null, 0);
        answer(room, first, "One", eveToken);
        answer(room, first, "One", token(fay));
        String target = "team:" + owls.getId();
        String rebuild = "/api/room/" + room.getId() + "/environment/rebuild";

        // Nothing deployed yet: nothing to rebuild
        send(post(rebuild), Map.of("target", target), staff).andExpect(status().isBadRequest());
        send(post("/api/room/" + room.getId() + "/environment/start"), Map.of("target", target, "remoteServerId", host.getId()), staff)
                .andExpect(status().isOk());
        LabTracker copy = labTrackerRepository.findAll().stream()
                .filter(tracker -> tracker.getLabOwner() != null && owls.getId().equals(tracker.getLabOwner().getId())).findFirst().orElseThrow();

        send(post(rebuild), Map.of("target", target), eveToken).andExpect(status().isForbidden());
        send(post(rebuild), Map.of("target", target), token(user(Role.FACILITATOR, null))).andExpect(status().isForbidden());
        applicationEvents.clear();
        JsonNode rebuilt = data(send(post(rebuild), Map.of("target", target), staff).andExpect(status().isOk()).andReturn());
        assertThat(rebuilt.get("successful").asBoolean()).isTrue();
        LabTracker after = labTrackerRepository.findById(copy.getId()).orElseThrow();
        assertThat(after.getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(after.getRemoteServer().getId()).isEqualTo(host.getId());
        verify(labActionService, times(1)).teardownLab(any(), any());
        verify(labActionService, times(2)).startLab(any(), any());
        assertThat(events("LAB_REBUILT", copy.getId())).hasSize(1);
        assertThat(applicationEvents.stream(RoomActivityEvent.class).anyMatch(event -> event.roomId().equals(room.getId()))).isTrue();
        assertThat(seat(room, eve).getPoints()).isEqualTo(50);

        // Eve's copy is the team's: the detail names Fay as the other user
        JsonNode detail = manage(room, "/players/" + eve.getId());
        assertThat(detail.get("copy").get("target").asText()).isEqualTo(target);
        assertThat(detail.get("copy").get("deployed").asBoolean()).isTrue();
        assertThat(detail.get("copy").get("label").asText()).isEqualTo(owls.getName() + "'s copy");
        assertThat(detail.get("copy").get("otherNames")).extracting(JsonNode::asText).containsExactly(fay.getUsername());

        String startOver = "/api/room/" + room.getId() + "/manage/start-over";
        send(post(startOver), Map.of("userId", eve.getId(), "reason", "Broke the box"), staff).andExpect(status().isBadRequest());
        send(post(startOver), Map.of("userId", eve.getId(), "reason", "Broke the box", "confirm", true), eveToken)
                .andExpect(status().isForbidden());
        JsonNode started = data(send(post(startOver), Map.of("userId", eve.getId(), "reason", "Broke the box",
                "rebuildCopy", true, "confirm", true), staff).andExpect(status().isOk()).andReturn());
        assertThat(started.get("rebuilt").asBoolean()).isTrue();
        assertThat(started.get("copy").asText()).isEqualTo(target);
        assertThat(started.get("reset").get("pointsChange").asInt()).isEqualTo(-50);
        assertThat(seat(room, eve).getPoints()).isZero();
        assertThat(answerRepository.findByRoomUserId(seat(room, eve).getId())).isEmpty();
        // Fay's progress is untouched
        assertThat(seat(room, fay).getPoints()).isEqualTo(50);
        assertThat(events("LAB_REBUILT", copy.getId())).hasSize(2);
        assertThat(events("PROGRESS_RESET", eve.getId())).hasSize(1);

        // Without the rebuild only the progress goes
        answer(room, first, "One", eveToken);
        JsonNode plain = data(send(post(startOver), Map.of("userId", eve.getId(), "reason", "Again", "confirm", true), staff)
                .andExpect(status().isOk()).andReturn());
        assertThat(plain.get("rebuilt").isNull()).isTrue();
        assertThat(events("LAB_REBUILT", copy.getId())).hasSize(2);
    }

    @Test
    void aCopyOnAnOfflineServerIsNotTornDown() throws Exception {
        Lab environment = vmLab();
        RemoteServer offline = server(ServerType.PROXMOX, false);
        Room room = lab(EnvironmentMode.SHARED, environment);
        labTrackerRepository.save(LabTracker.builder().labStarted(environment).roomId(room.getId()).labStatus(LabStatus.ACTIVE)
                .remoteServer(offline).build());
        String body = send(post("/api/room/" + room.getId() + "/environment/rebuild"), Map.of(), staff)
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("offline");
        verify(labActionService, times(0)).teardownLab(any(), any());
    }
}
