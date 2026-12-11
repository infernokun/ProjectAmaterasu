package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Relays a browser terminal to the Docker agent's exec websocket. Frames keep their kind: keystrokes and
 * {"type": "resize"} go up as text, terminal output comes down as binary and the agent's {"type": "exit"} as
 * text. The agent's close code reaches the browser (4404 no container, 4500 exec failed). The session id in
 * the path must be one the API just issued to the same user.
 */
@Slf4j
public class TerminalRelayHandler extends AbstractWebSocketHandler {
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private static final int SEND_BUFFER_LIMIT_BYTES = 4 * 1024 * 1024;
    /** Keystrokes waiting for the agent to take them; past this the terminal is closed instead of queuing more. */
    static final int UPSTREAM_BUFFER_LIMIT_BYTES = 1024 * 1024;

    private final ConsoleSessions consoleSessions;
    private final RemoteServerService remoteServerService;
    private final AgentTerminalConnector connector;
    private final Map<String, Relay> relays = new ConcurrentHashMap<>();
    private final Consumer<String> activity;
    /** The copy each open browser socket works in, by session id. */
    private final Map<String, String> copies = new ConcurrentHashMap<>();

    public TerminalRelayHandler(ConsoleSessions consoleSessions, RemoteServerService remoteServerService,
                                AgentTerminalConnector connector) {
        this(consoleSessions, remoteServerService, connector, trackerId -> { });
    }

    /** {@code activity} hears the copy's tracker id whenever the browser sends something. */
    public TerminalRelayHandler(ConsoleSessions consoleSessions, RemoteServerService remoteServerService,
                                AgentTerminalConnector connector, Consumer<String> activity) {
        this.consoleSessions = consoleSessions;
        this.remoteServerService = remoteServerService;
        this.connector = connector;
        this.activity = activity;
    }

    @Override
    public void afterConnectionEstablished(@NonNull WebSocketSession session) throws IOException {
        String userId = session.getPrincipal() instanceof JwtAuthenticationToken token ? token.getName() : null;
        String path = session.getUri() != null ? session.getUri().getPath() : "";
        String id = path.substring(path.lastIndexOf('/') + 1);

        Optional<ConsoleSessions.Pending> pending = consoleSessions.claim(id, userId).filter(entry -> entry.terminal() != null);
        if (pending.isEmpty()) {
            session.close(new CloseStatus(ConsoleRelayHandler.CLOSE_NOT_ALLOWED,
                    "This terminal link expired or is not yours. Open the terminal again."));
            return;
        }
        RemoteServer server;
        try {
            server = remoteServerService.findServerById(pending.get().serverId());
        } catch (RuntimeException e) {
            log.warn("TERMINAL server {} of terminal {} is gone", pending.get().serverId(), id);
            session.close(new CloseStatus(ConsoleRelayHandler.CLOSE_NO_SERVER, "This lab is no longer running."));
            return;
        }

        ConsoleSessions.Terminal terminal = pending.get().terminal();
        Relay relay = new Relay(new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT_BYTES),
                server.getName());
        relays.put(session.getId(), relay);
        if (pending.get().trackerId() != null) {
            copies.put(session.getId(), pending.get().trackerId());
        }
        log.info("TERMINAL {} opened {} of {} on {}", userId, terminal.service(), terminal.trackerId(), server.getName());
        connector.connect(server, terminal, relay).whenComplete((upstream, error) -> {
            if (error != null) {
                log.warn("TERMINAL Could not reach the agent on {}: {}", server.getName(), error.getMessage());
                relay.closeBrowser(ConsoleRelayHandler.CLOSE_UPSTREAM, "The terminal couldn't open. Try again.");
                relay.upstream.completeExceptionally(error);
            } else {
                relay.upstream.complete(upstream);
            }
        });
    }

    @Override
    public void handleMessage(@NonNull WebSocketSession session, @NonNull WebSocketMessage<?> message) {
        Relay relay = relays.get(session.getId());
        if (relay == null) {
            return;
        }
        if (message instanceof TextMessage text) {
            relay.toUpstream(text.getPayload(), null);
        } else if (message instanceof BinaryMessage binary) {
            ByteBuffer payload = binary.getPayload();
            byte[] copy = new byte[payload.remaining()];
            payload.get(copy);
            relay.toUpstream(null, copy);
        }
        String trackerId = copies.get(session.getId());
        if (trackerId != null) {
            activity.accept(trackerId);
        }
    }

    @Override
    public void handleTransportError(@NonNull WebSocketSession session, @NonNull Throwable exception) {
        log.debug("TERMINAL transport error on {}: {}", session.getId(), exception.getMessage());
    }

    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session, @NonNull CloseStatus status) {
        copies.remove(session.getId());
        Relay relay = relays.remove(session.getId());
        if (relay != null) {
            relay.closeUpstream();
        }
    }

    int openRelays() {
        return relays.size();
    }

    /** One browser terminal and its agent connection. Sends to the agent go one at a time, in order. */
    static final class Relay implements WebSocket.Listener {
        final CompletableFuture<WebSocket> upstream = new CompletableFuture<>();
        private final WebSocketSession browser;
        private final String serverName;
        private final StringBuilder text = new StringBuilder();
        private CompletableFuture<?> sends = CompletableFuture.completedFuture(null);
        private long waiting;
        private volatile boolean closed;

        Relay(WebSocketSession browser, String serverName) {
            this.browser = browser;
            this.serverName = serverName;
        }

        synchronized void toUpstream(String text, byte[] bytes) {
            if (closed) {
                return;
            }
            long size = text != null ? text.length() : bytes.length;
            if (waiting + size > UPSTREAM_BUFFER_LIMIT_BYTES) {
                closeBrowser(ConsoleRelayHandler.CLOSE_UPSTREAM, "The terminal stopped taking input, so it was closed.");
                closeUpstream();
                return;
            }
            waiting += size;
            sends = sends.thenCompose(ignored -> upstream)
                    .thenCompose(socket -> text != null ? socket.sendText(text, true) : socket.sendBinary(ByteBuffer.wrap(bytes), true))
                    .whenComplete((socket, error) -> sent(size))
                    .exceptionally(error -> {
                        log.debug("TERMINAL send to {} failed: {}", serverName, error.getMessage());
                        closeBrowser(ConsoleRelayHandler.CLOSE_UPSTREAM, "The terminal connection dropped.");
                        return null;
                    });
        }

        private synchronized void sent(long size) {
            waiting -= size;
        }

        void closeUpstream() {
            closed = true;
            upstream.thenAccept(socket -> socket.sendClose(WebSocket.NORMAL_CLOSURE, "").exceptionally(error -> {
                socket.abort();
                return null;
            }));
        }

        void closeBrowser(int code, String reason) {
            closed = true;
            try {
                if (browser.isOpen()) {
                    browser.close(new CloseStatus(code, reason));
                }
            } catch (IOException | IllegalStateException e) {
                log.debug("TERMINAL could not close browser socket: {}", e.getMessage());
            }
        }

        private void send(WebSocket webSocket, WebSocketMessage<?> message) {
            try {
                if (browser.isOpen()) {
                    browser.sendMessage(message);
                }
            } catch (IOException | IllegalStateException e) {
                webSocket.abort();
            }
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            send(webSocket, new BinaryMessage(bytes));
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                send(webSocket, new TextMessage(text.toString()));
                text.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            boolean known = statusCode == WebSocket.NORMAL_CLOSURE || (statusCode >= 4000 && statusCode < 5000);
            closeBrowser(known ? statusCode : ConsoleRelayHandler.CLOSE_UPSTREAM,
                    reason != null && !reason.isBlank() ? reason : "The terminal closed.");
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.warn("TERMINAL connection to {} failed: {}", serverName, error.getMessage());
            closeBrowser(ConsoleRelayHandler.CLOSE_UPSTREAM, "The terminal connection dropped.");
        }
    }
}
