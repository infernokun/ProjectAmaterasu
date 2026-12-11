package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.PinnedTls;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Opens the Docker agent's exec websocket with the agent's token, only to the agent's pinned certificate: each
 * connection gets a client whose TLS checks that server's pin.
 */
@Component
public class AgentTerminalConnector {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final AgentDockerClient agent;

    public AgentTerminalConnector(AgentDockerClient agent) {
        this.agent = agent;
    }

    public CompletableFuture<WebSocket> connect(RemoteServer server, ConsoleSessions.Terminal terminal,
                                                WebSocket.Listener listener) {
        PinnedTls.Expectation pin = agent.pinFor(server);
        HttpClient client = HttpClient.newBuilder()
                .sslContext(PinnedTls.context(pin))
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        return client.newWebSocketBuilder()
                .header("Authorization", agent.authorization(server))
                .connectTimeout(CONNECT_TIMEOUT)
                .buildAsync(AgentDockerClient.execUri(server, terminal.trackerId(), terminal.service(), terminal.user(),
                        terminal.command()), listener)
                .whenComplete((socket, error) -> {
                    if (error == null) {
                        agent.connected(server, pin);
                    }
                });
    }
}
