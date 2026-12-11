package com.infernokun.amaterasu.security;

import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.CodeDraft;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.repositories.RefreshTokenRepository;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.CodeDraftRepository;
import com.infernokun.amaterasu.repositories.lab.LabAccountRepository;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Deleting an account that has played: everything that is only about it goes, its lab login leaves the copy. */
@SpringBootTest
@AutoConfigureMockMvc
class UserDeletionIntegrationTest extends IntegrationSupport {
    private static final String COMPOSE = """
            services:
              bastion:
                image: amaterasu-labs/log-detective:1.2
                labels:
                  amaterasu.bastion: "true"
                  amaterasu.accounts: "true"
            """;

    record Call(String trackerId, String action, String username) {
    }

    @MockitoBean AgentDockerClient agent;
    @Autowired AESUtil aesUtil;
    @Autowired LabAccountRepository accounts;
    @Autowired RefreshTokenRepository refreshTokens;
    @Autowired CTFAnswerRepository answers;
    @Autowired CodeDraftRepository drafts;
    @Autowired PlayerCopyWaitRepository waits;

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private Room room;
    private LabTracker copy;

    @BeforeEach
    void setUp() {
        when(agent.accounts(any(), any(), anyString(), anyString(), nullable(String.class), nullable(String.class)))
                .thenAnswer(call -> {
                    LabTracker tracker = call.getArgument(0);
                    calls.add(new Call(tracker.getId(), call.getArgument(2), call.getArgument(3)));
                    return List.of(new AgentDockerClient.AccountResult("bastion", true, 0, "ok"));
                });
        Lab lab = lab(LabType.DOCKER_COMPOSE, true);
        lab.setComposeContent(COMPOSE);
        lab = labRepository.save(lab);
        RemoteServer server = server(ServerType.DOCKER_HOST, true);
        server.setDockerConnection(DockerConnection.AGENT);
        server = remoteServerRepository.save(server);
        room = roomRepository.save(Room.builder().name(unique("room")).environment(lab)
                .environmentMode(EnvironmentMode.SHARED).teamMode(TeamMode.SITE).labState(LabRunState.RUNNING).build());
        LabTracker tracker = LabTracker.builder().labStarted(lab).roomId(room.getId())
                .labStatus(LabStatus.ACTIVE).remoteServer(server).build();
        DockerServiceInfo bastion = new DockerServiceInfo();
        bastion.setName("copy-bastion-1");
        bastion.setService("bastion");
        bastion.setState("running");
        tracker.setServices(new ArrayList<>(List.of(bastion)));
        tracker.setDockerBastion(new DockerBastion("bastion", "192.168.20.11", 22004, "10.200.3.0/24", "player"));
        tracker.setAccessPassword(aesUtil.encrypt("a7mq-x3vt-9hwp-r2nd"));
        tracker.noteContainers("bastion:first");
        copy = labTrackerRepository.save(tracker);
    }

    @Test
    void aPlayerWhoSignedInAndPlayedCanBeDeleted() throws Exception {
        User ana = user(Role.MEMBER, null);
        RoomUser seat = join(ana, room);
        inSession(room, ana);
        String token = token(ana);
        String login = data(call(get("/api/lab-tracker/" + copy.getId() + "/access"), token)
                .andExpect(status().isOk()).andReturn()).get("username").asText();
        CTFEntityAnswer answer = answers.save(CTFEntityAnswer.builder().roomUser(seat)
                .ctfEntity(challenge(room, "First", null, 1)).correct(true).attempts(1).score(100).build());
        CodeDraft draft = new CodeDraft();
        draft.setUserId(ana.getId());
        draft.setCtfEntityId(answer.getCtfEntity().getId());
        draft.setCode("print(1)");
        drafts.save(draft);
        waits.save(PlayerCopyWait.builder().roomId(room.getId()).userId(ana.getId())
                .target("player:" + ana.getId()).joinedAt(Instant.now()).build());
        Room authored = roomRepository.save(Room.builder().name(unique("room")).creator(ana).build());
        assertThat(refreshTokens.findAllByUserId(ana.getId())).isNotEmpty();

        call(delete("/api/user/" + ana.getId()), admin()).andExpect(status().isOk());

        assertThat(userRepository.findById(ana.getId())).isEmpty();
        assertThat(refreshTokens.findAllByUserId(ana.getId())).isEmpty();
        assertThat(roomUserRepository.findAllByUserId(ana.getId())).isEmpty();
        assertThat(answers.findById(answer.getId())).isEmpty();
        assertThat(drafts.findByUserIdAndCtfEntityId(ana.getId(), draft.getCtfEntityId())).isEmpty();
        assertThat(waits.findByRoomIdOrderByJoinedAtAscIdAsc(room.getId())).isEmpty();
        assertThat(roomRepository.findById(authored.getId()).orElseThrow().getCreator().getId())
                .isEqualTo(userRepository.findByUsername("test_admin").orElseThrow().getId());
        assertThat(calls).contains(new Call(copy.getId(), "remove", login));
        assertThat(accounts.findByTrackerIdAndUserId(copy.getId(), ana.getId())).isEmpty();
        assertThat(events("USER_DELETED", ana.getId())).hasSize(1);
    }

    @Test
    void adminsCannotDeleteThemselves() throws Exception {
        User self = userRepository.findByUsername("test_admin").orElseThrow();
        call(delete("/api/user/" + self.getId()), admin()).andExpect(status().isBadRequest());
        assertThat(userRepository.findById(self.getId())).isPresent();
    }
}
