package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Opens the Docker agent's exec websocket with the agent's token; its certificate is self-signed. */
@Component
public class AgentTerminalConnector {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final AgentDockerClient agent;
    private final HttpClient client;

    public AgentTerminalConnector(AgentDockerClient agent) {
        this.agent = agent;
        this.client = HttpClient.newBuilder()
                .sslContext(TrustingTls.context())
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    public CompletableFuture<WebSocket> connect(RemoteServer server, ConsoleSessions.Terminal terminal,
                                                WebSocket.Listener listener) {
        return client.newWebSocketBuilder()
                .header("Authorization", agent.authorization(server))
                .connectTimeout(CONNECT_TIMEOUT)
                .buildAsync(AgentDockerClient.execUri(server, terminal.trackerId(), terminal.service(), terminal.user(),
                        terminal.command()), listener);
    }
}
