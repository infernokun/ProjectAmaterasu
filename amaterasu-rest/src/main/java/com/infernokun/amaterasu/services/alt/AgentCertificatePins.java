package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.entities.lab.AgentCertificatePin;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.repositories.lab.AgentCertificatePinRepository;
import com.infernokun.amaterasu.repositories.lab.RemoteServerRepository;
import com.infernokun.amaterasu.services.BaseService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which agent certificate each saved server is pinned to. The first contact pins what the agent presents; a pin
 * holds while the server's address, port and stored token stay as they were, so staff approve a new certificate by
 * editing the server and entering its token again. Unsaved servers (a connection test) are never pinned.
 */
@Service
public class AgentCertificatePins extends BaseService {
    private final AgentCertificatePinRepository pins;
    private final RemoteServerRepository servers;
    private final Map<String, AgentCertificatePin> cache = new ConcurrentHashMap<>();

    @Autowired
    public AgentCertificatePins(AgentCertificatePinRepository pins, RemoteServerRepository servers) {
        this.pins = pins;
        this.servers = servers;
    }

    /** Kept in memory only, for tools and tests. */
    public static AgentCertificatePins inMemory() {
        return new AgentCertificatePins(null, null);
    }

    /** What a connection to this server must present; nothing yet on first contact or after staff edited it. */
    public PinnedTls.Expectation expectation(RemoteServer server) {
        if (server.getId() == null) {
            return new PinnedTls.Expectation(null);
        }
        AgentCertificatePin pin = cache.get(server.getId());
        if (pin == null && pins != null) {
            pin = pins.findById(server.getId()).orElse(null);
            if (pin != null) {
                cache.putIfAbsent(server.getId(), pin);
            }
        }
        if (pin == null) {
            return new PinnedTls.Expectation(null);
        }
        if (pin.getApprovedFor().equals(approvalKey(server)) || !editedSince(server, pin)) {
            return new PinnedTls.Expectation(pin.getFingerprintSha256());
        }
        return new PinnedTls.Expectation(null);
    }

    /** A server object read before an edit still holds the old settings: only the stored server counts. */
    private boolean editedSince(RemoteServer server, AgentCertificatePin pin) {
        if (servers == null) {
            return true;
        }
        Optional<RemoteServer> stored = servers.findById(server.getId());
        return stored.isEmpty() || !pin.getApprovedFor().equals(approvalKey(stored.get()));
    }

    /** Pins what a first contact was shown, once the agent answered it. */
    public void learned(RemoteServer server, PinnedTls.Expectation expectation) {
        if (server.getId() == null || !expectation.firstContact() || expectation.presented() == null) {
            return;
        }
        AgentCertificatePin pin = new AgentCertificatePin(server.getId(), expectation.presented(), approvalKey(server),
                LocalDateTime.now());
        AgentCertificatePin previous = cache.put(server.getId(), pin);
        if (pins != null) {
            pins.save(pin);
        }
        if (previous == null || !Objects.equals(previous.getFingerprintSha256(), pin.getFingerprintSha256())) {
            LOGGER.info("Pinned the TLS certificate of {} ({}): SHA-256 {}", server.getName(), server.getIpAddress(),
                    pin.getFingerprintSha256());
        }
    }

    static String approvalKey(RemoteServer server) {
        String key = server.getIpAddress() + "\n" + server.getPort() + "\n" + server.getApiToken();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
