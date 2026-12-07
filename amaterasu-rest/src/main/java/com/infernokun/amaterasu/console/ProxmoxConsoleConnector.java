package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVncTicket;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Opens the node's vncwebsocket. Nodes use self-signed certificates, so, like the REST client in
 * {@link ProxmoxService}, this does not check the certificate.
 */
@Component
public class ProxmoxConsoleConnector {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final ProxmoxService proxmoxService;
    private final HttpClient client;

    public ProxmoxConsoleConnector(ProxmoxService proxmoxService) {
        this.proxmoxService = proxmoxService;
        this.client = HttpClient.newBuilder()
                .sslContext(TrustingTls.context())
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    public CompletableFuture<WebSocket> connect(RemoteServer server, int vmid, ProxmoxVncTicket ticket,
                                                WebSocket.Listener listener) {
        return client.newWebSocketBuilder()
                .header("Authorization", proxmoxService.authorization(server))
                .subprotocols("binary")
                .connectTimeout(CONNECT_TIMEOUT)
                .buildAsync(proxmoxService.vncWebSocketUri(server, vmid, ticket), listener);
    }
}
