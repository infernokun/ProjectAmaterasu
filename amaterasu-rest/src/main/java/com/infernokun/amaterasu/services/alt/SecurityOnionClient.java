package com.infernokun.amaterasu.services.alt;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import com.infernokun.amaterasu.utils.AESUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Talks to the Amaterasu Security Onion agent (amaterasu-so-agent/API.md). TLS and the bearer token as with the
 * Docker agent: the self-signed certificate is pinned by fingerprint (AgentCertificatePins) and the token only goes
 * to the pinned certificate.
 */
@Service
public class SecurityOnionClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityOnionClient.class);
    public static final int DEFAULT_PORT = 9443;

    private final AESUtil aesUtil;
    private final AgentCertificatePins pins;
    private final RestTemplate http;
    private final ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /**
     * A dataset as the agent reports it; records is null when the call does not count them. shortOf is the count of
     * the last full load when this one ended below it (agent 0.3.0+, else null).
     */
    public record Dataset(String name, String state, boolean loaded, Long records, Long expectedRecords,
                          String jobAction, String jobState, String jobMessage, Long shortOf) {
        public static Dataset missing(String name) {
            return new Dataset(name, "missing", false, null, null, null, null, null, null);
        }
    }

    @Autowired
    public SecurityOnionClient(AESUtil aesUtil, AgentCertificatePins pins) {
        this(aesUtil, pins, AgentDockerClient.restTemplate(Duration.ofSeconds(30)));
    }

    /** Pins kept in memory only, for tools and tests. */
    public SecurityOnionClient(AESUtil aesUtil) {
        this(aesUtil, AgentCertificatePins.inMemory());
    }

    public SecurityOnionClient(AESUtil aesUtil, RestTemplate http) {
        this(aesUtil, AgentCertificatePins.inMemory(), http);
    }

    public SecurityOnionClient(AESUtil aesUtil, AgentCertificatePins pins, RestTemplate http) {
        this.aesUtil = aesUtil;
        this.pins = pins;
        this.http = http;
    }

    public static String baseUrl(RemoteServer server) {
        int port = server.getPort() != null && server.getPort() > 0 ? server.getPort() : DEFAULT_PORT;
        return "https://" + server.getIpAddress() + ":" + port;
    }

    private String token(RemoteServer server) {
        String stored = server.getApiToken();
        if (stored == null || stored.isBlank()) {
            throw new AgentException("no_token", "No API token is stored for " + server.getName()
                    + ". Edit the server and enter the agent's token", List.of());
        }
        return server.getId() != null ? aesUtil.decrypt(stored) : stored;
    }

    JsonNode call(RemoteServer server, HttpMethod method, String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token(server));
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        PinnedTls.Expectation expectation = pins.expectation(server);
        if (expectation.firstContact()) {
            // Only connections checked against a pin go back to the pool
            headers.setConnection("close");
        }
        String url = baseUrl(server) + path;
        try {
            String body = PinnedTls.with(expectation, () -> http.exchange(url, method, new HttpEntity<>(null, headers),
                    String.class).getBody());
            pins.learned(server, expectation);
            return body == null || body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 401) {
                throw new AgentException("unauthorized", "The Security Onion agent on " + server.getName()
                        + " rejected the API token. Copy it again from /etc/amaterasu-so-agent/token on the node", List.of());
            }
            try {
                JsonNode error = mapper.readTree(e.getResponseBodyAsString()).path("error");
                if (error.isObject()) {
                    List<String> details = new ArrayList<>();
                    error.path("details").forEach(detail -> details.add(detail.asText()));
                    throw new AgentException(error.path("code").asText("error"), error.path("message").asText(), details);
                }
            } catch (java.io.IOException ignored) {
                // Not the agent's error body
            }
            throw new AgentException("http_" + e.getStatusCode().value(), "HTTP " + e.getStatusCode().value() + " from "
                    + baseUrl(server) + ". Is that the Security Onion agent's port?", List.of());
        } catch (ResourceAccessException e) {
            PinnedTls.Mismatch mismatch = PinnedTls.mismatchIn(e);
            if (mismatch != null) {
                LOGGER.warn("The Security Onion agent at {} ({}) presented certificate {}, not the pinned {}; nothing was sent",
                        baseUrl(server), server.getName(), mismatch.presented(), mismatch.expected());
                throw new AgentException("certificate_changed", "The Security Onion agent at " + baseUrl(server)
                        + " presented a different TLS certificate than the one approved for " + server.getName()
                        + ", so nothing was sent to it",
                        List.of("presented SHA-256 " + mismatch.presented(), "approved SHA-256 " + mismatch.expected(),
                                "If the agent's certificate was replaced on purpose, check the new fingerprint against the "
                                        + "agent's log, then edit the server and enter its API token again to approve it"));
            }
            throw new AgentException("unreachable", "Could not reach the Security Onion agent at " + baseUrl(server)
                    + ": " + e.getMostSpecificCause().getMessage(), List.of());
        } catch (java.io.IOException e) {
            throw new AgentException("bad_response", "The Security Onion agent on " + server.getName()
                    + " sent an unreadable answer", List.of(String.valueOf(e.getMessage())));
        }
    }

    public ServerCheck check(RemoteServer server) {
        try {
            JsonNode health = call(server, HttpMethod.GET, "/v1/health");
            if (!"ok".equals(health.path("status").asText())) {
                return ServerCheck.failed("The agent answered, but " + String.join("; ", strings(health.path("problems"))));
            }
            return ServerCheck.ok();
        } catch (AgentException e) {
            return ServerCheck.failed(e.full());
        }
    }

    /** Health and stats in one, as the stats cron stores them; OFFLINE with the reason when it fails. */
    public RemoteServerStats nodeStats(RemoteServer server) {
        RemoteServerStats stats = new RemoteServerStats();
        try {
            JsonNode health = call(server, HttpMethod.GET, "/v1/health");
            stats.setAgentVersion(health.path("agent").path("version").asText(null));
            stats.setTlsFingerprint(health.path("tls").path("fingerprintSha256").asText(null));
            stats.setHostname(health.path("securityOnion").path("hostname").asText(null));
            if (!"ok".equals(health.path("status").asText())) {
                stats.setStatus(LabStatus.OFFLINE);
                stats.setWarning("The agent answered, but " + String.join("; ", strings(health.path("problems"))));
                return stats;
            }
            JsonNode values = call(server, HttpMethod.GET, "/v1/stats");
            stats.setOsName("Security Onion");
            stats.setOsVersion(health.path("securityOnion").path("version").asText(null));
            stats.setCpu(values.path("cpu").asInt());
            stats.setCpuUsagePercent(values.path("cpuUsagePercent").asDouble());
            stats.setTotalRam((float) values.path("totalRam").asDouble());
            stats.setAvailableRam((float) values.path("availableRam").asDouble());
            stats.setUsedRam((float) values.path("usedRam").asDouble());
            stats.setTotalDiskSpace((float) values.path("totalDiskSpace").asDouble());
            stats.setAvailableDiskSpace((float) values.path("availableDiskSpace").asDouble());
            stats.setUsedDiskSpace((float) values.path("usedDiskSpace").asDouble());
            stats.setUptime(values.path("uptime").asLong());
            stats.setStatus(LabStatus.ACTIVE);
        } catch (AgentException e) {
            stats.setStatus(LabStatus.OFFLINE);
            stats.setWarning(e.full());
        }
        return stats;
    }

    /** Every dataset on the node, without record counts. */
    public List<Dataset> datasets(RemoteServer server) {
        List<Dataset> out = new ArrayList<>();
        call(server, HttpMethod.GET, "/v1/datasets").path("datasets").forEach(node -> out.add(dataset(node)));
        return out;
    }

    /** One dataset with its record count; missing when the node has none by that name. */
    public Dataset dataset(RemoteServer server, String name) {
        try {
            return dataset(call(server, HttpMethod.GET, "/v1/datasets/" + name));
        } catch (AgentException e) {
            if ("not_found".equals(e.code())) {
                return Dataset.missing(name);
            }
            throw e;
        }
    }

    public Dataset load(RemoteServer server, String name) {
        return dataset(call(server, HttpMethod.POST, "/v1/datasets/" + name + "/load"));
    }

    public Dataset unload(RemoteServer server, String name) {
        return dataset(call(server, HttpMethod.POST, "/v1/datasets/" + name + "/unload"));
    }

    private static Dataset dataset(JsonNode node) {
        JsonNode job = node.path("job");
        return new Dataset(node.path("name").asText(), node.path("state").asText("missing"), node.path("loaded").asBoolean(),
                node.hasNonNull("records") ? node.path("records").asLong() : null,
                node.hasNonNull("expectedRecords") ? node.path("expectedRecords").asLong() : null,
                job.path("action").asText(null), job.path("state").asText(null), job.path("message").asText(null),
                node.hasNonNull("shortOf") ? node.path("shortOf").asLong() : null);
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(item -> out.add(item.asText()));
        return out;
    }
}
