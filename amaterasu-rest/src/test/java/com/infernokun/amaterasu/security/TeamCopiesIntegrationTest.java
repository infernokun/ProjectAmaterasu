package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.accounts.CopyAccounts;
import com.infernokun.amaterasu.services.accounts.LabAccountService;
import com.infernokun.amaterasu.services.accounts.ProxmoxCopyAccounts;
import com.infernokun.amaterasu.services.alt.LabActionService;
import com.infernokun.amaterasu.services.entity.lab.CopyOwnershipService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A copy per team or player: teammates share their team's copy and its one managed login, players without a team get
 * their own copy and login; moving between them tears the old copy down; a member leaving changes the team password.
 */
@SpringBootTest
@AutoConfigureMockMvc
class TeamCopiesIntegrationTest extends IntegrationSupport {
    @MockitoBean LabActionService labActionService;
    /** Stands in for the VMs' account script: the password each login has in the copy, and the sessions ended. */
    @MockitoBean ProxmoxCopyAccounts vmAccounts;
    @Autowired AESUtil aesUtil;

    private final Map<String, String> hostPasswords = new ConcurrentHashMap<>();
    private final List<String> killed = new CopyOnWriteArrayList<>();
    private final List<String> tornDown = new CopyOnWriteArrayList<>();
    private Lab box;
    private User facilitator;

    @BeforeEach
    void setUp() {
        server(ServerType.PROXMOX, true);
        box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.VIRTUAL_MACHINE)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003))).build());
        facilitator = user(Role.FACILITATOR, null);
        when(labActionService.startLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(160).name("box").status("running")
                    .role(ProxmoxVM.BASTION).ciuser("player").accessAddress("10.0.0." + Math.floorMod(tracker.getId().hashCode(), 200))
                    .guestAgent(true).ready(true).accounts(true).build())));
            // Each copy its own built-in password
            tracker.setAccessPassword(aesUtil.encrypt("pw-" + tracker.getId()));
            tracker.newDeployment();
            return new LabActionResult(true, tracker, "started");
        });
        when(labActionService.pauseLab(any(), any())).thenAnswer(call -> new LabActionResult(true, call.getArgument(0), "paused"));
        when(labActionService.teardownLab(any(), any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tornDown.add(tracker.getId());
            tracker.setVms(new ArrayList<>());
            return new LabActionResult(true, tracker, "torn down");
        });
        when(vmAccounts.supports(any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            return tracker.getVms() != null && !tracker.getVms().isEmpty();
        });
        when(vmAccounts.running(any())).thenReturn(true);
        when(vmAccounts.anyRunning(any())).thenReturn(true);
        when(vmAccounts.maxNameLength(any())).thenReturn(20);
        // Every VM is up: the same as apply, on all of them
        doAnswer(call -> {
            vmAccounts.apply(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                    call.getArgument(4));
            return true;
        }).when(vmAccounts).applyReady(any(), any(), anyString(), nullable(String.class), nullable(String.class));
        doAnswer(call -> {
            CopyAccounts.Action action = call.getArgument(1);
            String username = call.getArgument(2);
            if (action == CopyAccounts.Action.ADD) {
                hostPasswords.put(username, call.getArgument(3));
            } else if (action == CopyAccounts.Action.KILL) {
                killed.add(username);
            }
            return null;
        }).when(vmAccounts).apply(any(), any(), anyString(), nullable(String.class), nullable(String.class));
    }

    private Room lab(Integer maxCopies) {
        return roomRepository.save(Room.builder().name(unique("lab")).scenario("ssh {{username}}@{{address}} / {{password}}")
                .environment(box).environmentMode(EnvironmentMode.PER_TEAM).maxPlayerCopies(maxCopies)
                .facilitators(new ArrayList<>(List.of(facilitator.getId()))).build());
    }

    private String path(Room room, String action) {
        return "/api/room/" + room.getId() + "/environment/" + action;
    }

    private JsonNode act(Room room, String action, Object body, String token) throws Exception {
        return data(send(post(path(room, action)), body, token).andExpect(status().isOk()).andReturn());
    }

    private JsonNode joinLab(Room room, User user) throws Exception {
        join(user, room);
        return act(room, "join", null, token(user)).get("environment");
    }

    private JsonNode access(String trackerId, User user) throws Exception {
        return data(call(get("/api/lab-tracker/" + trackerId + "/access"), token(user)).andExpect(status().isOk()).andReturn());
    }

    private List<LabTracker> copies() {
        return labTrackerRepository.findByLabStarted(box).stream().filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED).toList();
    }

    private LabTracker ownCopy(User user) {
        return copies().stream().filter(tracker -> user.getId().equals(tracker.getOwnerUserId())).findFirst().orElse(null);
    }

    private void move(User user, Team team) throws Exception {
        call(put("/api/user/team?userId=" + user.getId() + (team != null ? "&teamId=" + team.getId() : "")), admin())
                .andExpect(status().isOk());
    }

    @Test
    void teammatesShareOneCopyAndLoginWhileEveryoneElseGetsTheirOwn() throws Exception {
        Room room = lab(null);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, red);
        List<User> solo = List.of(user(Role.MEMBER, null), user(Role.MEMBER, null), user(Role.MEMBER, null));
        act(room, "lab/start", null, token(facilitator));

        String redCopy = joinLab(room, ana).get("trackerId").asText();
        JsonNode boView = joinLab(room, bo);
        assertThat(boView.get("trackerId").asText()).isEqualTo(redCopy);
        assertThat(boView.get("copyLabel").asText()).isEqualTo(red.getName() + "'s copy");
        List<String> soloCopies = new ArrayList<>();
        for (User player : solo) {
            JsonNode view = joinLab(room, player);
            assertThat(view.get("copyLabel").asText()).isEqualTo("Your copy");
            soloCopies.add(view.get("trackerId").asText());
        }
        assertThat(copies()).hasSize(4);
        assertThat(copies()).allSatisfy(copy -> assertThat(copy.getLabStatus()).isEqualTo(LabStatus.ACTIVE));
        assertThat(soloCopies).doesNotHaveDuplicates().doesNotContain(redCopy);

        // One managed team login, identical for both teammates
        JsonNode anaLogin = access(redCopy, ana);
        JsonNode boLogin = access(redCopy, bo);
        assertThat(anaLogin.get("username").asText()).isEqualTo(boLogin.get("username").asText()).startsWith("t-");
        assertThat(anaLogin.get("password").asText()).isEqualTo(boLogin.get("password").asText())
                .isNotEqualTo("pw-" + redCopy);
        assertThat(anaLogin.get("address").asText()).isEqualTo(boLogin.get("address").asText());
        assertThat(hostPasswords.get(anaLogin.get("username").asText())).isEqualTo(anaLogin.get("password").asText());
        assertThat(call(get("/api/lab-tracker/" + redCopy), token(ana)).andReturn().getResponse().getContentAsString())
                .contains("\"teamLogin\":true").contains("\"playerLogins\":false");

        // Players without a team keep their copy's own login, each a different one
        Set<String> soloPasswords = new java.util.HashSet<>();
        for (int i = 0; i < solo.size(); i++) {
            JsonNode login = access(soloCopies.get(i), solo.get(i));
            assertThat(login.get("username").asText()).isEqualTo("player");
            soloPasswords.add(login.get("password").asText());
        }
        assertThat(soloPasswords).hasSize(3);

        // Nobody reaches a copy that is not theirs
        call(get("/api/lab-tracker/" + soloCopies.get(0) + "/access"), token(ana)).andExpect(status().isForbidden());
        call(get("/api/lab-tracker/" + soloCopies.get(0) + "/access"), token(solo.get(1))).andExpect(status().isForbidden());
        call(get("/api/lab-tracker/" + redCopy + "/access"), token(solo.get(0))).andExpect(status().isForbidden());
        call(get("/api/lab-tracker/logs/" + redCopy + "/x/all"), token(ana)).andExpect(status().isForbidden());

        // Staff keep the copy's own login
        assertThat(access(redCopy, facilitator).get("username").asText()).isEqualTo("player");
    }

    @Test
    void eachTeamHasItsOwnLogin() throws Exception {
        Room room = lab(null);
        Team red = team();
        Team blue = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, blue);
        act(room, "lab/start", null, token(facilitator));
        String redCopy = joinLab(room, ana).get("trackerId").asText();
        String blueCopy = joinLab(room, bo).get("trackerId").asText();

        JsonNode redLogin = access(redCopy, ana);
        JsonNode blueLogin = access(blueCopy, bo);
        assertThat(redCopy).isNotEqualTo(blueCopy);
        assertThat(redLogin.get("username").asText()).isNotEqualTo(blueLogin.get("username").asText());
        assertThat(redLogin.get("password").asText()).isNotEqualTo(blueLogin.get("password").asText());
        call(get("/api/lab-tracker/" + blueCopy + "/access"), token(ana)).andExpect(status().isForbidden());
    }

    @Test
    void theLimitCountsATeamsCopyOnce() throws Exception {
        Room room = lab(2);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, red);
        User cy = user(Role.MEMBER, null);
        User di = user(Role.MEMBER, null);
        act(room, "lab/start", null, token(facilitator));

        joinLab(room, ana);
        assertThat(joinLab(room, bo).get("status").asText()).isEqualTo("RUNNING");
        joinLab(room, cy);
        JsonNode waiting = joinLab(room, di);
        assertThat(waiting.get("copiesRunning").asInt()).isEqualTo(2);
        assertThat(waiting.get("linePosition").asInt()).isEqualTo(1);
        assertThat(ownCopy(di)).isNull();

        // A team waits in line as one copy
        box = labRepository.save(Lab.builder().name(unique("box")).labType(LabType.VIRTUAL_MACHINE)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003))).build());
        Room other = lab(1);
        act(other, "lab/start", null, token(facilitator));
        joinLab(other, cy);
        assertThat(joinLab(other, ana).get("linePosition").asInt()).isEqualTo(1);
        assertThat(joinLab(other, bo).get("linePosition").asInt()).isEqualTo(1);
        JsonNode staff = data(call(get("/api/room/" + other.getId() + "/environment"), token(facilitator)).andReturn());
        assertThat(staff.get("line").size()).isEqualTo(1);
        assertThat(staff.get("line").get(0).get("label").asText()).isEqualTo(red.getName());
        assertThat(staff.get("line").get(0).get("target").asText()).isEqualTo("team:" + red.getId());
    }

    @Test
    void joiningATeamTearsTheOwnCopyDownAndLeavingGivesAFreshOne() throws Exception {
        Room room = lab(null);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        User cy = user(Role.MEMBER, null);
        act(room, "lab/start", null, token(facilitator));
        String redCopy = joinLab(room, ana).get("trackerId").asText();
        LabTracker own = labTrackerRepository.findById(joinLab(room, cy).get("trackerId").asText()).orElseThrow();

        move(cy, red);

        assertThat(labTrackerRepository.findById(own.getId()).orElseThrow().getLabStatus()).isEqualTo(LabStatus.STOPPED);
        assertThat(tornDown).contains(own.getId());
        assertThat(events(CopyOwnershipService.COPY_RELEASED, own.getId())).hasSize(1);
        JsonNode onTeam = data(call(get("/api/room/" + room.getId() + "/environment"), token(cy)).andReturn());
        assertThat(onTeam.get("trackerId").asText()).isEqualTo(redCopy);
        assertThat(onTeam.get("status").asText()).isEqualTo("RUNNING");
        call(get("/api/lab-tracker/" + own.getId() + "/access"), token(cy)).andExpect(status().isForbidden());
        assertThat(access(redCopy, cy).get("username").asText()).startsWith("t-");

        // Off the team again: a fresh copy of their own, started since the lab runs
        move(cy, null);
        LabTracker again = ownCopy(cy);
        assertThat(again.getId()).isEqualTo(own.getId());
        assertThat(again.getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(again.currentGeneration()).isGreaterThan(own.currentGeneration());
        call(get("/api/lab-tracker/" + redCopy + "/access"), token(cy)).andExpect(status().isForbidden());
    }

    @Test
    void aTeamJoinedWhileItsCopyIsDownStartsItForTheNewMember() throws Exception {
        Room room = lab(null);
        Team red = team();
        User cy = user(Role.MEMBER, null);
        act(room, "lab/start", null, token(facilitator));
        joinLab(room, cy);

        move(cy, red);

        LabTracker redCopy = copies().stream().filter(LabTracker::isTeamCopy).findFirst().orElseThrow();
        assertThat(redCopy.getLabOwner().getId()).isEqualTo(red.getId());
        assertThat(redCopy.getLabStatus()).isEqualTo(LabStatus.ACTIVE);
    }

    @Test
    void aMemberLeavingChangesTheTeamPasswordAndEndsItsSessions() throws Exception {
        Room room = lab(null);
        Team red = team();
        Team blue = team();
        User ana = user(Role.MEMBER, red);
        User bo = user(Role.MEMBER, red);
        act(room, "lab/start", null, token(facilitator));
        String redCopy = joinLab(room, ana).get("trackerId").asText();
        joinLab(room, bo);
        JsonNode before = access(redCopy, bo);
        String username = before.get("username").asText();
        String old = before.get("password").asText();

        move(bo, blue);

        JsonNode after = access(redCopy, ana);
        assertThat(after.get("username").asText()).isEqualTo(username);
        assertThat(after.get("password").asText()).isNotEqualTo(old);
        // The copy no longer takes the old password, and its sessions were ended
        assertThat(hostPasswords.get(username)).isEqualTo(after.get("password").asText()).isNotEqualTo(old);
        assertThat(killed).contains(username);
        assertThat(events(LabAccountService.TEAM_ROTATED, redCopy)).hasSize(1)
                .allSatisfy(event -> assertThat(event.getDetail()).contains(bo.getUsername()).doesNotContain(old));
        call(get("/api/lab-tracker/" + redCopy + "/access"), token(bo)).andExpect(status().isForbidden());

        // Someone joining does not change it
        User cy = user(Role.MEMBER, null);
        move(cy, red);
        inSession(room, cy);
        assertThat(access(redCopy, cy).get("password").asText()).isEqualTo(after.get("password").asText());
    }

    @Test
    void aTeamWithNobodyLeftLosesItsCopy() throws Exception {
        Room room = lab(null);
        Team red = team();
        User ana = user(Role.MEMBER, red);
        act(room, "lab/start", null, token(facilitator));
        String redCopy = joinLab(room, ana).get("trackerId").asText();

        move(ana, null);

        assertThat(labTrackerRepository.findById(redCopy).orElseThrow().getLabStatus()).isEqualTo(LabStatus.STOPPED);
        assertThat(ownCopy(ana).getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(events(CopyOwnershipService.COPY_RELEASED, redCopy)).hasSize(1);
        assertThat(copies().stream().filter(tracker -> tracker.getLabStatus() == LabStatus.ACTIVE)
                .map(LabTracker::getId).collect(Collectors.toSet())).containsExactly(ownCopy(ana).getId());
    }
}
