package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVncTicket;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The terminal relay: one-time, per user, terminals only; frames keep their kind; the agent's close code passes. */
class TerminalRelayHandlerTest {
    private ConsoleSessions sessions;
    private AgentTerminalConnector connector;
    private TerminalRelayHandler handler;
    private final RemoteServer server = RemoteServer.builder().name("lab-1").build();
    private final ConsoleSessions.Terminal terminal = new ConsoleSessions.Terminal("t1", "bastion", "", "su - player");

    @BeforeEach
    void setUp() {
        sessions = new ConsoleSessions();
        connector = mock(AgentTerminalConnector.class);
        RemoteServerService servers = mock(RemoteServerService.class);
        when(servers.findServerById("server-1")).thenReturn(server);
        handler = new TerminalRelayHandler(sessions, servers, connector);
    }

    private WebSocketSession browser(String userId, String id) {
        WebSocketSession session = mock(WebSocketSession.class);
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(userId).build();
        when(session.getPrincipal()).thenReturn(new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_MEMBER"))));
        when(session.getUri()).thenReturn(URI.create("ws://host/amaterasu-rest/socket-handler/terminal/" + id));
        when(session.getId()).thenReturn("ws-" + userId);
        when(session.isOpen()).thenReturn(true);
        return session;
    }

    private void expectRefused(WebSocketSession session) throws Exception {
        ArgumentCaptor<CloseStatus> status = ArgumentCaptor.forClass(CloseStatus.class);
        verify(session).close(status.capture());
        assertThat(status.getValue().getCode()).isEqualTo(ConsoleRelayHandler.CLOSE_NOT_ALLOWED);
        verify(connector, never()).connect(any(), any(), any());
    }

    @Test
    void anotherUserOrASecondUseIsRefused() throws Exception {
        String id = sessions.issueTerminal("alice", "server-1", terminal);
        expectRefused(browserAndConnect("bob", id));
    }

    @Test
    void aVmConsoleTicketDoesNotOpenATerminal() throws Exception {
        String id = sessions.issue("alice", "server-1", 101, new ProxmoxVncTicket("5900", "PVEVNC:t", "root@pam"));
        expectRefused(browserAndConnect("alice", id));
    }

    @Test
    void aTerminalTicketDoesNotOpenAVmConsole() throws Exception {
        String id = sessions.issueTerminal("alice", "server-1", terminal);
        ProxmoxConsoleConnector vnc = mock(ProxmoxConsoleConnector.class);
        RemoteServerService servers = mock(RemoteServerService.class);
        ConsoleRelayHandler console = new ConsoleRelayHandler(sessions, servers, vnc);
        WebSocketSession alice = browser("alice", id);
        console.afterConnectionEstablished(alice);
        verify(vnc, never()).connect(any(), anyInt(), any(), any());
        verify(alice).close(any(CloseStatus.class));
    }

    private WebSocketSession browserAndConnect(String user, String id) throws Exception {
        WebSocketSession session = browser(user, id);
        handler.afterConnectionEstablished(session);
        return session;
    }

    @Test
    void relaysKeystrokesResizeAndOutputKeepingTheirKind() throws Exception {
        String id = sessions.issueTerminal("alice", "server-1", terminal);
        WebSocket upstream = mock(WebSocket.class);
        when(upstream.sendText(anyString(), eq(true))).thenReturn(CompletableFuture.completedFuture(upstream));
        when(upstream.sendBinary(any(), eq(true))).thenReturn(CompletableFuture.completedFuture(upstream));
        when(upstream.sendClose(anyInt(), any())).thenReturn(CompletableFuture.completedFuture(upstream));
        ArgumentCaptor<WebSocket.Listener> listener = ArgumentCaptor.forClass(WebSocket.Listener.class);
        when(connector.connect(eq(server), eq(terminal), listener.capture())).thenReturn(CompletableFuture.completedFuture(upstream));
        WebSocketSession alice = browserAndConnect("alice", id);

        handler.handleMessage(alice, new TextMessage("ls\r"));
        handler.handleMessage(alice, new TextMessage("{\"type\":\"resize\",\"cols\":120,\"rows\":40}"));
        handler.handleMessage(alice, new BinaryMessage(new byte[]{3}));
        verify(upstream, timeout(1000)).sendText("ls\r", true);
        verify(upstream, timeout(1000)).sendText("{\"type\":\"resize\",\"cols\":120,\"rows\":40}", true);
        verify(upstream, timeout(1000)).sendBinary(ByteBuffer.wrap(new byte[]{3}), true);

        listener.getValue().onBinary(upstream, ByteBuffer.wrap("player@bastion:~$ ".getBytes()), true);
        listener.getValue().onText(upstream, "{\"type\": \"exit\",", false);
        listener.getValue().onText(upstream, " \"code\": 0}", true);
        ArgumentCaptor<WebSocketMessage<?>> sent = ArgumentCaptor.forClass(WebSocketMessage.class);
        verify(alice, timeout(1000).times(2)).sendMessage(sent.capture());
        assertThat(sent.getAllValues().get(0)).isInstanceOf(BinaryMessage.class);
        assertThat(sent.getAllValues().get(1)).isInstanceOf(TextMessage.class);
        assertThat(((TextMessage) sent.getAllValues().get(1)).getPayload()).isEqualTo("{\"type\": \"exit\", \"code\": 0}");

        listener.getValue().onClose(upstream, 1000, "");
        ArgumentCaptor<CloseStatus> status = ArgumentCaptor.forClass(CloseStatus.class);
        verify(alice).close(status.capture());
        assertThat(status.getValue().getCode()).isEqualTo(1000);

        handler.afterConnectionClosed(alice, CloseStatus.NORMAL);
        verify(upstream, timeout(1000)).sendClose(WebSocket.NORMAL_CLOSURE, "");
        assertThat(handler.openRelays()).isZero();
    }

    @Test
    void theAgentsCloseCodeReachesTheBrowser() throws Exception {
        String id = sessions.issueTerminal("alice", "server-1", terminal);
        WebSocket upstream = mock(WebSocket.class);
        ArgumentCaptor<WebSocket.Listener> listener = ArgumentCaptor.forClass(WebSocket.Listener.class);
        when(connector.connect(eq(server), eq(terminal), listener.capture())).thenReturn(CompletableFuture.completedFuture(upstream));
        WebSocketSession alice = browserAndConnect("alice", id);

        listener.getValue().onClose(upstream, 4404, "No running container for that service");
        ArgumentCaptor<CloseStatus> status = ArgumentCaptor.forClass(CloseStatus.class);
        verify(alice, times(1)).close(status.capture());
        assertThat(status.getValue().getCode()).isEqualTo(4404);
        assertThat(status.getValue().getReason()).contains("No running container");
    }

    @Test
    void tellsTheBrowserWhenTheAgentRefuses() throws Exception {
        String id = sessions.issueTerminal("alice", "server-1", terminal);
        when(connector.connect(any(), any(), any())).thenReturn(CompletableFuture.failedFuture(new java.io.IOException("401")));
        WebSocketSession alice = browserAndConnect("alice", id);

        ArgumentCaptor<CloseStatus> status = ArgumentCaptor.forClass(CloseStatus.class);
        verify(alice, timeout(1000)).close(status.capture());
        assertThat(status.getValue().getCode()).isEqualTo(ConsoleRelayHandler.CLOSE_UPSTREAM);
        assertThat(status.getValue().getReason()).isEqualTo("The terminal couldn't open. Try again.");
    }

    @Test
    void keystrokesCountAsActivityInTheTerminalsCopy() throws Exception {
        List<String> touched = new java.util.ArrayList<>();
        RemoteServerService servers = mock(RemoteServerService.class);
        when(servers.findServerById("server-1")).thenReturn(server);
        TerminalRelayHandler relay = new TerminalRelayHandler(sessions, servers, connector, touched::add);
        when(connector.connect(eq(server), eq(terminal), any())).thenReturn(new CompletableFuture<>());
        WebSocketSession alice = browser("alice", sessions.issueTerminal("alice", "server-1", terminal));
        relay.afterConnectionEstablished(alice);

        relay.handleMessage(alice, new TextMessage("ls\r"));

        assertThat(touched).containsExactly("t1");
    }

    @Test
    void anAgentThatTakesNoInputClosesTheTerminalInsteadOfQueuingWithoutEnd() throws Exception {
        String id = sessions.issueTerminal("alice", "server-1", terminal);
        WebSocket upstream = mock(WebSocket.class);
        when(upstream.sendBinary(any(), eq(true))).thenReturn(new CompletableFuture<>());
        when(upstream.sendClose(anyInt(), any())).thenReturn(new CompletableFuture<>());
        when(connector.connect(eq(server), eq(terminal), any())).thenReturn(CompletableFuture.completedFuture(upstream));
        WebSocketSession alice = browserAndConnect("alice", id);

        byte[] chunk = new byte[64 * 1024];
        for (int i = 0; i < TerminalRelayHandler.UPSTREAM_BUFFER_LIMIT_BYTES / chunk.length + 1; i++) {
            handler.handleMessage(alice, new BinaryMessage(chunk));
        }

        ArgumentCaptor<CloseStatus> status = ArgumentCaptor.forClass(CloseStatus.class);
        verify(alice, timeout(1000)).close(status.capture());
        assertThat(status.getValue().getCode()).isEqualTo(ConsoleRelayHandler.CLOSE_UPSTREAM);
        assertThat(status.getValue().getReason()).contains("stopped taking input");
    }
}
