package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.utils.AESUtil;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The Security Onion agent's certificate is pinned like the Docker agent's, against a real HTTPS server. */
class SecurityOnionClientPinningTest {
    private final AESUtil aes = mock(AESUtil.class);
    private RemoteServer server;

    @BeforeEach
    void setUp() {
        when(aes.decrypt("stored-token")).thenReturn("so-token");
        when(aes.decrypt("re-entered-token")).thenReturn("so-token");
        server = RemoteServer.builder().name("so-1").ipAddress("127.0.0.1").serverType(ServerType.SECURITY_ONION)
                .apiToken("stored-token").build();
        server.setId("so1");
    }

    private static SSLContext selfSigned(Path dir, String name) throws Exception {
        Path keystore = dir.resolve(name + ".p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "agent", "-keyalg", "EC", "-dname", "CN=" + name, "-validity", "1",
                "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start();
        assertThat(keytool.waitFor()).isZero();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        return tls;
    }

    /** A healthy agent that records the Authorization header of each request. */
    private static final class FakeAgent implements AutoCloseable {
        final HttpsServer https;
        final List<String> tokens = new CopyOnWriteArrayList<>();

        FakeAgent(SSLContext tls, int port) throws Exception {
            https = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 10);
            https.setHttpsConfigurator(new HttpsConfigurator(tls));
            https.createContext("/", exchange -> {
                tokens.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                byte[] body = "{\"status\": \"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            https.start();
        }

        int port() {
            return https.getAddress().getPort();
        }

        @Override
        public void close() {
            https.stop(0);
        }
    }

    private SecurityOnionClient client(AgentCertificatePins pins) {
        return new SecurityOnionClient(aes, pins, AgentDockerClient.restTemplate(java.time.Duration.ofSeconds(5)));
    }

    @Test
    void theFirstCertificateIsPinnedAndAnotherOneGetsNoToken(@TempDir Path dir) throws Exception {
        AgentCertificatePins pins = AgentCertificatePins.inMemory();
        SecurityOnionClient so = client(pins);
        int port;
        try (FakeAgent first = new FakeAgent(selfSigned(dir, "first"), 0)) {
            port = first.port();
            server.setPort(port);
            assertThat(so.check(server).connected()).isTrue();
            assertThat(pins.expectation(server).firstContact()).isFalse();
            assertThat(so.check(server).connected()).isTrue();
            assertThat(first.tokens).containsOnly("Bearer so-token").hasSize(2);
        }
        try (FakeAgent impostor = new FakeAgent(selfSigned(dir, "second"), port)) {
            ServerCheck check = so.check(server);
            RemoteServerStats stats = so.nodeStats(server);

            assertThat(check.connected()).isFalse();
            assertThat(check.reason()).contains("different TLS certificate").contains("enter its API token again");
            assertThat(stats.getStatus()).isEqualTo(LabStatus.OFFLINE);
            assertThat(impostor.tokens).isEmpty();
        }
    }

    @Test
    void enteringTheTokenAgainApprovesANewCertificate(@TempDir Path dir) throws Exception {
        AgentCertificatePins pins = AgentCertificatePins.inMemory();
        SecurityOnionClient so = client(pins);
        int port;
        try (FakeAgent first = new FakeAgent(selfSigned(dir, "first"), 0)) {
            port = first.port();
            server.setPort(port);
            assertThat(so.check(server).connected()).isTrue();
        }
        try (FakeAgent replaced = new FakeAgent(selfSigned(dir, "replaced"), port)) {
            assertThat(so.check(server).connected()).isFalse();

            // Saving the token again stores a new ciphertext, which is what approves
            server.setApiToken("re-entered-token");
            assertThat(pins.expectation(server).firstContact()).isTrue();
            assertThat(so.check(server).connected()).isTrue();
            assertThat(so.check(server).connected()).isTrue();
            assertThat(replaced.tokens).containsOnly("Bearer so-token").hasSize(2);
        }
    }

    @Test
    void anUnsavedServerIsCheckedWithoutBeingPinned(@TempDir Path dir) throws Exception {
        AgentCertificatePins pins = AgentCertificatePins.inMemory();
        SecurityOnionClient so = client(pins);
        server.setId(null);
        server.setApiToken("typed-token");
        try (FakeAgent agent = new FakeAgent(selfSigned(dir, "unsaved"), 0)) {
            server.setPort(agent.port());
            assertThat(so.check(server).connected()).isTrue();
            assertThat(agent.tokens).containsExactly("Bearer typed-token");
        }
        server.setId("so1");
        assertThat(pins.expectation(server).firstContact()).isTrue();
    }
}
