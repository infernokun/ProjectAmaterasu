package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.cron.CopyLifetimeJanitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Copy lifetimes: set in the builder, stamped on start, extended by the copy's players, enforced by the janitor. */
@SpringBootTest
@AutoConfigureMockMvc
class CopyLifetimeIntegrationTest extends IntegrationSupport {
    @MockitoBean LabActionService labActionService;
    @Autowired CopyLifetimeJanitor janitor;

    private RemoteServer pve;
    private Lab environment;
    private User facilitator;

    @BeforeEach
    void setUp() {
        pve = server(ServerType.PROXMOX, true);
        environment = labRepository.save(Lab.builder().name(unique("vm")).labType(LabType.VIRTUAL_MACHINE).capacity(5)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003)))
                .copyLifetimeMinutes(60).idlePauseMinutes(30).extendMinutes(15).maxExtensions(1).build());
        facilitator = user(Role.FACILITATOR, null);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(150).name("box").status("running").build())));
            return new LabActionResult(true, tracker, "started");
        });
        when(labActionService.pauseLab(any(), any())).thenAnswer(call -> new LabActionResult(true, call.getArgument(0), "paused"));
    }

    private Room lab(EnvironmentMode mode) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("## Situation\nGo.")
                .environment(environment).environmentMode(mode).labState(LabRunState.RUNNING)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private String start(Room room, String target) throws Exception {
        Map<String, String> body = new HashMap<>(Map.of("remoteServerId", pve.getId()));
        if (target != null) {
            body.put("target", target);
        }
        JsonNode started = data(send(post("/api/room/" + room.getId() + "/environment/start"), body, token(facilitator))
                .andExpect(status().isOk()).andReturn());
        JsonNode env = started.get("environment");
        if (target == null) {
            return env.get("trackerId").asText();
        }
        for (JsonNode copy : env.get("copies")) {
            if (target.equals(copy.get("target").asText())) {
                return copy.get("trackerId").asText();
            }
        }
        throw new AssertionError("No copy " + target);
    }

    private String extend(String trackerId) {
        return "/api/lab-tracker/" + trackerId + "/extend";
    }

    @Test
    void theBuilderSetsAndClearsTheLimits() throws Exception {
        String creator = token(user(Role.CREATOR, null));
        Lab plain = labRepository.save(Lab.builder().name(unique("vm")).labType(LabType.VIRTUAL_MACHINE).capacity(1)
                .ready(true).published(false).build());
        Map<String, Object> limits = new HashMap<>();
        limits.put("lifetimeMinutes", 90);
        limits.put("idlePauseMinutes", 20);
        limits.put("extendMinutes", 30);
        limits.put("maxExtensions", 2);
        JsonNode saved = data(send(put("/api/labs/" + plain.getId()), Map.of("copyLifetime", limits), creator)
                .andExpect(status().isOk()).andReturn());
        assertThat(saved.get("copyLifetimeMinutes").asInt()).isEqualTo(90);
        assertThat(saved.get("idlePauseMinutes").asInt()).isEqualTo(20);
        assertThat(saved.get("extendMinutes").asInt()).isEqualTo(30);
        assertThat(saved.get("maxExtensions").asInt()).isEqualTo(2);

        // Leaving them out keeps them; empty and 0 turn them off
        send(put("/api/labs/" + plain.getId()), Map.of("description", "x"), creator).andExpect(status().isOk());
        assertThat(labRepository.findById(plain.getId()).orElseThrow().getCopyLifetimeMinutes()).isEqualTo(90);
        limits.put("lifetimeMinutes", null);
        limits.put("maxExtensions", 0);
        send(put("/api/labs/" + plain.getId()), Map.of("copyLifetime", limits), creator).andExpect(status().isOk());
        Lab cleared = labRepository.findById(plain.getId()).orElseThrow();
        assertThat(cleared.getCopyLifetimeMinutes()).isNull();
        assertThat(cleared.getMaxExtensions()).isNull();
        assertThat(cleared.getIdlePauseMinutes()).isEqualTo(20);

        limits.put("idlePauseMinutes", -5);
        send(put("/api/labs/" + plain.getId()), Map.of("copyLifetime", limits), creator).andExpect(status().isBadRequest());
    }

    @Test
    void aStartedCopyGetsADeadlineAndItsPlayersExtendIt() throws Exception {
        Room room = lab(EnvironmentMode.PER_TEAM);
        Team red = team();
        User redMember = user(Role.MEMBER, red);
        inSession(room, redMember);
        String redPlayer = token(redMember);
        String bluePlayer = token(user(Role.MEMBER, team()));
        String soloPlayer = token(user(Role.MEMBER, null));
        String redCopy = start(room, "team:" + red.getId());

        LabTracker started = labTrackerRepository.findById(redCopy).orElseThrow();
        assertThat(started.getExpiresAt()).isCloseTo(Instant.now().plus(Duration.ofHours(1)), within(Duration.ofMinutes(1)));
        assertThat(started.getLastActivityAt()).isCloseTo(Instant.now(), within(Duration.ofMinutes(1)));
        assertThat(started.getExtensionsUsed()).isZero();
        // Players read the deadline and the environment's limits from their copy
        JsonNode seen = data(call(get("/api/room/" + room.getId() + "/environment"), redPlayer).andExpect(status().isOk()).andReturn())
                .get("tracker");
        assertThat(Instant.parse(seen.get("expiresAt").asText())).isEqualTo(started.getExpiresAt());
        assertThat(seen.get("labStarted").get("extendMinutes").asInt()).isEqualTo(15);

        // Other teams, solo players and facilitators of other labs cannot
        call(post(extend(redCopy)), bluePlayer).andExpect(status().isForbidden());
        call(post(extend(redCopy)), soloPlayer).andExpect(status().isForbidden());
        call(post(extend(redCopy)), token(user(Role.FACILITATOR, null))).andExpect(status().isForbidden());

        JsonNode extended = data(call(post(extend(redCopy)), redPlayer).andExpect(status().isOk()).andReturn());
        assertThat(extended.get("extensionsUsed").asInt()).isEqualTo(1);
        assertThat(labTrackerRepository.findById(redCopy).orElseThrow().getExpiresAt())
                .isEqualTo(started.getExpiresAt().plus(Duration.ofMinutes(15)));
        assertThat(events("LAB_EXTENDED", redCopy)).hasSize(1);
        // One extend per run
        call(post(extend(redCopy)), redPlayer).andExpect(status().isBadRequest());
        call(post(extend(redCopy)), admin()).andExpect(status().isBadRequest());
    }

    @Test
    void onlyThoseWhoRunTheLabExtendTheSharedCopy() throws Exception {
        Room room = lab(EnvironmentMode.SHARED);
        String trackerId = start(room, null);
        call(post(extend(trackerId)), token(user(Role.MEMBER, team()))).andExpect(status().isForbidden());
        call(post(extend(trackerId)), token(facilitator)).andExpect(status().isOk());
    }

    @Test
    void theJanitorPausesAnExpiredCopyAndPlayersSeeWhy() throws Exception {
        Room room = lab(EnvironmentMode.PER_TEAM);
        Team red = team();
        User redMember = user(Role.MEMBER, red);
        inSession(room, redMember);
        String redPlayer = token(redMember);
        String redCopy = start(room, "team:" + red.getId());
        call(post(extend(redCopy)), redPlayer).andExpect(status().isOk());
        LabTracker tracker = labTrackerRepository.findById(redCopy).orElseThrow();
        tracker.setExpiresAt(Instant.now().minusSeconds(5));
        labTrackerRepository.save(tracker);

        janitor.pauseDueCopies();

        LabTracker paused = labTrackerRepository.findById(redCopy).orElseThrow();
        assertThat(paused.getLabStatus()).isEqualTo(LabStatus.PAUSED);
        assertThat(paused.getAutoPauseReason()).isEqualTo("Paused after 1 h 15 m");
        assertThat(paused.getExpiresAt()).isNull();
        assertThat(events("LAB_AUTO_PAUSED", redCopy)).singleElement()
                .satisfies(event -> assertThat(event.getDetail()).startsWith("Paused after 1 h 15 m on "));
        Room running = roomRepository.findById(room.getId()).orElseThrow();
        running.setLabState(com.infernokun.amaterasu.models.enums.LabRunState.RUNNING);
        roomRepository.save(running);
        JsonNode env = data(call(get("/api/room/" + room.getId() + "/environment"), redPlayer).andExpect(status().isOk()).andReturn());
        assertThat(env.get("status").asText()).isEqualTo("PAUSED");
        assertThat(env.get("note").asText()).isEqualTo("Paused after 1 h 15 m. Resume your copy to carry on.");

        // A resume starts a new deadline and clears the reason, but the run's extends stay used
        start(room, "team:" + red.getId());
        LabTracker resumed = labTrackerRepository.findById(redCopy).orElseThrow();
        assertThat(resumed.getAutoPauseReason()).isNull();
        assertThat(resumed.getExpiresAt()).isAfter(Instant.now().plus(Duration.ofMinutes(55)));
        assertThat(resumed.getExtensionsUsed()).isEqualTo(1);
    }

    @Test
    void theJanitorPausesAnIdleCopyAndAnAnswerKeepsItAwake() throws Exception {
        Room room = lab(EnvironmentMode.PER_TEAM);
        Team red = team();
        User player = user(Role.MEMBER, red);
        String redCopy = start(room, "team:" + red.getId());
        Instant longAgo = Instant.now().minus(Duration.ofHours(2));
        LabTracker tracker = labTrackerRepository.findById(redCopy).orElseThrow();
        tracker.setLastActivityAt(longAgo);
        labTrackerRepository.save(tracker);

        CTFEntity question = challenge(room, "Find it", null, 0);
        Flag flag = new Flag();
        flag.setFlag("CTF{x}");
        flag.setCtfEntity(question);
        question.setFlags(new ArrayList<>(List.of(flag)));
        ctfEntityRepository.save(question);
        send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", question.getId(), "flag", "CTF{nope}"),
                token(player)).andExpect(status().isOk());
        assertThat(labTrackerRepository.findById(redCopy).orElseThrow().getLastActivityAt()).isAfter(longAgo);

        janitor.pauseDueCopies();
        assertThat(labTrackerRepository.findById(redCopy).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);

        tracker = labTrackerRepository.findById(redCopy).orElseThrow();
        tracker.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(31)));
        labTrackerRepository.save(tracker);
        janitor.pauseDueCopies();
        // The answer's time, kept in memory, still counts
        assertThat(labTrackerRepository.findById(redCopy).orElseThrow().getLabStatus()).isEqualTo(LabStatus.ACTIVE);
    }
}
