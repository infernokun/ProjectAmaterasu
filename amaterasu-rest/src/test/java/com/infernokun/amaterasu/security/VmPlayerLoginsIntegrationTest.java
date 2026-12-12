package com.infernokun.amaterasu.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabAccount;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabAccountState;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.repositories.lab.LabAccountRepository;
import com.infernokun.amaterasu.services.accounts.LabAccountService;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.UserService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Managed logins on VM copies (through the Proxmox guest agent) and on both halves of a mixed copy: a team copy's one
 * team login, with the same name and password everywhere, made when the VMs' agents answer, made again on a fresh
 * deployment and given a new password everywhere when a member leaves.
 */
@SpringBootTest
@AutoConfigureMockMvc
class VmPlayerLoginsIntegrationTest extends IntegrationSupport {
    private static final String SHARED = "a7mq-x3vt-9hwp-r2nd";
    private static final String COMPOSE = """
            services:
              bastion:
                image: amaterasu-labs/lateral-trail-bastion:1.1
                labels:
                  amaterasu.bastion: "true"
                  amaterasu.accounts: "true"
            """;

    /** One command a VM's guest agent was asked to run, with what went to its stdin. */
    record Exec(int vmid, List<String> command, String stdin) {
        String action() {
            int script = command.indexOf(command.stream().filter(part -> part.contains("amaterasu-account")).findFirst().orElseThrow());
            return command.get(script + 1);
        }

        String username() {
            return command.get(command.indexOf(action()) + 1);
        }
    }

    record AgentCall(String action, String username, String password) {
    }

    @MockitoBean ProxmoxService proxmox;
    @MockitoBean AgentDockerClient agent;
    @Autowired AESUtil aesUtil;
    @Autowired LabAccountRepository accounts;
    @Autowired LabAccountService labAccountService;
    @Autowired UserService userService;

    private final List<Exec> execs = new CopyOnWriteArrayList<>();
    private final List<AgentCall> agentCalls = new CopyOnWriteArrayList<>();
    private ListAppender<ILoggingEvent> logs;
    private RemoteServer node;
    private Team red;
    private Team blue;
    /** Running labs whose session every player joins on getting a token. */
    private final List<Room> running = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(proxmox.guestExec(any(), anyInt(), anyList(), nullable(String.class), any())).thenAnswer(call -> {
            execs.add(new Exec(call.getArgument(1), List.copyOf(call.<List<String>>getArgument(2)), call.getArgument(3)));
            return new ProxmoxService.GuestRun(0, "ready\n", "");
        });
        when(agent.accounts(any(), any(), anyString(), anyString(), nullable(String.class), nullable(String.class)))
                .thenAnswer(call -> {
                    agentCalls.add(new AgentCall(call.getArgument(2), call.getArgument(3), call.getArgument(4)));
                    return List.of(new AgentDockerClient.AccountResult("bastion", true, 0, "ok"));
                });
        node = server(ServerType.PROXMOX, true);
        red = team();
        blue = team();
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    private static ProxmoxVM vm(int vmid, String name, boolean bastion, boolean accounts, boolean windows) {
        ProxmoxVM vm = ProxmoxVM.builder().vmid(vmid).name(name).status("running").guestAgent(true).ready(true)
                .accounts(accounts).windows(windows).ciuser("player").build();
        if (bastion) {
            vm.setRole(ProxmoxVM.BASTION);
            vm.setAccessAddress("192.168.10.61");
            vm.setLabSubnet("10.30.0.0/24");
        }
        return vm;
    }

    /** A running lab with a copy per team using the environment. */
    private void runs(Lab lab) {
        running.add(roomRepository.save(Room.builder().name(unique("room")).environment(lab)
                .environmentMode(EnvironmentMode.PER_TEAM).teamMode(TeamMode.SITE).labState(LabRunState.RUNNING).build()));
    }

    @Override
    String token(User user) throws Exception {
        running.forEach(room -> inSession(roomRepository.findById(room.getId()).orElseThrow(), user));
        return super.token(user);
    }

    /** windows-triage: the Linux jump box and the Windows server both take logins. */
    private LabTracker vmCopy(Team owner) {
        Lab lab = lab(LabType.VIRTUAL_MACHINE, true);
        runs(lab);
        LabTracker tracker = tracker(lab, owner, LabStatus.ACTIVE, node);
        tracker.setVms(new ArrayList<>(List.of(vm(301, "pmg-jump", true, true, false), vm(302, "pmg-fs01", false, true, true))));
        tracker.setAccessPassword(aesUtil.encrypt(SHARED));
        tracker.newDeployment();
        return labTrackerRepository.save(tracker);
    }

    /** lateral-trail: the bastion container and the Windows VM take logins. */
    private LabTracker mixedCopy(Team owner) {
        Lab lab = lab(LabType.MIXED, true);
        lab.setComposeContent(COMPOSE);
        lab = labRepository.save(lab);
        runs(lab);
        RemoteServer docker = server(ServerType.DOCKER_HOST, true);
        docker.setDockerConnection(DockerConnection.AGENT);
        docker = remoteServerRepository.save(docker);
        LabTracker tracker = tracker(lab, owner, LabStatus.ACTIVE, node);
        tracker.setPeerServer(docker);
        tracker.setVms(new ArrayList<>(List.of(vm(401, "cwa-fs01", false, true, true))));
        DockerServiceInfo bastion = new DockerServiceInfo();
        bastion.setName("copy-bastion-1");
        bastion.setService("bastion");
        bastion.setState("running");
        tracker.setServices(new ArrayList<>(List.of(bastion)));
        tracker.setDockerBastion(new DockerBastion("bastion", "192.168.20.11", 22004, "10.40.0.0/24", "player"));
        tracker.setAccessPassword(aesUtil.encrypt(SHARED));
        tracker.newDeployment();
        tracker.noteContainers("bastion:first");
        return labTrackerRepository.save(tracker);
    }

    private JsonNode access(LabTracker tracker, String token) throws Exception {
        return data(call(get("/api/lab-tracker/" + tracker.getId() + "/access"), token).andExpect(status().isOk()).andReturn());
    }

    private LabAccount account(LabTracker tracker, Team team) {
        return accounts.findByTrackerIdAndUserId(tracker.getId(), LabAccountService.TEAM_KEY + team.getId()).orElseThrow();
    }

    private List<Exec> execs(String action) {
        return execs.stream().filter(exec -> exec.action().equals(action)).toList();
    }

    private void assertNoPasswordLogged(String password) {
        assertThat(logs.list).noneMatch(event -> event.getFormattedMessage().contains(password));
    }

    @Test
    void aPlayerGetsTheSameLoginOnTheJumpBoxAndTheWindowsServer() throws Exception {
        LabTracker copy = vmCopy(red);
        User ana = user(Role.MEMBER, red);

        JsonNode login = access(copy, token(ana));

        assertThat(login.get("personal").asBoolean()).isTrue();
        assertThat(login.get("address").asText()).isEqualTo("192.168.10.61");
        assertThat(login.get("port").asInt()).isEqualTo(22);
        assertThat(login.get("labSubnet").asText()).isEqualTo("10.30.0.0/24");
        String username = login.get("username").asText();
        String password = login.get("password").asText();
        assertThat(password).isNotEqualTo(SHARED);
        assertThat(execs("add")).extracting(Exec::vmid).containsExactlyInAnyOrder(301, 302);
        assertThat(execs("add")).allSatisfy(exec -> {
            assertThat(exec.username()).isEqualTo(username);
            assertThat(exec.stdin()).isEqualTo(password + "\n");
            assertThat(exec.command()).noneMatch(part -> part.contains(password)).contains("team");
        });
        assertThat(call(get("/api/lab-tracker/" + copy.getId()), token(ana)).andReturn().getResponse()
                .getContentAsString()).contains("\"teamLogin\":true").doesNotContain(password);
        assertNoPasswordLogged(password);
    }

    @Test
    void windowsNamesStayWithinTwentyCharacters() throws Exception {
        Team longName = teamRepository.save(Team.builder().name("Analysts-" + "x".repeat(30)).build());
        LabTracker copy = vmCopy(longName);
        User member = user(Role.MEMBER, longName);
        token(member);

        assertThat(labAccountService.ensure(copy, member).username())
                .hasSizeLessThanOrEqualTo(20).startsWith("t-analysts-x");
    }

    @Test
    void staffKeepTheTemplatesSharedLogin() throws Exception {
        LabTracker copy = vmCopy(red);
        JsonNode login = access(copy, admin());
        assertThat(login.get("username").asText()).isEqualTo("player");
        assertThat(login.get("password").asText()).isEqualTo(SHARED);
        assertThat(login.get("personal").asBoolean()).isFalse();
        assertThat(execs).isEmpty();
    }

    @Test
    void templatesWithoutTheTagKeepTheSharedLogin() throws Exception {
        LabTracker copy = vmCopy(red);
        copy.getVms().forEach(vm -> vm.setAccounts(false));
        copy = labTrackerRepository.save(copy);
        JsonNode login = access(copy, token(user(Role.MEMBER, red)));
        assertThat(login.get("username").asText()).isEqualTo("player");
        assertThat(login.get("personal").asBoolean()).isFalse();
        assertThat(execs).isEmpty();
    }

    @Test
    void aWindowsServerStillBootingGetsTheLoginOnceItIsUp() throws Exception {
        LabTracker copy = vmCopy(red);
        copy.getVms().get(1).setReady(false);
        copy = labTrackerRepository.save(copy);
        String token = token(user(Role.MEMBER, red));

        String body = call(get("/api/lab-tracker/" + copy.getId() + "/access"), token).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("Your login works on the machines that are up now; pmg-fs01 is still starting up")
                .doesNotContain("302");
        JsonNode first = access(copy, token);
        String password = first.get("password").asText();
        assertThat(first.get("personal").asBoolean()).isTrue();
        assertThat(first.get("waiting").asText()).contains("pmg-fs01 is still starting up");
        // Asked twice before the server is up: the jump box is not asked again
        assertThat(execs("add")).extracting(Exec::vmid).containsExactly(301);
        assertThat(account(copy, red).isApplied()).isFalse();

        LabTracker booted = labTrackerRepository.findById(copy.getId()).orElseThrow();
        booted.getVms().get(1).setReady(true);
        labTrackerRepository.save(booted);
        labAccountService.sync(copy.getId());

        assertThat(execs("add")).filteredOn(exec -> exec.vmid() == 302).singleElement()
                .satisfies(exec -> assertThat(exec.stdin()).isEqualTo(password + "\n"));
        assertThat(account(copy, red).isApplied()).isTrue();
        JsonNode after = access(copy, token);
        assertThat(after.get("password").asText()).isEqualTo(password);
        assertThat(after.get("waiting").isNull()).isTrue();
    }

    @Test
    void noMachineUpYetHoldsTheFirstLoginBack() throws Exception {
        LabTracker copy = vmCopy(red);
        copy.getVms().forEach(vm -> vm.setReady(false));
        copy = labTrackerRepository.save(copy);

        String body = call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(user(Role.MEMBER, red)))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("pmg-jump, pmg-fs01 are still starting up");
        assertThat(execs).isEmpty();
    }

    @Test
    void aLockReachesTheMachinesThatAreUpAndTheRestWhenTheyStart() throws Exception {
        Lab lab = lab(LabType.VIRTUAL_MACHINE, true);
        Room room = roomRepository.save(Room.builder().name(unique("room")).environment(lab)
                .environmentMode(EnvironmentMode.SHARED).teamMode(TeamMode.SITE).labState(LabRunState.RUNNING).build());
        running.add(room);
        LabTracker copy = LabTracker.builder().labStarted(lab).roomId(room.getId()).labStatus(LabStatus.ACTIVE)
                .remoteServer(node).build();
        copy.setVms(new ArrayList<>(List.of(vm(321, "pmg-jump", true, true, false), vm(322, "pmg-fs01", false, true, true))));
        copy.getVms().get(1).setReady(false);
        copy.setAccessPassword(aesUtil.encrypt(SHARED));
        copy.newDeployment();
        copy = labTrackerRepository.save(copy);
        User ana = user(Role.MEMBER, red);
        join(ana, room);

        JsonNode login = access(copy, token(ana));
        assertThat(login.get("waiting").asText()).contains("pmg-fs01");
        assertThat(execs("add")).extracting(Exec::vmid).containsExactly(321);

        send(put("/api/room/" + room.getId() + "/manage/players/" + ana.getId() + "/status"),
                Map.of("status", "KICKED", "reason", "Shared answers"), admin()).andExpect(status().isOk());
        LabAccount locked = accounts.findByTrackerIdAndUserId(copy.getId(), ana.getId()).orElseThrow();
        assertThat(locked.getState()).isEqualTo(LabAccountState.LOCKED);
        assertThat(locked.isApplied()).isFalse();
        assertThat(execs("lock")).extracting(Exec::vmid).containsExactly(321);

        LabTracker booted = labTrackerRepository.findById(copy.getId()).orElseThrow();
        booted.getVms().get(1).setReady(true);
        labTrackerRepository.save(booted);
        labAccountService.sync(copy.getId());
        assertThat(execs("lock")).extracting(Exec::vmid).containsExactly(321, 321, 322);
        assertThat(accounts.findByTrackerIdAndUserId(copy.getId(), ana.getId()).orElseThrow().isApplied()).isTrue();
        assertThat(execs("add")).extracting(Exec::vmid).containsExactly(321);
    }

    @Test
    void aFreshDeploymentMakesTheLoginAgainOnTheNewVms() throws Exception {
        LabTracker copy = vmCopy(red);
        User ana = user(Role.MEMBER, red);
        JsonNode before = access(copy, token(ana));

        LabTracker redeployed = labTrackerRepository.findById(copy.getId()).orElseThrow();
        redeployed.setVms(new ArrayList<>(List.of(vm(311, "pmg-jump", true, true, false), vm(312, "pmg-fs01", false, true, true))));
        redeployed.newDeployment();
        labTrackerRepository.save(redeployed);
        labAccountService.sync(copy.getId());

        assertThat(execs("add")).extracting(Exec::vmid).containsExactlyInAnyOrder(301, 302, 311, 312);
        assertThat(execs("add")).extracting(Exec::stdin).containsOnly(before.get("password").asText() + "\n");
        assertThat(account(copy, red).getGeneration()).isEqualTo(redeployed.currentGeneration());
    }

    @Test
    void aMemberLeavingChangesThePasswordOnEveryVmAndEndsItsSessions() throws Exception {
        LabTracker redCopy = vmCopy(red);
        vmCopy(blue);
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        JsonNode before = access(redCopy, token(ana));
        String username = before.get("username").asText();

        userService.updateUserTeam(ana.getId(), blue.getId());

        String password = access(redCopy, token(bob)).get("password").asText();
        assertThat(password).isNotEqualTo(before.get("password").asText());
        assertThat(execs("add")).filteredOn(exec -> exec.stdin().equals(password + "\n")).extracting(Exec::vmid)
                .containsExactlyInAnyOrder(301, 302);
        assertThat(execs("kill")).extracting(Exec::vmid).containsExactlyInAnyOrder(301, 302);
        assertThat(execs("kill")).allSatisfy(exec -> {
            assertThat(exec.username()).isEqualTo(username);
            assertThat(exec.stdin()).isNull();
        });
        call(get("/api/lab-tracker/" + redCopy.getId() + "/access"), token(ana)).andExpect(status().isForbidden());
        assertNoPasswordLogged(password);
    }

    @Test
    void aNewPasswordWaitingForABootingVmIsMadeByTheSweep() throws Exception {
        LabTracker copy = vmCopy(red);
        User ana = user(Role.MEMBER, red);
        User bob = user(Role.MEMBER, red);
        access(copy, token(ana));
        LabTracker booting = labTrackerRepository.findById(copy.getId()).orElseThrow();
        booting.getVms().get(1).setReady(false);
        labTrackerRepository.save(booting);

        userService.updateUserTeam(ana.getId(), blue.getId());
        assertThat(execs("kill")).isEmpty();
        assertThat(account(copy, red).isApplied()).isFalse();

        LabTracker booted = labTrackerRepository.findById(copy.getId()).orElseThrow();
        booted.getVms().get(1).setReady(true);
        labTrackerRepository.save(booted);
        labAccountService.sweep();
        String password = access(copy, token(bob)).get("password").asText();
        assertThat(execs("add")).filteredOn(exec -> exec.stdin().equals(password + "\n")).extracting(Exec::vmid)
                .containsExactlyInAnyOrder(301, 302);
        assertThat(account(copy, red).isApplied()).isTrue();
    }

    @Test
    void aMixedCopyMakesTheLoginOnTheBastionContainerAndTheWindowsVm() throws Exception {
        LabTracker copy = mixedCopy(red);
        User ana = user(Role.MEMBER, red);

        JsonNode login = access(copy, token(ana));

        String username = login.get("username").asText();
        String password = login.get("password").asText();
        assertThat(login.get("personal").asBoolean()).isTrue();
        assertThat(login.get("port").asInt()).isEqualTo(22004);
        assertThat(agentCalls).containsExactly(new AgentCall("add", username, password));
        assertThat(execs("add")).singleElement().satisfies(exec -> {
            assertThat(exec.vmid()).isEqualTo(401);
            assertThat(exec.username()).isEqualTo(username);
            assertThat(exec.stdin()).isEqualTo(password + "\n");
        });

        user(Role.MEMBER, red);
        userService.updateUserTeam(ana.getId(), blue.getId());
        assertThat(agentCalls).extracting(AgentCall::action).containsExactly("add", "add", "kill");
        assertThat(execs("kill")).extracting(Exec::vmid).containsExactly(401);
        assertNoPasswordLogged(password);
    }

    @Test
    void aMixedCopyWithoutTheContainerLabelStillGivesTheWindowsVmLogins() throws Exception {
        LabTracker copy = mixedCopy(red);
        copy.getLabStarted().setComposeContent(COMPOSE.replace("      amaterasu.accounts: \"true\"\n", ""));
        labRepository.save(copy.getLabStarted());
        User ana = user(Role.MEMBER, red);

        assertThat(access(copy, token(ana)).get("personal").asBoolean()).isTrue();
        assertThat(agentCalls).isEmpty();
        assertThat(execs("add")).extracting(Exec::vmid).containsExactly(401);
    }

    @Test
    void aFailedVmMakesTheAccessABadGatewayAndNothingIsApplied() throws Exception {
        LabTracker copy = mixedCopy(red);
        when(proxmox.guestExec(any(), anyInt(), anyList(), nullable(String.class), any()))
                .thenReturn(new ProxmoxService.GuestRun(1, "", "amaterasu-account: no group team\r\n"));
        User ana = user(Role.MEMBER, red);

        String body = call(get("/api/lab-tracker/" + copy.getId() + "/access"), token(ana))
                .andExpect(status().isBadGateway()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("cwa-fs01").contains("no group team");
        assertThat(account(copy, red).isApplied()).isFalse();
    }
}
