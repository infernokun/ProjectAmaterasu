package com.infernokun.amaterasu.security;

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
import com.infernokun.amaterasu.services.metrics.AmaterasuMetrics;
import com.infernokun.amaterasu.services.metrics.StateMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.TestSocketUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Its own database, so every count below is this test's
        "spring.datasource.url=jdbc:h2:mem:metrics;DB_CLOSE_DELAY=-1",
        "management.endpoints.web.exposure.include=health,prometheus",
        // No Redis in CI; its indicator would make health 503
        "management.health.redis.enabled=false"})
@AutoConfigureMockMvc
// Spring Boot tests turn metrics export off unless asked
@AutoConfigureObservability(tracing = false)
class MetricsIntegrationTest extends IntegrationSupport {
    static final int MANAGEMENT_PORT = TestSocketUtils.findAvailableTcpPort();

    @DynamicPropertySource
    static void managementPort(DynamicPropertyRegistry registry) {
        registry.add("management.server.port", () -> MANAGEMENT_PORT);
    }

    @LocalServerPort int port;
    @Value("${server.servlet.context-path:}") String contextPath;
    @Autowired StateMetrics stateMetrics;
    @Autowired AmaterasuMetrics metrics;

    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> fetch(String url, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    String scrape() throws Exception {
        HttpResponse<String> response = fetch("http://localhost:" + MANAGEMENT_PORT + "/actuator/prometheus", null);
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    @Test
    void theManagementPortServesTheEventsStateAndTheApiPortDoesNot() throws Exception {
        RemoteServer pve = server(ServerType.PROXMOX, true);
        RemoteServer dock = server(ServerType.DOCKER_HOST, false);
        Lab environment = lab(LabType.VIRTUAL_MACHINE, true);
        Team team = team();
        User player = user(Role.MEMBER, team);
        User author = user(Role.CREATOR, null);
        Room room = roomRepository.save(Room.builder().name(unique("room")).environment(environment)
                .environmentMode(EnvironmentMode.PER_TEAM).labState(LabRunState.RUNNING).published(true)
                .answersPerMinute(0).build());
        join(player, room);
        labSessionService.record(room, player, team);

        LabTracker teamCopy = tracker(environment, team, LabStatus.ACTIVE, pve);
        teamCopy.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(4101).status("running").build())));
        labTrackerRepository.save(teamCopy);
        LabTracker testCopy = labTrackerRepository.save(LabTracker.builder().labStarted(environment).labStatus(LabStatus.PAUSED)
                .remoteServer(dock).testRoomId(room.getId()).testerUserId(author.getId()).build());

        CTFEntity question = challenge(room, "First flag", null, 0);
        Flag flag = new Flag();
        flag.setFlag("right");
        flag.setCtfEntity(question);
        question.setFlags(new ArrayList<>(List.of(flag)));
        ctfEntityRepository.save(question);
        String playerToken = token(player);
        send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", question.getId(), "flag", "wrong"), playerToken)
                .andExpect(status().isOk());
        send(post("/api/answer"), Map.of("roomId", room.getId(), "questionId", question.getId(), "flag", "right"), playerToken)
                .andExpect(status().isOk());
        call(get("/api/team/mine"), playerToken);
        metrics.labStart(environment, pve, LabStatus.ACTIVE, true, false, Instant.now().minusSeconds(42));

        stateMetrics.refresh();
        String body = scrape();
        String lab = room.getName();

        assertThat(body).containsPattern("amaterasu_build_info\\{commit=\"unknown\",version=\"[^\"]+\"} 1");
        assertThat(body).contains("amaterasu_server_up{server=\"" + pve.getName() + "\",type=\"proxmox\"} 1.0");
        assertThat(body).contains("amaterasu_server_up{server=\"" + dock.getName() + "\",type=\"docker\"} 0.0");
        assertThat(body).contains("amaterasu_labs{published=\"true\",run_state=\"RUNNING\"} 1.0");
        assertThat(body).contains("amaterasu_labs{published=\"false\",run_state=\"PAUSED\"} 0.0");
        assertThat(body).contains("amaterasu_lab_info{environment=\"" + environment.getName() + "\",lab=\"" + lab
                + "\",published=\"true\",run_state=\"RUNNING\"} 1");
        assertThat(body).contains("amaterasu_lab_copies{environment=\"" + environment.getName() + "\",lab=\"" + lab
                + "\",server=\"" + pve.getName() + "\",state=\"RUNNING\",test=\"false\"} 1.0");
        assertThat(body).contains("amaterasu_lab_copies{environment=\"" + environment.getName() + "\",lab=\"" + lab
                + "\",server=\"" + dock.getName() + "\",state=\"PAUSED\",test=\"true\"} 1.0");
        assertThat(body).contains("amaterasu_lab_copy_info{copy=\"" + teamCopy.getId() + "\",environment=\"" + environment.getName()
                + "\",kind=\"team\",lab=\"" + lab + "\",server=\"" + pve.getName() + "\",state=\"RUNNING\",team=\""
                + team.getName() + "\",test=\"false\"} 1");
        assertThat(body).contains("amaterasu_lab_copy_info{copy=\"" + testCopy.getId() + "\",environment=\"" + environment.getName()
                + "\",kind=\"test\",lab=\"" + lab + "\",server=\"" + dock.getName() + "\",state=\"PAUSED\",team=\"\",test=\"true\"} 1");
        assertThat(body).contains("amaterasu_lab_copy_vm_info{copy=\"" + teamCopy.getId() + "\",lab=\"" + lab + "\",server=\""
                + pve.getName() + "\",vmid=\"4101\"} 1");
        assertThat(body).contains("amaterasu_lab_players{lab=\"" + lab + "\"} 1.0");
        assertThat(body).contains("amaterasu_lab_teams{lab=\"" + lab + "\"} 1.0");
        assertThat(body).contains("amaterasu_sessions_active 1.0");
        assertThat(body).contains("amaterasu_team_points{lab=\"" + lab + "\",team=\"" + team.getName() + "\"} 100.0");
        assertThat(body).contains("amaterasu_users{role=\"CREATOR\"} 1.0");
        assertThat(body).contains("amaterasu_users{role=\"MEMBER\"} 1.0");
        assertThat(body).containsPattern("amaterasu_teams \\d+\\.0");
        assertThat(body).contains("amaterasu_players_active{role=\"MEMBER\"} 1.0");
        assertThat(body).contains("amaterasu_answers_total{lab=\"" + lab + "\",result=\"correct\",test=\"false\"} 1.0");
        assertThat(body).contains("amaterasu_answers_total{lab=\"" + lab + "\",result=\"incorrect\",test=\"false\"} 1.0");
        assertThat(body).contains("amaterasu_lab_start_seconds_bucket{environment=\"" + environment.getName()
                + "\",kind=\"fresh\",result=\"ready\",server=\"" + pve.getName() + "\",test=\"false\",le=\"45.0\"} 1");
        assertThat(body).contains("amaterasu_lab_start_seconds_count{environment=\"" + environment.getName()
                + "\",kind=\"fresh\",result=\"ready\",server=\"" + pve.getName() + "\",test=\"false\"} 1");
        // Nothing about who: no usernames or flags in any label
        assertThat(body).doesNotContain(player.getUsername()).doesNotContain("\"right\"");

        assertThat(fetch("http://localhost:" + MANAGEMENT_PORT + "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(fetch("http://localhost:" + MANAGEMENT_PORT + "/actuator/env", null).statusCode()).isIn(403, 404);

        String api = "http://localhost:" + port + contextPath;
        HttpResponse<String> anonymous = fetch(api + "/actuator/prometheus", null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        HttpResponse<String> asAdmin = fetch(api + "/actuator/prometheus", admin());
        assertThat(asAdmin.statusCode()).isEqualTo(404);
        assertThat(asAdmin.body()).doesNotContain("amaterasu_");
        assertThat(fetch(api + "/health", null).statusCode()).isEqualTo(200);
    }

    @Test
    void stoppedCopiesAreCountedButNotListedAndARefreshDropsGoneSeries() throws Exception {
        RemoteServer pve = server(ServerType.PROXMOX, true);
        Lab environment = lab(LabType.VIRTUAL_MACHINE, true);
        Team team = team();
        LabTracker stopped = tracker(environment, team, LabStatus.STOPPED, pve);
        LabTracker failed = tracker(environment, team(), LabStatus.FAILED, pve);

        stateMetrics.refresh();
        String body = scrape();
        assertThat(body).contains("amaterasu_lab_copies{environment=\"" + environment.getName() + "\",lab=\"\",server=\""
                + pve.getName() + "\",state=\"STOPPED\",test=\"false\"} 1.0");
        assertThat(body).doesNotContain("copy=\"" + stopped.getId() + "\"");
        assertThat(body).contains("copy=\"" + failed.getId() + "\"");

        failed.setLabStatus(LabStatus.DELETED);
        labTrackerRepository.save(failed);
        stateMetrics.refresh();
        assertThat(scrape()).doesNotContain("copy=\"" + failed.getId() + "\"");
    }
}
