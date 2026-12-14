package com.infernokun.amaterasu.services.alt;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.utils.AESUtil;
import com.infernokun.amaterasu.utils.ComposeFacts;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.yaml.snakeyaml.Yaml;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.*;

/**
 * Talks to the Amaterasu Docker agent on a host (amaterasu-docker-agent/API.md). The agent's certificate is
 * self-signed, so it is pinned by fingerprint instead (AgentCertificatePins); the bearer token is the agent's API
 * token and only goes to the pinned certificate.
 */
@Service
// Server calls only: no transaction of its own, which would hold a database connection for the whole call
@jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.SUPPORTS)
public class AgentDockerClient extends BaseService implements DockerHostClient {
    public static final int DEFAULT_PORT = 8443;

    /** Connections to one agent per pool; each pool has its own, so quick calls never wait behind slow ones. */
    static final int MAX_PER_HOST = 64;
    static final int MAX_TOTAL = 256;

    private final AESUtil aesUtil;
    private final AgentCertificatePins pins;
    /** Health, stats and reads: short socket timeout so a hung agent fails a check quickly. */
    private final RestTemplate quick;
    /** Players' code checks and logins, which the agent may queue for a while but must not wait behind lifecycle calls. */
    private final RestTemplate calls;
    /** Starting, stopping and removing copies, which the agent bounds with its own timeouts. */
    private final RestTemplate slow;

    /** Which connection pool a call uses. */
    enum Pool {
        QUICK, CALLS, LIFECYCLE
    }
    private final ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** Why a call to the agent failed, in words for an admin. */
    public static class AgentException extends RuntimeException {
        private final String code;
        private final List<String> details;

        public AgentException(String code, String message, List<String> details) {
            super(message);
            this.code = code;
            this.details = details != null ? details : List.of();
        }

        public String code() {
            return code;
        }

        public List<String> details() {
            return details;
        }

        /** The message and the agent's details, on one line each. */
        public String full() {
            return details.isEmpty() ? getMessage() : getMessage() + ": " + String.join("; ", details);
        }
    }

    @Autowired
    public AgentDockerClient(AESUtil aesUtil, AgentCertificatePins pins) {
        this(aesUtil, pins, restTemplate(Duration.ofSeconds(20), Duration.ofSeconds(15)),
                restTemplate(Duration.ofMinutes(3), Duration.ofSeconds(30)),
                restTemplate(Duration.ofMinutes(10), Duration.ofMinutes(2)));
    }

    /** Pins kept in memory only, for tools and tests. */
    public AgentDockerClient(AESUtil aesUtil) {
        this(aesUtil, AgentCertificatePins.inMemory());
    }

    public AgentDockerClient(AESUtil aesUtil, RestTemplate quick, RestTemplate slow) {
        this(aesUtil, AgentCertificatePins.inMemory(), quick, slow, slow);
    }

    public AgentDockerClient(AESUtil aesUtil, AgentCertificatePins pins, RestTemplate quick, RestTemplate calls,
                             RestTemplate slow) {
        this.aesUtil = aesUtil;
        this.pins = pins;
        this.quick = quick;
        this.calls = calls;
        this.slow = slow;
    }

    static RestTemplate restTemplate(Duration socketTimeout) {
        return restTemplate(socketTimeout, Duration.ofSeconds(30));
    }

    /** {@code waitForConnection}: how long a call waits for a free connection before it is refused as busy. */
    static RestTemplate restTemplate(Duration socketTimeout, Duration waitForConnection) {
        try {
            PoolingHttpClientConnectionManager connections = PoolingHttpClientConnectionManagerBuilder.create()
                    .setTlsSocketStrategy(new DefaultClientTlsStrategy(PinnedTls.threadBound(), HostnameVerificationPolicy.CLIENT,
                            NoopHostnameVerifier.INSTANCE))
                    .setMaxConnPerRoute(MAX_PER_HOST)
                    .setMaxConnTotal(MAX_TOTAL)
                    .build();
            connections.setDefaultConnectionConfig(ConnectionConfig.custom()
                    .setConnectTimeout(Timeout.ofSeconds(10))
                    .setSocketTimeout(Timeout.of(socketTimeout))
                    .build());
            CloseableHttpClient client = HttpClients.custom().setConnectionManager(connections)
                    .setDefaultRequestConfig(RequestConfig.custom()
                            .setConnectionRequestTimeout(Timeout.of(waitForConnection))
                            .build())
                    .build();
            return new RestTemplate(new HttpComponentsClientHttpRequestFactory(client));
        } catch (Exception e) {
            throw new IllegalStateException("Could not create the agent's HTTP client", e);
        }
    }

    public static String baseUrl(RemoteServer server) {
        int port = server.getPort() != null && server.getPort() > 0 ? server.getPort() : DEFAULT_PORT;
        return "https://" + server.getIpAddress() + ":" + port;
    }

    // --- HTTP -----------------------------------------------------------------------------------------

    private String token(RemoteServer server) {
        String stored = server.getApiToken();
        if (stored == null || stored.isBlank()) {
            throw new AgentException("no_token", "No API token is stored for " + server.getName()
                    + ". Edit the server and enter the agent's token", List.of());
        }
        return server.getId() != null ? aesUtil.decrypt(stored) : stored;
    }

    private RestTemplate template(Pool pool) {
        return switch (pool) {
            case QUICK -> quick;
            case CALLS -> calls;
            case LIFECYCLE -> slow;
        };
    }

    JsonNode call(RemoteServer server, HttpMethod method, String path, Object body, Pool pool) {
        return call(server, method, path, body, MediaType.APPLICATION_JSON, pool);
    }

    /** As above with a body of another type, such as a tar as a Resource, which is streamed. */
    JsonNode call(RemoteServer server, HttpMethod method, String path, Object body, MediaType contentType, Pool pool) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token(server));
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (body != null) {
            headers.setContentType(contentType);
        }
        PinnedTls.Expectation expectation = pins.expectation(server);
        if (expectation.firstContact()) {
            // Only connections checked against a pin go back to the pool
            headers.setConnection("close");
        }
        String url = baseUrl(server) + path;
        try {
            String response = PinnedTls.with(expectation, () -> template(pool)
                    .exchange(url, method, new HttpEntity<>(body, headers), String.class).getBody());
            pins.learned(server, expectation);
            return response == null || response.isBlank() ? mapper.createObjectNode() : mapper.readTree(response);
        } catch (HttpStatusCodeException e) {
            throw fromResponse(server, e);
        } catch (ResourceAccessException e) {
            throw fromIo(server, e);
        } catch (java.io.IOException e) {
            throw new AgentException("bad_response", "The agent on " + server.getName() + " sent an unreadable answer",
                    List.of(String.valueOf(e.getMessage())));
        }
    }

    private AgentException fromResponse(RemoteServer server, HttpStatusCodeException e) {
        if (e.getStatusCode().value() == 401) {
            return new AgentException("unauthorized", "The agent on " + server.getName()
                    + " rejected the API token. Copy it again from /config/token in the agent's container", List.of());
        }
        try {
            JsonNode error = mapper.readTree(e.getResponseBodyAsString()).path("error");
            if (error.isObject()) {
                List<String> details = new ArrayList<>();
                error.path("details").forEach(detail -> details.add(detail.asText()));
                return new AgentException(error.path("code").asText("error"), error.path("message").asText(e.getMessage()),
                        details);
            }
        } catch (Exception ignored) {
            // Not the agent's error body: something else answers on that port
        }
        return new AgentException("http_" + e.getStatusCode().value(), "HTTP " + e.getStatusCode().value() + " from "
                + baseUrl(server) + ". Is that the Amaterasu agent's port?", List.of());
    }

    private AgentException fromIo(RemoteServer server, ResourceAccessException e) {
        Throwable cause = e.getMostSpecificCause();
        String where = baseUrl(server);
        PinnedTls.Mismatch mismatch = mismatch(e);
        if (mismatch != null) {
            LOGGER.warn("The agent at {} ({}) presented certificate {}, not the pinned {}; nothing was sent",
                    where, server.getName(), mismatch.presented(), mismatch.expected());
            return new AgentException("certificate_changed", "The agent at " + where + " presented a different TLS "
                    + "certificate than the one approved for " + server.getName() + ", so nothing was sent to it",
                    List.of("presented SHA-256 " + mismatch.presented(), "approved SHA-256 " + mismatch.expected(),
                            "If the agent's certificate was replaced on purpose, check the new fingerprint against the "
                                    + "agent's log, then edit the server and enter its API token again to approve it"));
        }
        if (cause instanceof ConnectionRequestTimeoutException) {
            return new AgentException("busy", "Too many calls to the agent on " + server.getName()
                    + " are running; try again in a moment", List.of());
        }
        String message;
        if (cause instanceof SSLException) {
            message = "TLS handshake with " + where + " failed (" + cause.getMessage()
                    + "). Check that the port is the agent's HTTPS port, not SSH or plain HTTP";
        } else if (cause instanceof ConnectException || cause instanceof NoRouteToHostException) {
            message = "Nothing answered at " + where + ". Check that the agent is running and listens on that address";
        } else if (cause instanceof UnknownHostException) {
            message = "Unknown host " + server.getIpAddress();
        } else if (cause instanceof SocketTimeoutException && duringHandshake(cause)) {
            // The agent's TLS answers at once; silence here is a plain HTTP or other service waiting for a request
            message = "No TLS handshake with " + where + " in time. Check that the port is the agent's HTTPS port, "
                    + "not SSH or plain HTTP, and that the agent is running";
        } else if (cause instanceof SocketTimeoutException) {
            message = "The agent at " + where + " did not answer in time";
        } else {
            message = "Could not reach the agent at " + where + ": " + cause.getMessage();
        }
        return new AgentException("unreachable", message, List.of());
    }

    private static PinnedTls.Mismatch mismatch(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof PinnedTls.Mismatch found) {
                return found;
            }
        }
        return null;
    }

    /** What a connection to this agent must present, for clients that connect on their own (the terminal). */
    public PinnedTls.Expectation pinFor(RemoteServer server) {
        return pins.expectation(server);
    }

    /** Pins what a first contact made by such a client was shown. */
    public void connected(RemoteServer server, PinnedTls.Expectation expectation) {
        pins.learned(server, expectation);
    }

    /** Whether a timeout hit while setting up TLS, before any request was sent. */
    static boolean duringHandshake(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            for (StackTraceElement frame : t.getStackTrace()) {
                if ("startHandshake".equals(frame.getMethodName())
                        || frame.getClassName().startsWith("org.apache.hc.client5.http.ssl.")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The bearer header the agent wants, for its exec websocket. */
    public String authorization(RemoteServer server) {
        return "Bearer " + token(server);
    }

    /** The agent's terminal websocket for one service of a copy (API.md, exec). An empty user is the image's own. */
    public static java.net.URI execUri(RemoteServer server, String trackerId, String service, String user, String command) {
        java.util.function.Function<String, String> q = value -> java.net.URLEncoder.encode(value,
                java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
        return java.net.URI.create(baseUrl(server).replaceFirst("^https", "wss") + "/v1/labs/" + q.apply(trackerId)
                + "/exec?service=" + q.apply(service) + "&cmd=" + q.apply(command)
                + (user == null || user.isEmpty() ? "" : "&user=" + q.apply(user)));
    }

    private static String labPath(LabTracker labTracker) {
        return "/v1/labs/" + labTracker.getId();
    }

    // --- host -----------------------------------------------------------------------------------------

    @Override
    public ServerCheck check(RemoteServer server) {
        try {
            JsonNode health = call(server, HttpMethod.GET, "/v1/health", null, Pool.QUICK);
            if (!"ok".equals(health.path("status").asText())) {
                List<String> problems = new ArrayList<>();
                health.path("problems").forEach(problem -> problems.add(problem.asText()));
                return ServerCheck.failed("The agent answered, but " + (problems.isEmpty() ? "Docker is not usable"
                        : String.join("; ", problems)));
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
            JsonNode health = call(server, HttpMethod.GET, "/v1/health", null, Pool.QUICK);
            stats.setAgentVersion(health.path("agent").path("version").asText(null));
            stats.setDockerVersion(health.path("docker").path("version").asText(null));
            stats.setComposeVersion(health.path("compose").path("version").asText(null));
            stats.setTlsFingerprint(health.path("tls").path("fingerprintSha256").asText(null));
            stats.setHostname(health.path("docker").path("hostname").asText(null));
            if (!"ok".equals(health.path("status").asText())) {
                List<String> problems = new ArrayList<>();
                health.path("problems").forEach(problem -> problems.add(problem.asText()));
                stats.setStatus(LabStatus.OFFLINE);
                stats.setWarning("The agent answered, but " + String.join("; ", problems));
                return stats;
            }
            JsonNode values = call(server, HttpMethod.GET, "/v1/stats", null, Pool.QUICK);
            stats.setHostname(values.path("hostname").asText(stats.getHostname()));
            stats.setOsName(values.path("osName").asText(null));
            stats.setOsVersion(values.path("osVersion").asText(null));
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
            List<String> warnings = new ArrayList<>();
            JsonNode isolation = health.path("isolation");
            if (isolation.path("enabled").asBoolean(false) && !isolation.path("enforced").asBoolean(true)) {
                warnings.add("Lab containers are not kept off this host's own services: "
                        + String.join("; ", strings(isolation.path("problems")))
                        + ". Give the agent NET_ADMIN, or rely on the host firewall rules (ops/docker-host)");
            }
            // Agent 0.3.0+: low disk, which refuses new copies but keeps the ones there running
            warnings.addAll(strings(health.path("warnings")));
            if (!warnings.isEmpty()) {
                stats.setWarning(String.join(". ", warnings));
            }
        } catch (AgentException e) {
            stats.setStatus(LabStatus.OFFLINE);
            stats.setWarning(e.full());
        }
        return stats;
    }

    @Override
    public ImageCheck checkImages(RemoteServer server, Collection<String> images) {
        if (images.isEmpty()) {
            return new ImageCheck(Map.of(), List.of());
        }
        JsonNode result = call(server, HttpMethod.POST, "/v1/images/check", Map.of("images", List.copyOf(images)), Pool.QUICK);
        Map<String, String> present = new LinkedHashMap<>();
        result.path("present").fields().forEachRemaining(entry -> present.put(entry.getKey(), entry.getValue().asText()));
        List<String> missing = new ArrayList<>();
        result.path("missing").forEach(image -> missing.add(image.asText()));
        return new ImageCheck(present, missing);
    }

    @Override
    public List<DockerImage> images(RemoteServer server) {
        List<DockerImage> images = new ArrayList<>();
        call(server, HttpMethod.GET, "/v1/images", null, Pool.QUICK).path("images").forEach(image -> {
            List<String> tags = new ArrayList<>();
            image.path("repoTags").forEach(tag -> tags.add(tag.asText()));
            images.add(new DockerImage(image.path("id").asText(), tags,
                    image.path("size").isNumber() ? image.path("size").asLong() : null, image.path("created").asText(null)));
        });
        return images;
    }

    /** A base image the builder starts machines from: one labelled amaterasu.base (API.md, Images). */
    public record BuilderBase(String image, String id, String name, String description, String role, String files,
                              String port, boolean accounts) {
    }

    private static final List<String> BASE_ORDER = List.of("linux", "web", "postgres");

    /** The builder bases on the host: Linux box, web server and database first, then the others by name. */
    public List<BuilderBase> bases(RemoteServer server) {
        List<BuilderBase> bases = new ArrayList<>();
        call(server, HttpMethod.GET, "/v1/images", null, Pool.QUICK).path("images").forEach(image -> {
            JsonNode labels = image.path("labels");
            String id = labels.path("amaterasu.base").asText("");
            if (id.isBlank() || !image.path("repoTags").isArray() || image.path("repoTags").isEmpty()) {
                return;
            }
            String ref = image.path("repoTags").get(0).asText();
            bases.add(new BuilderBase(ref, id, labels.path("amaterasu.base.name").asText(id),
                    labels.path("amaterasu.base.description").asText(""),
                    "bastion".equals(labels.path("amaterasu.base.role").asText()) ? "bastion" : "service",
                    labels.path("amaterasu.base.files").asText(null), labels.path("amaterasu.base.port").asText(null),
                    "true".equalsIgnoreCase(labels.path("amaterasu.base.accounts").asText())));
        });
        bases.sort(Comparator.comparingInt((BuilderBase base) -> {
                    int known = BASE_ORDER.indexOf(base.id());
                    return known < 0 ? BASE_ORDER.size() : known;
                })
                .thenComparing(BuilderBase::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(BuilderBase::image));
        return bases;
    }

    /** What the agent built: the tag, the image id and size, and its log. */
    public record BuildResult(String image, String id, Long size, List<String> log) {
    }

    /**
     * Builds {@code tag} from a builder base and a build context tar (POST /v1/images/build), offline on the host. May
     * take minutes. Throws AgentException: build_failed with the log in its details, conflict while another build
     * runs, not_found when the base is missing, policy_violation when it is not a base.
     */
    public BuildResult buildImage(RemoteServer server, String base, String tag, org.springframework.core.io.Resource context) {
        // Both are checked against plain patterns, so they go in the query as they are
        JsonNode result = call(server, HttpMethod.POST, "/v1/images/build?base=" + base + "&tag=" + tag, context,
                MediaType.parseMediaType("application/x-tar"), Pool.LIFECYCLE);
        return new BuildResult(result.path("image").asText(tag), result.path("id").asText(null),
                result.path("size").isNumber() ? result.path("size").asLong() : null, strings(result.path("log")));
    }

    /** Removes a built image (DELETE /v1/images); throws AgentException, conflict while a container uses it. */
    public void removeImage(RemoteServer server, String ref) {
        call(server, HttpMethod.DELETE, "/v1/images?ref=" + ref, null, Pool.QUICK);
    }

    /**
     * Every container on the host with what it uses now (agent 0.2.0+, API.md). Throws AgentException; an older agent
     * answers not_found.
     */
    public List<ResourceView.Container> containerStats(RemoteServer server) {
        List<ResourceView.Container> containers = new ArrayList<>();
        call(server, HttpMethod.GET, "/v1/stats/containers", null, Pool.QUICK).path("containers")
                .forEach(container -> containers.add(ContainerUsage.fromAgent(container)));
        return containers;
    }

    /** The copies the agent manages (GET /v1/labs). */
    public List<String> projects(RemoteServer server) {
        List<String> projects = new ArrayList<>();
        call(server, HttpMethod.GET, "/v1/labs", null, Pool.QUICK).path("labs")
                .forEach(lab -> projects.add(lab.path("project").asText()));
        return projects;
    }

    /** One copy's containers with their state and limits but no usage, as any agent version tells. */
    public List<ResourceView.Container> copyContainers(RemoteServer server, String project) {
        List<ResourceView.Container> containers = new ArrayList<>();
        call(server, HttpMethod.GET, "/v1/labs/" + project, null, Pool.QUICK).path("services")
                .forEach(service -> containers.add(ContainerUsage.fromStatus(service, project)));
        return containers;
    }

    @Override
    public ComposeCheck validate(Lab lab, String compose, RemoteServer server) {
        try {
            JsonNode result = call(server, HttpMethod.POST, "/v1/compose/validate", Map.of("compose", compose), Pool.QUICK);
            return new ComposeCheck(result.path("valid").asBoolean(), strings(result.path("errors")),
                    strings(result.path("warnings")), strings(result.path("images")), strings(result.path("missingImages")));
        } catch (AgentException e) {
            return ComposeCheck.failed(e.full());
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
    }

    // --- copies ---------------------------------------------------------------------------------------

    /**
     * Per-copy bastion credentials, made like a Proxmox copy's cloud-init password and stored the same way. A
     * paused copy keeps its password; a fresh copy (after a teardown cleared it) gets a new one.
     */
    private Map<String, String> bastionCredentials(LabTracker labTracker, String compose) {
        if (ComposeFacts.bastionService(compose).isEmpty()) {
            labTracker.setAccessPassword(null);
            return null;
        }
        if (labTracker.getAccessPassword() == null) {
            labTracker.setAccessPassword(aesUtil.encrypt(ProxmoxService.newPassword()));
        }
        return Map.of("user", ComposeFacts.bastionUser(compose), "password", aesUtil.decrypt(labTracker.getAccessPassword()));
    }

    /** The bastion the agent published, or null when it publishes none (no AGENT_PLAYER_ADDRESS). */
    static DockerBastion bastion(JsonNode status, String username) {
        JsonNode bastion = status.path("bastion");
        if (!bastion.isObject() || bastion.path("port").asInt() <= 0) {
            return null;
        }
        List<String> subnets = strings(bastion.path("labSubnets"));
        return new DockerBastion(bastion.path("service").asText(null), bastion.path("address").asText(null),
                bastion.path("port").asInt(), subnets.isEmpty() ? null : String.join(", ", subnets), username);
    }

    /** The login stays what the copy was started with; older copies read it from the lab's file. */
    private static String username(LabTracker labTracker) {
        if (labTracker.getDockerBastion() != null && labTracker.getDockerBastion().username() != null) {
            return labTracker.getDockerBastion().username();
        }
        return ComposeFacts.bastionUser(labTracker.getLabStarted() != null ? labTracker.getLabStarted().getComposeContent() : null);
    }

    private void record(LabTracker labTracker, JsonNode status) {
        labTracker.setServices(services(status));
        labTracker.setDockerBastion(bastion(status, username(labTracker)));
        labTracker.noteContainers(containersMark(labTracker, status));
    }

    /**
     * The account services' container ids, or null when the copy has none or the agent does not report ids. New
     * containers mean the logins made in the old ones are gone.
     */
    static String containersMark(LabTracker labTracker, JsonNode status) {
        Set<String> accounts = ComposeFacts.accountServices(labTracker.getLabStarted() != null
                ? labTracker.getLabStarted().getComposeContent() : null);
        if (accounts.isEmpty()) {
            return null;
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode service : status.path("services")) {
            if (accounts.contains(service.path("service").asText())) {
                String id = service.path("id").asText("");
                if (id.isEmpty()) {
                    return null;
                }
                ids.add(service.path("service").asText() + ":" + id);
            }
        }
        if (ids.isEmpty()) {
            return null;
        }
        Collections.sort(ids);
        return String.join(",", ids);
    }

    @Override
    public LabActionResult start(LabTracker labTracker, RemoteServer server, String compose) {
        return start(labTracker, server, compose, List.of());
    }

    /**
     * As above, with networks stretched to the copy's Proxmox node (API.md, Shared segments). A copy the agent still
     * has is resumed as it is ({@code /start}, nothing recreated or replaced, and nothing removed when it fails);
     * otherwise the copy is deployed from this compose file and removed again when that fails.
     */
    public LabActionResult start(LabTracker labTracker, RemoteServer server, String compose, List<Map<String, Object>> segments) {
        String path = labPath(labTracker);
        if (deployed(labTracker)) {
            try {
                call(server, HttpMethod.GET, path, null, Pool.QUICK);
                return resume(labTracker, server, path);
            } catch (AgentException e) {
                if (!"not_found".equals(e.code())) {
                    return new LabActionResult(false, labTracker, "Resume failure: " + e.full()
                            + ". The copy was left as it was; resume it again, or stop it to start over");
                }
                // The host no longer has it: deploy a new one
            }
        }
        return deploy(labTracker, server, compose, segments, path);
    }

    /** Whether the tracker says a copy was deployed and not stopped since, as LabService decides it. */
    public static boolean deployed(LabTracker labTracker) {
        LabStatus status = labTracker.getLabStatus();
        return status != null && status != LabStatus.STOPPED && status != LabStatus.DELETED && status != LabStatus.NONE;
    }

    private LabActionResult resume(LabTracker labTracker, RemoteServer server, String path) {
        try {
            record(labTracker, call(server, HttpMethod.POST, path + "/start", null, Pool.LIFECYCLE));
            return new LabActionResult(true, labTracker, labTracker.getServices().toString());
        } catch (AgentException e) {
            String reason = reason(server, e);
            String logs = "images_missing".equals(e.code()) ? "" : logs(server, path);
            try {
                record(labTracker, call(server, HttpMethod.GET, path, null, Pool.QUICK));
            } catch (AgentException ignored) {
                // What it was last seen as stays
            }
            return new LabActionResult(false, labTracker, "Resume failure: " + reason
                    + ". The copy was left as it was; resume it again, or stop it to start over"
                    + (logs.isBlank() ? "" : "\n" + logs));
        }
    }

    private LabActionResult deploy(LabTracker labTracker, RemoteServer server, String compose,
                                   List<Map<String, Object>> segments, String path) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("compose", compose);
            if (!segments.isEmpty()) {
                body.put("segments", segments);
            }
            Map<String, String> credentials = bastionCredentials(labTracker, compose);
            if (credentials != null) {
                body.put("bastion", credentials);
            }
            call(server, HttpMethod.PUT, path, body, Pool.LIFECYCLE);
            JsonNode status = call(server, HttpMethod.POST, path + "/up", null, Pool.LIFECYCLE);
            labTracker.setServices(services(status));
            labTracker.setDockerBastion(bastion(status, credentials != null ? credentials.get("user") : null));
            labTracker.noteContainers(containersMark(labTracker, status));
            return new LabActionResult(true, labTracker, labTracker.getServices().toString());
        } catch (AgentException e) {
            String logs = "images_missing".equals(e.code()) ? "" : logs(server, path);
            String reason = reason(server, e);
            // Made by this call, so nothing of anyone's is lost
            try {
                call(server, HttpMethod.DELETE, path, null, Pool.LIFECYCLE);
            } catch (AgentException teardown) {
                LOGGER.error("Could not remove the failed copy {} on {}: {}", labTracker.getId(), server.getName(), teardown.full());
                return new LabActionResult(false, labTracker, "Critical failure: failed to tear down the copy (" + reason
                        + ") " + teardown.full());
            }
            labTracker.setServices(new ArrayList<>());
            labTracker.setDockerBastion(null);
            labTracker.setAccessPassword(null);
            return new LabActionResult(false, labTracker, "Start failure: " + reason + (logs.isBlank() ? "" : "\n" + logs));
        }
    }

    private static String reason(RemoteServer server, AgentException e) {
        return "images_missing".equals(e.code())
                ? server.getName() + " does not have " + String.join(", ", e.details()) + ". Load the images on the host"
                : e.full();
    }

    private String logs(RemoteServer server, String path) {
        try {
            return call(server, HttpMethod.GET, path + "/logs?tail=200", null, Pool.QUICK).path("logs").asText("");
        } catch (AgentException ignored) {
            // The copy may never have started
            return "";
        }
    }

    @Override
    public LabActionResult pause(LabTracker labTracker, RemoteServer server) {
        try {
            record(labTracker, call(server, HttpMethod.POST, labPath(labTracker) + "/stop", null, Pool.LIFECYCLE));
            return new LabActionResult(true, labTracker, "Lab paused");
        } catch (AgentException e) {
            return new LabActionResult(false, labTracker, "Failed to pause the lab: " + e.full());
        }
    }

    @Override
    public LabActionResult teardown(LabTracker labTracker, RemoteServer server) {
        try {
            JsonNode result = call(server, HttpMethod.DELETE, labPath(labTracker), null, Pool.LIFECYCLE);
            labTracker.setServices(new ArrayList<>());
            labTracker.setDockerBastion(null);
            labTracker.setAccessPassword(null);
            return new LabActionResult(true, labTracker, result.path("removed").asBoolean() ? "Removed" : "Nothing to remove");
        } catch (AgentException e) {
            return new LabActionResult(false, labTracker, "Failed to tear down the lab: " + e.full());
        }
    }

    @Override
    public Optional<List<DockerServiceInfo>> inspect(LabTracker labTracker, RemoteServer server) {
        try {
            JsonNode status = call(server, HttpMethod.GET, labPath(labTracker), null, Pool.QUICK);
            record(labTracker, status);
            return Optional.of(labTracker.getServices());
        } catch (AgentException e) {
            if ("not_found".equals(e.code())) {
                labTracker.setDockerBastion(null);
                return Optional.of(new ArrayList<>());
            }
            LOGGER.warn("Could not inspect {} on {}: {}", labTracker.getId(), server.getName(), e.full());
            return Optional.empty();
        }
    }

    List<DockerServiceInfo> services(JsonNode status) {
        List<DockerServiceInfo> services = new ArrayList<>();
        for (JsonNode service : status.path("services")) {
            services.add(mapper.convertValue(service, DockerServiceInfo.class));
        }
        return services;
    }

    @Override
    public String logs(LabTracker labTracker, RemoteServer server, String service) {
        String query = "?tail=1000" + (service == null || "all".equals(service) ? "" : "&service="
                + java.net.URLEncoder.encode(service, java.nio.charset.StandardCharsets.UTF_8));
        try {
            return call(server, HttpMethod.GET, labPath(labTracker) + "/logs" + query, null, Pool.QUICK).path("logs").asText("");
        } catch (AgentException e) {
            return e.full();
        }
    }

    @Override
    public RemoteCommandResponse restart(LabTracker labTracker, RemoteServer server, Collection<String> services) {
        try {
            JsonNode status = call(server, HttpMethod.POST, labPath(labTracker) + "/restart",
                    Map.of("services", List.copyOf(services)), Pool.LIFECYCLE);
            record(labTracker, status);
            return new RemoteCommandResponse("Restarted " + String.join(", ", services), "", 0);
        } catch (AgentException e) {
            return new RemoteCommandResponse("", e.full(), 1);
        }
    }

    @Override
    public List<RemoteCommandResponse> writeFiles(LabTracker labTracker, RemoteServer server, List<VolumeFile> files,
                                                  Collection<String> restart) {
        List<Map<String, String>> body = files.stream()
                .map(file -> Map.of("path", file.path(), "content", Base64.getEncoder().encodeToString(file.content())))
                .toList();
        try {
            JsonNode status = call(server, HttpMethod.PUT, labPath(labTracker) + "/files",
                    Map.of("files", body, "restart", List.copyOf(restart)), Pool.LIFECYCLE);
            labTracker.setServices(services(status));
            return List.of(new RemoteCommandResponse("Wrote " + files.size() + (files.size() == 1 ? " file" : " files")
                    + (restart.isEmpty() ? "" : " and restarted " + String.join(", ", restart)), "", 0));
        } catch (AgentException e) {
            return List.of(new RemoteCommandResponse("", e.full(), 1));
        }
    }

    /** What a lab's checker said about one run (API.md, Checks). */
    public record CheckResult(boolean passed, String message, String output, long durationMs) {
    }

    /**
     * Runs the lab's checker in the copy's runner container: {@code amaterasu-check <checkId>} with the code on
     * stdin. Throws AgentException when it could not judge: not_found (no copy or runner), timeout, busy,
     * checker_error, or the agent being unreachable.
     */
    public CheckResult runCheck(LabTracker labTracker, RemoteServer server, String checkId, String code, String player,
                                String team, int timeoutSeconds) {
        Map<String, Object> body = new HashMap<>();
        body.put("checkId", checkId);
        if (code != null) {
            body.put("code", code);
        }
        body.put("player", player != null ? player : "");
        body.put("team", team != null ? team : "");
        body.put("timeoutSeconds", timeoutSeconds);
        JsonNode result = call(server, HttpMethod.POST, labPath(labTracker) + "/check", body, Pool.CALLS);
        if (!result.path("pass").isBoolean()) {
            throw new AgentException("bad_response", "The agent on " + server.getName() + " sent no verdict", List.of());
        }
        return new CheckResult(result.path("pass").asBoolean(), result.path("message").asText(""),
                result.path("output").asText(""), result.path("durationMs").asLong());
    }

    /** One service's answer to an account action. */
    public record AccountResult(String service, boolean ok, Integer exitCode, String output) {
    }

    /**
     * Runs {@code amaterasu-account <action> <username>} in every running service of the copy labelled
     * amaterasu.accounts (API.md, Accounts). The password goes in the body only for add and is never logged.
     * Throws AgentException when the agent could not run it (not_found: no copy or no such service running).
     */
    public List<AccountResult> accounts(LabTracker labTracker, RemoteServer server, String action, String username,
                                        String password, String group) {
        Map<String, Object> body = new HashMap<>();
        body.put("action", action);
        body.put("username", username);
        if (password != null) {
            body.put("password", password);
        }
        if (group != null) {
            body.put("group", group);
        }
        JsonNode result = call(server, HttpMethod.POST, labPath(labTracker) + "/accounts", body, Pool.CALLS);
        List<AccountResult> results = new ArrayList<>();
        for (JsonNode service : result.path("services")) {
            results.add(new AccountResult(service.path("service").asText(""), service.path("ok").asBoolean(false),
                    service.path("exitCode").isNumber() ? service.path("exitCode").asInt() : null,
                    service.path("output").asText("")));
        }
        if (results.isEmpty()) {
            throw new AgentException("bad_response", "The agent on " + server.getName() + " ran " + action
                    + " in no service", List.of());
        }
        return results;
    }

    /** Open SSH sessions in the copy's bastion and accounts containers (API.md, Sessions). */
    public int sessions(LabTracker labTracker, RemoteServer server) {
        JsonNode result = call(server, HttpMethod.GET, labPath(labTracker) + "/sessions", null, Pool.QUICK);
        if (!result.path("sessions").isNumber()) {
            throw new AgentException("bad_response", "The agent on " + server.getName() + " gave no session count", List.of());
        }
        return result.path("sessions").asInt();
    }

    @Override
    public boolean inVolumes(LabTracker labTracker, String path) {
        // The agent refuses paths outside the copy's files, and symlinks
        return path != null && path.contains("/labs/" + labTracker.getId() + "/files/");
    }

    @Override
    public Map<String, Object> copyCompose(LabTracker labTracker, RemoteServer server) {
        JsonNode files = call(server, HttpMethod.GET, labPath(labTracker) + "/compose", null, Pool.QUICK);
        String yml = files.path("run").asText("");
        Map<String, Object> result = new HashMap<>();
        result.put("yml", yml);
        result.put("json", new Yaml().load(yml));
        return result;
    }
}
