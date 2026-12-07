package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import com.infernokun.amaterasu.utils.AESUtil;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A Docker copy with a bastion through a real agent: the per-copy password logs in over SSH on the published
 * port, and a browser terminal through the relay lands in the bastion as its user. Runs only with AMATERASU_AGENT
 * (host:port) and AMATERASU_AGENT_TOKEN set, an agent with AGENT_PLAYER_ADDRESS, and amaterasu-labs/bastion:1.0
 * (or AMATERASU_LIVE_BASTION_IMAGE) on that host.
 */
@EnabledIfEnvironmentVariable(named = "AMATERASU_AGENT", matches = ".+")
class TerminalRelayLiveTest {
    private static final String IMAGE = System.getenv().getOrDefault("AMATERASU_LIVE_BASTION_IMAGE", "amaterasu-labs/bastion:1.0");
    private static final String COMPOSE = """
            services:
              bastion:
                image: %s
                labels:
                  amaterasu.bastion: "true"
                networks: [lab]
            networks:
              lab: {}
            """.formatted(IMAGE);

    private final AESUtil aes = mock(AESUtil.class);
    private final AgentDockerClient client = new AgentDockerClient(aes);
    private final RemoteServer server = server();
    private final LabTracker tracker = tracker();

    private static RemoteServer server() {
        String[] address = System.getenv("AMATERASU_AGENT").split(":");
        RemoteServer server = RemoteServer.builder().name("live-agent").ipAddress(address[0]).port(Integer.parseInt(address[1]))
                .serverType(ServerType.DOCKER_HOST).dockerConnection(DockerConnection.AGENT)
                .apiToken(System.getenv("AMATERASU_AGENT_TOKEN")).build();
        return server;
    }

    private static LabTracker tracker() {
        LabTracker tracker = LabTracker.builder()
                .labStarted(Lab.builder().name("Live bastion").labType(LabType.DOCKER_COMPOSE).composeContent(COMPOSE).build()).build();
        tracker.setId("amaterasu-it-term-" + UUID.randomUUID().toString().substring(0, 8));
        return tracker;
    }

    @AfterEach
    void removeCopy() {
        client.teardown(tracker, server);
    }

    @Test
    void theBastionTakesItsPasswordOverSshAndTheTerminalThroughTheRelay() throws Exception {
        when(aes.encrypt(anyString())).thenAnswer(call -> "enc:" + call.getArgument(0));
        when(aes.decrypt(startsWith("enc:"))).thenAnswer(call -> ((String) call.getArgument(0)).substring(4));

        LabActionResult started = client.start(tracker, server, COMPOSE);
        assertThat(started.isSuccessful()).as(started.getOutput()).isTrue();
        assertThat(tracker.getDockerBastion()).as("the agent needs AGENT_PLAYER_ADDRESS").isNotNull();
        assertThat(tracker.getDockerBastion().labSubnet()).isNotBlank();
        String password = aes.decrypt(tracker.getAccessPassword());

        assertThat(ssh(tracker.getDockerBastion().accessAddress(), tracker.getDockerBastion().accessPort(), "player", password,
                "id -un; ip -4 -o addr show | wc -l")).startsWith("player\n");

        ConsoleSessions sessions = new ConsoleSessions();
        RemoteServerService servers = mock(RemoteServerService.class);
        when(servers.findServerById("server-1")).thenReturn(server);
        TerminalRelayHandler handler = new TerminalRelayHandler(sessions, servers, new AgentTerminalConnector(client));
        String id = sessions.issueTerminal("alice", "server-1",
                new ConsoleSessions.Terminal(tracker.getId(), "bastion", "", "su - player"));

        ByteArrayOutputStream screen = new ByteArrayOutputStream();
        CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession browser = mock(WebSocketSession.class);
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("alice").build();
        when(browser.getPrincipal()).thenReturn(new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_MEMBER"))));
        when(browser.getUri()).thenReturn(URI.create("ws://host/socket-handler/terminal/" + id));
        when(browser.getId()).thenReturn("ws-alice");
        when(browser.isOpen()).thenAnswer(call -> !closed.isDone());
        doAnswer(call -> {
            if (call.getArgument(0) instanceof BinaryMessage binary) {
                ByteBuffer payload = binary.getPayload();
                byte[] bytes = new byte[payload.remaining()];
                payload.get(bytes);
                synchronized (screen) {
                    screen.write(bytes);
                }
            }
            return null;
        }).when(browser).sendMessage(any());
        doAnswer(call -> closed.complete(call.getArgument(0))).when(browser).close(any(CloseStatus.class));

        handler.afterConnectionEstablished(browser);
        handler.handleMessage(browser, new TextMessage("{\"type\":\"resize\",\"cols\":100,\"rows\":30}"));
        // As a person would: the shell is up and the agent's second resize has landed before the first keystroke
        Thread.sleep(1500);
        handler.handleMessage(browser, new TextMessage("echo \"who=$(id -un) home=$(pwd) cols=$(stty size)\"; exit\r"));
        CloseStatus status = closed.get(30, TimeUnit.SECONDS);
        handler.afterConnectionClosed(browser, status);

        String output;
        synchronized (screen) {
            output = screen.toString(StandardCharsets.UTF_8);
        }
        assertThat(status.getCode()).as(output).isEqualTo(1000);
        assertThat(output).contains("who=player home=/home/player cols=30 100");
    }

    private static String ssh(String host, int port, String user, String password, String command) throws Exception {
        Session session;
        // sshd answers about a second after the container starts; a failed session cannot be reused
        for (int attempt = 0; ; attempt++) {
            session = new JSch().getSession(user, host, port);
            session.setPassword(password);
            session.setConfig("StrictHostKeyChecking", "no");
            try {
                session.connect(5000);
                break;
            } catch (com.jcraft.jsch.JSchException e) {
                if (attempt >= 10) {
                    throw e;
                }
                Thread.sleep(1000);
            }
        }
        try {
            ChannelExec channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(command);
            InputStream out = channel.getInputStream();
            channel.connect(5000);
            String text = new String(out.readAllBytes(), StandardCharsets.UTF_8);
            channel.disconnect();
            return text;
        } finally {
            session.disconnect();
        }
    }
}
