package com.infernokun.amaterasu.services.alt;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.LabSegment;
import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.*;
import com.infernokun.amaterasu.services.BaseService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import javax.net.ssl.SSLContext;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
// Server calls only: no transaction of its own, which would hold a database connection for the whole call
@jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.SUPPORTS)
public class ProxmoxService extends BaseService {
    private static final Duration CLONE_TIMEOUT = Duration.ofMinutes(20);
    private static final Duration TASK_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration STATUS_TIMEOUT = Duration.ofMinutes(3);
    /** Clone POSTs per VM when the id from nextid was taken meanwhile. */
    static final int CLONE_ATTEMPTS = 3;
    /** Task polling for many deploys at once must leave room for console opens and status reads. */
    static final int MAX_CONNECTIONS_PER_NODE = 50;
    static final int MAX_CONNECTIONS = 200;
    /** How long a call waits for a free pooled connection before it fails. */
    static final Timeout CONNECTION_WAIT = Timeout.ofSeconds(10);
    private static final Pattern BRIDGE = Pattern.compile("bridge=([^,]+)");
    private static final Pattern LAB_BRIDGE = Pattern.compile("abr(\\d+)");
    private static final Pattern MAC = Pattern.compile("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}");
    private static final Pattern STATIC_IP = Pattern.compile("(?:^|,)ip=(\\d+\\.\\d+\\.\\d+\\.\\d+)/(\\d+)");
    /** How long a deploy waits for a bastion's guest agent to report its address. */
    private static final Duration GUEST_TIMEOUT = Duration.ofMinutes(3);
    private static final SecureRandom RANDOM = new SecureRandom();
    // No l, o, 0 or 1: easy to read off the screen and type
    private static final String PASSWORD_ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
    // Bridge numbers are picked from what exists on the node, so two deploys on one node must not pick at once
    private static final Map<String, Object> BRIDGE_LOCKS = new ConcurrentHashMap<>();

    private final RestTemplate restTemplate;
    private final AESUtil aesUtil;
    private Duration guestTimeout = GUEST_TIMEOUT;
    private long guestPollMillis = 3000;
    private long execPollMillis = 1000;
    private static final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public ProxmoxService(AESUtil aesUtil) {
        this(aesUtil, createRestTemplate());
    }

    public ProxmoxService(AESUtil aesUtil, RestTemplate restTemplate) {
        this.aesUtil = aesUtil;
        this.restTemplate = restTemplate;
    }

    /**
     * Hears the tracker each time a deploy records a VM id or bridge on it, so what exists can be saved before the
     * deploy ends; a restart mid-deploy then leaves nothing no copy knows about.
     */
    @FunctionalInterface
    public interface DeployProgress {
        void recorded(LabTracker labTracker);
    }

    private ObjectProvider<DeployProgress> deployProgress;

    @Autowired
    public void setDeployProgress(ObjectProvider<DeployProgress> deployProgress) {
        this.deployProgress = deployProgress;
    }

    void recorded(LabTracker labTracker) {
        if (deployProgress == null) {
            return;
        }
        try {
            deployProgress.ifAvailable(progress -> progress.recorded(labTracker));
        } catch (RuntimeException e) {
            LOGGER.warn("Could not save the progress of lab tracker {}: {}", labTracker.getId(), e.getMessage());
        }
    }

    /** For tests: how long a deploy waits for guest agents, and how often it asks. */
    void guestWait(Duration timeout, long pollMillis) {
        this.guestTimeout = timeout;
        this.guestPollMillis = pollMillis;
        this.execPollMillis = Math.min(execPollMillis, pollMillis);
    }

    private String api(RemoteServer remoteServer, String path) {
        return String.format("https://%s:8006/api2/json%s", remoteServer.getIpAddress(), path);
    }

    private String nodeApi(RemoteServer remoteServer, String path) {
        return api(remoteServer, "/nodes/" + remoteServer.getNodeName() + path);
    }

    static final String TOKEN_REJECTED = "Proxmox rejected the token. Use the full USER@REALM!TOKENID=SECRET";

    /** Privileges to list VMs and read the node, by ACL path. Without them the server is not usable. */
    static Map<String, List<String>> readPrivileges(String node) {
        Map<String, List<String>> needed = new LinkedHashMap<>();
        needed.put("/vms", List.of("VM.Audit"));
        needed.put("/nodes/" + node, List.of("Sys.Audit"));
        return needed;
    }

    /** Where PVE 8+ checks SDN.Use for a NIC on a plain Linux bridge: /sdn/zones/localnetwork/{bridge}. */
    static final String LOCAL_BRIDGES = "/sdn/zones/localnetwork";

    /** For the current Proxmox VE. */
    static Map<String, List<String>> deployPrivileges(String node) {
        return deployPrivileges(node, null);
    }

    /**
     * Privileges to clone, network, set the copy's cloud-init password, start, open and destroy lab VMs and add
     * their bridges. From PVE 8, putting a NIC on a bridge also needs SDN.Use on it; the lab bridges are made per
     * copy, so it is checked where they all inherit it. An unknown version is taken as current.
     */
    static Map<String, List<String>> deployPrivileges(String node, String version) {
        Map<String, List<String>> needed = new LinkedHashMap<>();
        needed.put("/vms", List.of("VM.Clone", "VM.Allocate", "VM.Config.Network", "VM.Config.Options",
                "VM.Config.Cloudinit", "VM.PowerMgmt", "VM.Console"));
        needed.put("/storage", List.of("Datastore.AllocateSpace"));
        needed.put("/nodes/" + node, List.of("Sys.Modify"));
        if (majorVersion(version) >= 8) {
            needed.put(LOCAL_BRIDGES, List.of("SDN.Use"));
        }
        return needed;
    }

    /** 8 for "8.2.4"; MAX_VALUE when unknown. */
    static int majorVersion(String version) {
        Matcher major = Pattern.compile("^(\\d+)").matcher(version != null ? version.trim() : "");
        return major.find() ? Integer.parseInt(major.group(1)) : Integer.MAX_VALUE;
    }

    /** A check of a Proxmox server, with the node status and version it read on the way. */
    public record NodeCheck(ServerCheck result, Map<String, Object> status, String version) {
        static NodeCheck failed(String reason) {
            return new NodeCheck(ServerCheck.failed(reason), null, null);
        }
    }

    public ServerCheck checkConnection(RemoteServer remoteServer) {
        return checkNode(remoteServer).result();
    }

    /**
     * Usable means the token is accepted, the node exists and the token can list VMs and read the node.
     * Missing deploy privileges only warn: such a server can still be watched.
     */
    public NodeCheck checkNode(RemoteServer remoteServer) {
        String version;
        try {
            Object value = getData(remoteServer, api(remoteServer, "/version")).get("version");
            version = value != null ? value.toString() : null;
        } catch (RestClientResponseException e) {
            return NodeCheck.failed(e.getStatusCode().value() == 401 ? TOKEN_REJECTED
                    : "Proxmox at " + address(remoteServer) + " answered " + e.getStatusCode().value() + " " + proxmoxMessage(e));
        } catch (RestClientException e) {
            return NodeCheck.failed(noAnswer(remoteServer));
        }

        Map<String, Object> status = null;
        try {
            status = getData(remoteServer, nodeApi(remoteServer, "/status"));
        } catch (RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code == 401) {
                return NodeCheck.failed(TOKEN_REJECTED);
            }
            // 403 is a missing Sys.Audit, named below. Anything else is a node name the host cannot route to
            if (code != 403) {
                return NodeCheck.failed("No node called " + remoteServer.getNodeName() + " on that host");
            }
        } catch (RestClientException e) {
            return NodeCheck.failed(noAnswer(remoteServer));
        }

        Map<String, List<String>> read = readPrivileges(remoteServer.getNodeName());
        Map<String, List<String>> deploy = deployPrivileges(remoteServer.getNodeName(), version);
        Map<String, Set<String>> privileges;
        try {
            Set<String> paths = new LinkedHashSet<>(read.keySet());
            paths.addAll(deploy.keySet());
            privileges = privilegesAt(remoteServer, paths);
        } catch (RestClientResponseException e) {
            return new NodeCheck(ServerCheck.failed(e.getStatusCode().value() == 401 ? TOKEN_REJECTED
                    : "Could not read the token's privileges: " + e.getStatusCode().value() + " " + proxmoxMessage(e)), status, version);
        } catch (RestClientException e) {
            return new NodeCheck(ServerCheck.failed(noAnswer(remoteServer)), status, version);
        }

        List<String> missingRead = missing(privileges, read);
        if (!missingRead.isEmpty()) {
            return new NodeCheck(ServerCheck.failed("The Proxmox token is missing " + String.join("; ", missingRead)), status, version);
        }
        List<String> missingDeploy = missing(privileges, deploy);
        return new NodeCheck(missingDeploy.isEmpty() ? ServerCheck.ok()
                : ServerCheck.warning("Can list VMs but can't deploy labs: missing " + String.join("; ", missingDeploy)),
                status, version);
    }

    private static final Pattern PVE_VERSION = Pattern.compile("pve-manager/([^/\\s]+)");
    private static final double GB = 1024d * 1024 * 1024;

    /**
     * Checks the node and reads its host stats from /nodes/{node}/status, in the units the Docker
     * stats script uses: GB for memory and disk, seconds for uptime.
     */
    public RemoteServerStats nodeStats(RemoteServer remoteServer) {
        NodeCheck check = checkNode(remoteServer);
        RemoteServerStats stats = new RemoteServerStats();
        stats.setHostname(remoteServer.getNodeName());
        stats.setOsName("Proxmox VE");
        stats.setStatus(check.result().connected() ? LabStatus.ACTIVE : LabStatus.OFFLINE);
        stats.setWarning(check.result().connected() ? check.result().warning() : check.result().reason());
        stats.setOsVersion(check.version());
        Map<String, Object> status = check.status();
        if (status == null) {
            return stats;
        }
        Matcher version = PVE_VERSION.matcher(String.valueOf(status.get("pveversion")));
        if (version.find()) {
            stats.setOsVersion(version.group(1));
        }
        stats.setCpu((int) number(section(status, "cpuinfo"), "cpus"));
        stats.setCpuUsagePercent(Math.round(number(status, "cpu") * 1000) / 10d);
        Map<String, Object> memory = section(status, "memory");
        stats.setTotalRam(gb(number(memory, "total")));
        stats.setUsedRam(gb(number(memory, "used")));
        // PVE 9 adds "available" (MemAvailable, as the Docker script reads); older nodes have only "free"
        stats.setAvailableRam(gb(memory.containsKey("available") ? number(memory, "available") : number(memory, "free")));
        Map<String, Object> rootfs = section(status, "rootfs");
        stats.setTotalDiskSpace(gb(number(rootfs, "total")));
        stats.setUsedDiskSpace(gb(number(rootfs, "used")));
        stats.setAvailableDiskSpace(gb(number(rootfs, "avail")));
        stats.setUptime((long) number(status, "uptime"));
        return stats;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> status, String key) {
        return status.get(key) instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static double number(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value != null ? Double.parseDouble(value.toString()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Bytes to GB with one decimal, as the Docker stats script reports. */
    private static float gb(double bytes) {
        return (float) (Math.round(bytes / GB * 10) / 10d);
    }

    /**
     * The token's effective privileges at each path, as PVE resolves them. An ACL on a deeper path replaces
     * what it inherits, so each path is read from /access/permissions, never derived from a parent.
     */
    Map<String, Set<String>> privilegesAt(RemoteServer remoteServer, Collection<String> paths) {
        Map<String, Object> all = getData(remoteServer, api(remoteServer, "/access/permissions"));
        Map<String, Set<String>> privileges = new LinkedHashMap<>();
        for (String path : paths) {
            Object at = all.get(path);
            if (at == null) {
                // Not listed: ask for that path itself
                at = getData(remoteServer, api(remoteServer, "/access/permissions?path=" + path)).get(path);
            }
            // Values are the propagate flag, so a 0 is still held at this path
            privileges.put(path, at instanceof Map<?, ?> map
                    ? map.keySet().stream().map(String::valueOf).collect(Collectors.toSet()) : Set.of());
        }
        return privileges;
    }

    /** "VM.Clone, VM.Allocate on /vms" for each path that lacks some of what is needed. */
    static List<String> missing(Map<String, Set<String>> held, Map<String, List<String>> needed) {
        List<String> missing = new ArrayList<>();
        needed.forEach((path, privileges) -> {
            List<String> lacking = privileges.stream()
                    .filter(privilege -> !held.getOrDefault(path, Set.of()).contains(privilege))
                    .toList();
            if (!lacking.isEmpty()) {
                missing.add(String.join(", ", lacking) + " on " + path);
            }
        });
        return missing;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getData(RemoteServer remoteServer, String url) {
        ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(createHeaders(remoteServer)), new ParameterizedTypeReference<>() { });
        Object data = response.getBody() != null ? response.getBody().get("data") : null;
        if (!(data instanceof Map<?, ?> map)) {
            throw new RestClientException("Proxmox sent no data for " + url);
        }
        return (Map<String, Object>) map;
    }

    private static String address(RemoteServer remoteServer) {
        return remoteServer.getIpAddress() + ":8006";
    }

    private static String noAnswer(RemoteServer remoteServer) {
        return "No answer from " + address(remoteServer) + ". Check the address and that the node is up";
    }

    static final String CANNOT_SEE_VMS = "The Proxmox token can't see VMs (missing VM.Audit on /vms)";

    /** The node's VMs. PVE leaves out VMs the token may not audit, so an empty list is checked against its privileges. */
    public List<ProxmoxVM> getVMs(RemoteServer remoteServer) {
        HttpEntity<String> entity = new HttpEntity<>(createHeaders(remoteServer));
        ResponseEntity<ProxmoxResponse> response = restTemplate.exchange(
                nodeApi(remoteServer, "/qemu"), HttpMethod.GET, entity, ProxmoxResponse.class);

        List<ProxmoxVM> vms = response.getBody() != null && response.getBody().getData() != null
                ? response.getBody().getData() : List.of();
        if (vms.isEmpty() && !canAuditVms(remoteServer)) {
            throw new IllegalStateException(CANNOT_SEE_VMS);
        }
        return vms;
    }

    private boolean canAuditVms(RemoteServer remoteServer) {
        try {
            return privilegesAt(remoteServer, List.of("/vms")).get("/vms").contains("VM.Audit");
        } catch (RestClientException e) {
            // Unknown: report the list as it came
            LOGGER.warn("Could not read the token's privileges on {}: {}", remoteServer.getName(), e.getMessage());
            return true;
        }
    }

    public List<ProxmoxVM> getVMTemplates(RemoteServer remoteServer) {
        return getVMs(remoteServer).stream()
                .filter(ProxmoxVM::isTemplate)
                .collect(Collectors.toList());
    }

    /**
     * Returns the current state of the given VMs, skipping only those Proxmox says do not exist.
     * Any other failure throws, so callers never mistake an unreadable VM for a destroyed one.
     */
    public List<ProxmoxVM> getVMsByIds(RemoteServer remoteServer, List<Integer> vmIds) {
        HttpEntity<String> entity = new HttpEntity<>(createHeaders(remoteServer));
        List<ProxmoxVM> found = new ArrayList<>();
        for (Integer vmid : vmIds) {
            try {
                ResponseEntity<Map<String, ProxmoxVM>> response = restTemplate.exchange(
                        nodeApi(remoteServer, "/qemu/" + vmid + "/status/current"), HttpMethod.GET, entity,
                        new ParameterizedTypeReference<>() { });
                if (response.getBody() == null || response.getBody().get("data") == null) {
                    throw new IllegalStateException("Could not read VM " + vmid + " on " + remoteServer.getName()
                            + ": Proxmox sent no VM status");
                }
                found.add(response.getBody().get("data"));
            } catch (RestClientResponseException e) {
                if (!vmDoesNotExist(e)) {
                    throw new IllegalStateException("Could not read VM " + vmid + " on " + remoteServer.getName()
                            + ": " + e.getStatusCode().value() + " " + proxmoxMessage(e));
                }
                LOGGER.info("VM {} no longer exists on {}", vmid, remoteServer.getName());
            } catch (RestClientException e) {
                throw new IllegalStateException("Could not read VM " + vmid + " on " + remoteServer.getName()
                        + ": no answer from " + remoteServer.getIpAddress() + " (" + e.getMessage() + ")");
            }
        }
        return found;
    }

    /** The line in a clone's description that names the copy it was made for. */
    static final String COPY_MARK = "amaterasu-copy:";

    /** "Pivot for Red Fox", then the copy's mark. */
    static String cloneDescription(LabTracker labTracker) {
        String description = labTracker.getLabStarted().getName() + " for " + ownerLabel(labTracker);
        return labTracker.getId() != null ? description + "\n" + COPY_MARK + " " + labTracker.getId() : description;
    }

    /** The copy id a description is marked with; null when it has no mark. */
    static String copyMarkOf(String description) {
        if (description == null) {
            return null;
        }
        for (String line : description.split("\\R")) {
            String text = line.trim();
            if (text.startsWith(COPY_MARK)) {
                return text.substring(COPY_MARK.length()).trim();
            }
        }
        return null;
    }

    /**
     * The copy's VMs as they are now. PVE hands a free id to the next clone, so a tracked id counts only while its VM
     * is still the copy's (see {@link #owns}); ids that are gone or now hold another VM are dropped from the tracker.
     * A VM that cannot be read throws, as in {@link #getVMsByIds}.
     */
    public List<ProxmoxVM> ownVMs(RemoteServer remoteServer, LabTracker labTracker) {
        List<ProxmoxVM> own = checkedVMs(remoteServer, labTracker, true);
        Set<Integer> kept = own.stream().map(ProxmoxVM::getVmid).collect(Collectors.toSet());
        if (kept.size() != labTracker.getVms().size()) {
            labTracker.setVms(new ArrayList<>(labTracker.getVms().stream().filter(vm -> kept.contains(vm.getVmid())).toList()));
        }
        return own;
    }

    /**
     * The tracked VMs that still exist and are the copy's, as Proxmox reports them now; the tracker is left as it is.
     * Without {@code always}, only a VM whose name changed is checked further, for the minute poll.
     */
    public List<ProxmoxVM> checkedVMs(RemoteServer remoteServer, LabTracker labTracker, boolean always) {
        Map<Integer, ProxmoxVM> tracked = new HashMap<>();
        labTracker.getVms().forEach(vm -> tracked.put(vm.getVmid(), vm));
        List<ProxmoxVM> own = new ArrayList<>();
        for (ProxmoxVM vm : getVMsByIds(remoteServer, vmIds(labTracker))) {
            ProxmoxVM before = tracked.get(vm.getVmid());
            boolean renamed = before != null && before.getName() != null && !before.getName().equals(vm.getName());
            Boolean owned = vm.isTemplate() ? Boolean.FALSE
                    : always || renamed ? owns(remoteServer, labTracker, before, vm.getVmid()) : Boolean.TRUE;
            if (Boolean.TRUE.equals(owned)) {
                own.add(vm);
            } else if (Boolean.FALSE.equals(owned)) {
                LOGGER.warn("VM {} on {} is no longer part of lab tracker {}", vm.getVmid(), remoteServer.getName(),
                        labTracker.getId());
            }
        }
        return own;
    }

    /** Whether VM {@code vmid} is one the copy tracks and still the VM it cloned. Unreadable throws. */
    public boolean isOwnVm(RemoteServer remoteServer, LabTracker labTracker, int vmid) {
        ProxmoxVM tracked = labTracker.getVms().stream().filter(vm -> vm.getVmid() == vmid).findFirst().orElse(null);
        return tracked != null && Boolean.TRUE.equals(owns(remoteServer, labTracker, tracked, vmid));
    }

    /**
     * Whether a VM is the one the copy cloned: its description carries the copy's mark. VMs cloned before clones were
     * marked count while they keep the name the copy knows them by (or it knows none). null when the VM is gone.
     */
    private Boolean owns(RemoteServer remoteServer, LabTracker labTracker, ProxmoxVM tracked, int vmid) {
        ProxmoxVMConfig config;
        try {
            config = getVmConfigById(remoteServer, vmid);
        } catch (RestClientResponseException e) {
            if (vmDoesNotExist(e)) {
                return null;
            }
            throw new IllegalStateException("Could not read VM " + vmid + " on " + remoteServer.getName()
                    + ": " + e.getStatusCode().value() + " " + proxmoxMessage(e));
        } catch (RestClientException e) {
            throw new IllegalStateException("Could not read VM " + vmid + " on " + remoteServer.getName()
                    + ": no answer from " + remoteServer.getIpAddress() + " (" + e.getMessage() + ")");
        }
        if (config == null) {
            throw new IllegalStateException("Could not read VM " + vmid + " on " + remoteServer.getName());
        }
        String mark = copyMarkOf(config.getDescription());
        if (mark != null) {
            return mark.equals(labTracker.getId());
        }
        return tracked == null || tracked.getName() == null || tracked.getName().equals(config.getName());
    }

    /** PVE answers 500 "Configuration file '…/123.conf' does not exist" for a missing VM. 595 and the rest are not "gone". */
    static boolean vmDoesNotExist(RestClientResponseException e) {
        int code = e.getStatusCode().value();
        return code == 404 || (code == 500 && (String.valueOf(e.getStatusText()) + " " + e.getResponseBodyAsString())
                .contains("does not exist"));
    }

    /** Proxmox's own error text: the body's message, else the status line. */
    static String proxmoxMessage(RestClientResponseException e) {
        try {
            Object message = objectMapper.readValue(e.getResponseBodyAsString(), Map.class).get("message");
            if (message != null && !message.toString().isBlank()) {
                return message.toString().trim();
            }
        } catch (Exception ignored) {
            // Not JSON
        }
        String text = e.getStatusText();
        return text != null && !text.isBlank() ? text.trim() : e.getResponseBodyAsString().trim();
    }

    public ProxmoxVMConfig getVmConfigById(RemoteServer remoteServer, Integer vmid) {
        HttpEntity<String> entity = new HttpEntity<>(createHeaders(remoteServer));
        ResponseEntity<Map<String, ProxmoxVMConfig>> response = restTemplate.exchange(
                nodeApi(remoteServer, "/qemu/" + vmid + "/config"), HttpMethod.GET, entity,
                new ParameterizedTypeReference<>() { });

        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new ResourceNotFoundException("Proxmox id does not exist");
        }
        return response.getBody().get("data");
    }

    public List<ProxmoxNetwork> getNodeNetworks(RemoteServer remoteServer) {
        return readNetwork(remoteServer).interfaces();
    }

    /** The node's interfaces as /etc/network/interfaces.new has them, and the diff not applied yet. */
    private record NodeNetwork(List<ProxmoxNetwork> interfaces, String changes) { }

    private NodeNetwork readNetwork(RemoteServer remoteServer) {
        HttpEntity<String> entity = new HttpEntity<>(createHeaders(remoteServer));
        ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                nodeApi(remoteServer, "/network"), HttpMethod.GET, entity, new ParameterizedTypeReference<>() { });

        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new ResourceNotFoundException("Could not read node networks");
        }
        List<ProxmoxNetwork> interfaces = objectMapper.convertValue(
                response.getBody().get("data"),
                objectMapper.getTypeFactory().constructCollectionType(List.class, ProxmoxNetwork.class));
        // PVE sets "changes" beside "data" only while edits are pending
        Object changes = response.getBody().get("changes");
        return new NodeNetwork(interfaces != null ? interfaces : List.of(), changes != null ? changes.toString() : null);
    }

    private static final Pattern IFACE_LINE = Pattern.compile("^iface\\s+(\\S+)");
    private static final Pattern AUTO_LINE = Pattern.compile("^(?:auto|allow-\\S+)\\s+(.+)$");
    // How Proxmox lists a NIC it detects (Wi-Fi, a spare port) whenever it rewrites the file
    private static final Pattern DETECTED_NIC = Pattern.compile("^iface\\s+\\S+\\s+inet6?\\s+manual$");
    /** Stands for changed lines whose stanza the diff does not show. */
    static final String UNKNOWN_INTERFACE = "?";

    /**
     * Interfaces a pending interfaces diff touches. Lines are credited to the stanza they sit in;
     * a changed line outside any visible stanza, or a diff that cannot be read, counts as {@link #UNKNOWN_INTERFACE}.
     */
    static Set<String> touchedInterfaces(String changes) {
        Set<String> touched = new LinkedHashSet<>();
        if (changes == null || changes.isBlank()) {
            return touched;
        }
        boolean inHunk = false;
        String stanza = null;
        for (String line : changes.split("\\R")) {
            if (line.startsWith("@@")) {
                inHunk = true;
                stanza = null;
                continue;
            }
            if (!inHunk || line.startsWith("\\")) {
                continue;
            }
            char kind = line.isEmpty() ? ' ' : line.charAt(0);
            if (kind != ' ' && kind != '+' && kind != '-') {
                touched.add(UNKNOWN_INTERFACE);
                continue;
            }
            boolean changed = kind != ' ';
            String text = line.isEmpty() ? "" : line.substring(1).trim();
            Matcher iface = IFACE_LINE.matcher(text);
            Matcher auto = AUTO_LINE.matcher(text);
            if (iface.find()) {
                stanza = iface.group(1);
                // An added bare stanza brings nothing up; options or an auto line under it still count
                if (changed && !(kind == '+' && DETECTED_NIC.matcher(text).matches())) {
                    touched.add(stanza);
                }
            } else if (auto.find()) {
                if (changed) {
                    touched.addAll(Arrays.asList(auto.group(1).trim().split("\\s+")));
                }
            } else if (text.isEmpty()) {
                stanza = null;
            } else if (changed && !(stanza == null && text.startsWith("#"))) { // a comment outside stanzas changes nothing
                touched.add(stanza != null ? stanza : UNKNOWN_INTERFACE);
            }
        }
        if (!inHunk) {
            touched.add(UNKNOWN_INTERFACE);
        }
        return touched;
    }

    /** Throws when edits other than to {@code own} bridges wait in interfaces.new: a reload would apply them too. */
    private static void requireNoOtherNetworkChanges(RemoteServer remoteServer, String changes, Collection<String> own) {
        String problem = otherNetworkChanges(remoteServer, changes, own);
        if (problem != null) {
            throw new IllegalStateException(problem);
        }
    }

    private static String otherNetworkChanges(RemoteServer remoteServer, String changes, Collection<String> own) {
        Set<String> others = touchedInterfaces(changes);
        others.removeIf(iface -> own.contains(iface) && LAB_BRIDGE.matcher(iface).matches());
        if (others.isEmpty()) {
            return null;
        }
        List<String> named = others.stream().filter(iface -> !UNKNOWN_INTERFACE.equals(iface)).toList();
        return "Proxmox has unapplied network changes on " + remoteServer.getNodeName()
                + (named.isEmpty() ? "" : " (" + String.join(", ", named) + ")")
                + "; apply or revert them in the Proxmox UI first";
    }

    /**
     * Asks the node for a VNC ticket for one VM. The ticket opens the node's vncwebsocket once,
     * for the same API token, and doubles as the VNC password.
     */
    public ProxmoxVncTicket createVncProxy(RemoteServer remoteServer, int vmid) {
        requireProxmox(remoteServer);
        HttpHeaders headers = createHeaders(remoteServer);
        String body = "{\"websocket\":1}";
        headers.setContentLength(body.getBytes(StandardCharsets.UTF_8).length);
        ResponseEntity<Map<String, Map<String, Object>>> response = restTemplate.exchange(
                nodeApi(remoteServer, "/qemu/" + vmid + "/vncproxy"), HttpMethod.POST, new HttpEntity<>(body, headers),
                new ParameterizedTypeReference<>() { });
        Map<String, Object> data = response.getBody() != null ? response.getBody().get("data") : null;
        if (data == null || data.get("ticket") == null || data.get("port") == null) {
            throw new IllegalStateException("Proxmox did not return a console ticket");
        }
        return new ProxmoxVncTicket(String.valueOf(data.get("port")), String.valueOf(data.get("ticket")),
                data.get("user") != null ? String.valueOf(data.get("user")) : null);
    }

    /** The node's websocket for a ticket from {@link #createVncProxy}. */
    public java.net.URI vncWebSocketUri(RemoteServer remoteServer, int vmid, ProxmoxVncTicket ticket) {
        return java.net.URI.create(String.format("wss://%s:8006/api2/json/nodes/%s/qemu/%d/vncwebsocket?port=%s&vncticket=%s",
                remoteServer.getIpAddress(), remoteServer.getNodeName(), vmid,
                java.net.URLEncoder.encode(ticket.port(), StandardCharsets.UTF_8),
                java.net.URLEncoder.encode(ticket.ticket(), StandardCharsets.UTF_8)));
    }

    /** The Authorization header value for the node's API token. */
    public String authorization(RemoteServer remoteServer) {
        return createHeaders(remoteServer).getFirst(HttpHeaders.AUTHORIZATION);
    }

    /**
     * Clones the lab's templates onto private bridges and starts them. Clones and bridges are
     * recorded on the tracker as they are created, so a failed deploy can still be torn down.
     */
    public LabActionResult deployProxmoxLab(LabTracker labTracker, RemoteServer remoteServer) {
        return deployProxmoxLab(labTracker, remoteServer, Map.of());
    }

    /** As above; {@code shared} maps template bridges to SDN vnets made beforehand (a mixed copy's segments). */
    public LabActionResult deployProxmoxLab(LabTracker labTracker, RemoteServer remoteServer, Map<String, String> shared) {
        requireProxmox(remoteServer);
        List<String> responses = new ArrayList<>();
        int failures = 0;

        try {
            List<Integer> templateIds = labTracker.getLabStarted().getVmIds();
            Map<Integer, ProxmoxVM> templates = getVMTemplates(remoteServer).stream()
                    .collect(Collectors.toMap(ProxmoxVM::getVmid, vm -> vm, (a, b) -> a));
            List<Integer> missing = templateIds.stream().filter(id -> !templates.containsKey(id)).toList();
            if (missing.isEmpty() && templateIds.isEmpty()) {
                return failed(labTracker, "Lab has no VM templates");
            }
            if (!missing.isEmpty()) {
                return failed(labTracker, "Templates not found on " + remoteServer.getName() + ": " + missing);
            }

            Map<Integer, ProxmoxVMConfig> templateConfigs = new LinkedHashMap<>();
            for (Integer id : templateIds) {
                templateConfigs.put(id, getVmConfigById(remoteServer, id));
            }

            // A bastion's uplink keeps its bridge, so it needs no lab bridge of its own
            Set<String> sourceBridges = new LinkedHashSet<>();
            templateConfigs.values().forEach(config -> config.getNetworks().forEach((nic, net) -> {
                String bridge = bridgeOf(net);
                if (bridge != null && !config.isUplink(nic) && !shared.containsKey(bridge)) {
                    sourceBridges.add(bridge);
                }
            }));

            Map<String, String> bridgeMap = createLabBridges(remoteServer, sourceBridges, labTracker, responses);
            if (bridgeMap.size() != sourceBridges.size()) {
                return failed(labTracker, "Failed to create lab networks\n" + String.join("\n", responses));
            }
            bridgeMap.putAll(shared);

            List<ProxmoxVM> clones = new ArrayList<>();
            labTracker.setVms(clones);
            // New VMs: player logins made in earlier ones are gone
            labTracker.newDeployment();

            // One password per copy, for every clone whose template has a cloud-init user
            String password = null;
            labTracker.setAccessPassword(null);
            if (templateConfigs.values().stream().anyMatch(ProxmoxVMConfig::hasCiuser)) {
                password = newPassword();
                labTracker.setAccessPassword(aesUtil.encrypt(password));
            }

            for (Integer templateId : templateIds) {
                ProxmoxVM template = templates.get(templateId);
                String name = sanitizeName(ownerLabel(labTracker) + "-"
                        + labTracker.getLabStarted().getName() + "-" + template.getName());

                int newVmid = 0;
                ResponseEntity<ProxmoxActionResponse> clone = null;
                // nextid and the clone are two calls, so another deploy can take the id in between
                for (int attempt = 1; attempt <= CLONE_ATTEMPTS; attempt++) {
                    newVmid = nextVmid(remoteServer);
                    clone = sendProxmoxRequest(
                            nodeApi(remoteServer, "/qemu/" + templateId + "/clone"),
                            Map.of("newid", newVmid, "name", name, "description", cloneDescription(labTracker)),
                            HttpMethod.POST, remoteServer);
                    responses.add("Clone " + template.getName() + " -> " + newVmid + ": " + describe(clone));
                    if (clone.getStatusCode().is2xxSuccessful() || !idTaken(clone)) {
                        break;
                    }
                }
                if (!clone.getStatusCode().is2xxSuccessful()) {
                    failures++;
                    continue;
                }
                ProxmoxVMConfig source = templateConfigs.get(templateId);
                ProxmoxVM copy = labCopy(newVmid, template, source);
                copy.setConfigured(false);
                copy.setDeploymentSize(templateIds.size());
                clones.add(copy);
                recorded(labTracker);

                Boolean cloned = taskResult(remoteServer, upid(clone), CLONE_TIMEOUT);
                if (!Boolean.TRUE.equals(cloned)) {
                    if (Boolean.FALSE.equals(cloned)) {
                        // PVE removed the failed clone, so its id is free for the next one
                        clones.remove(copy);
                        recorded(labTracker);
                        responses.add("Clone of " + template.getName() + " failed");
                    } else {
                        responses.add("Clone of " + template.getName() + " did not finish");
                    }
                    failures++;
                    continue;
                }

                ResponseEntity<ProxmoxActionResponse> update = sendProxmoxRequest(
                        nodeApi(remoteServer, "/qemu/" + newVmid + "/config"),
                        labNetworkConfig(source, bridgeMap, new HashSet<>(shared.values())),
                        HttpMethod.PUT, remoteServer);
                responses.add("Network config " + newVmid + ": " + describe(update));
                if (!update.getStatusCode().is2xxSuccessful()) {
                    failures++;
                    continue;
                }

                // Before the first start, so cloud-init applies it on first boot
                if (password != null && source.hasCiuser()) {
                    ResponseEntity<ProxmoxActionResponse> secret = sendProxmoxRequest(
                            nodeApi(remoteServer, "/qemu/" + newVmid + "/config"), Map.of("cipassword", password),
                            HttpMethod.PUT, remoteServer);
                    responses.add("Password for " + source.getCiuser() + " on " + newVmid + ": "
                            + secret.getStatusCode().value());
                    if (!secret.getStatusCode().is2xxSuccessful()) {
                        failures++;
                        continue;
                    }
                }

                copy.setConfigured(true);
                recorded(labTracker);
                if (copy.isBastion()) {
                    readMacs(remoteServer, copy, responses);
                }
            }

            boolean running = false;
            if (failures == 0) {
                failures += startVMs(clones, remoteServer, responses);
                running = failures == 0 && waitForVMsToReachStatus(clones, remoteServer, "running");
            }
            refreshVMs(labTracker, remoteServer);
            if (running) {
                awaitGuests(labTracker, remoteServer, responses);
            }

            return LabActionResult.builder()
                    .labTracker(labTracker)
                    .isSuccessful(failures == 0 && running)
                    .output(String.join("\n", responses))
                    .build();
        } catch (Exception e) {
            LOGGER.error("Deploy of lab tracker {} failed", labTracker.getId(), e);
            responses.add("Deploy failed: " + e.getMessage());
            return failed(labTracker, String.join("\n", responses));
        }
    }

    /** Starts the lab's existing VMs, for example after it was paused. */
    public LabActionResult resumeProxmoxLab(LabTracker labTracker, RemoteServer remoteServer) {
        requireProxmox(remoteServer);
        List<String> responses = new ArrayList<>();
        try {
            List<ProxmoxVM> current = ownVMs(remoteServer, labTracker);
            if (!deploymentComplete(labTracker)) {
                return redeploy(labTracker, remoteServer);
            }
            List<ProxmoxVM> notRunning = current.stream().filter(vm -> !"running".equals(vm.getStatus())).toList();
            int failures = startVMs(notRunning, remoteServer, responses);
            boolean running = failures == 0 && waitForVMsToReachStatus(labTracker.getVms(), remoteServer, "running");
            refreshVMs(labTracker, remoteServer);
            if (running) {
                awaitGuests(labTracker, remoteServer, responses);
            }
            return LabActionResult.builder()
                    .labTracker(labTracker)
                    .isSuccessful(running)
                    .output(String.join("\n", responses))
                    .build();
        } catch (Exception e) {
            return failed(labTracker, "Resume failed: " + e.getMessage());
        }
    }

    /**
     * Whether the copy's VMs are all its last deploy was to make, each set up in full, and none has gone since.
     * VMs deployed before this was kept count when there are as many as the lab has templates.
     */
    static boolean deploymentComplete(LabTracker labTracker) {
        List<ProxmoxVM> vms = labTracker.getVms();
        if (vms.isEmpty()) {
            return false;
        }
        if (vms.stream().anyMatch(vm -> vm.getDeploymentSize() == null)) {
            return vms.size() == labTracker.getLabStarted().getVmIds().size();
        }
        return vms.stream().allMatch(vm -> Boolean.TRUE.equals(vm.getConfigured()) && vm.getDeploymentSize() == vms.size());
    }

    /**
     * A copy whose deploy stopped partway (or that lost a VM) is not resumed as it is: it could come up missing a
     * machine, with a NIC still on the template's bridge or without its password. A VM copy is torn down and deployed
     * again; a mixed copy's shared networks belong to the whole copy, so it is left for a rebuild.
     */
    private LabActionResult redeploy(LabTracker labTracker, RemoteServer remoteServer) {
        String reason = "The copy is missing machines or did not finish deploying";
        if (labTracker.getLabStarted().getLabType() != LabType.VIRTUAL_MACHINE) {
            return failed(labTracker, reason + "; rebuild it to deploy it again");
        }
        List<String> output = new ArrayList<>(List.of(reason + "; deploying it again"));
        LabActionResult down = teardownProxmoxLab(labTracker, remoteServer);
        output.add(down.getOutput());
        if (!down.isSuccessful()) {
            return failed(labTracker, String.join("\n", output));
        }
        LabActionResult up = deployProxmoxLab(labTracker, remoteServer);
        output.add(up.getOutput());
        return LabActionResult.builder().labTracker(labTracker).isSuccessful(up.isSuccessful())
                .output(String.join("\n", output)).build();
    }

    /** Shuts the VMs down gracefully and keeps their disks, so progress survives. */
    public LabActionResult pauseProxmoxLab(LabTracker labTracker, RemoteServer remoteServer) {
        requireProxmox(remoteServer);
        List<String> responses = new ArrayList<>();
        int failures = 0;
        try {
            List<ProxmoxVM> own = ownVMs(remoteServer, labTracker);
            // All at once: each guest may take minutes to shut down
            List<String> shutdowns = new ArrayList<>();
            for (ProxmoxVM vm : own) {
                if (!"running".equals(vm.getStatus())) {
                    continue;
                }
                ResponseEntity<ProxmoxActionResponse> shutdown = sendProxmoxRequest(
                        nodeApi(remoteServer, "/qemu/" + vm.getVmid() + "/status/shutdown"),
                        Map.of("timeout", 120, "forceStop", 1), HttpMethod.POST, remoteServer);
                responses.add("Shutdown " + vm.getVmid() + ": " + describe(shutdown));
                if (shutdown.getStatusCode().is2xxSuccessful()) {
                    shutdowns.add(upid(shutdown));
                } else {
                    failures++;
                }
            }
            for (boolean worked : waitForTasks(remoteServer, shutdowns, TASK_TIMEOUT)) {
                failures += worked ? 0 : 1;
            }
            boolean stopped = failures == 0 && waitForVMsToReachStatus(own, remoteServer, "stopped");
            refreshVMs(labTracker, remoteServer);
            return LabActionResult.builder()
                    .labTracker(labTracker)
                    .isSuccessful(stopped)
                    .output(String.join("\n", responses))
                    .build();
        } catch (Exception e) {
            return failed(labTracker, "Pause failed: " + e.getMessage());
        }
    }

    /** Destroys the lab's VMs and private bridges. The next start deploys fresh clones. */
    public LabActionResult teardownProxmoxLab(LabTracker labTracker, RemoteServer remoteServer) {
        requireProxmox(remoteServer);
        List<String> responses = new ArrayList<>();
        int failures = 0;
        try {
            // Stops, then destroys, each sent all at once and waited for together
            List<ProxmoxVM> own = ownVMs(remoteServer, labTracker);
            Set<Integer> notStopped = new HashSet<>();
            List<ProxmoxVM> stopping = new ArrayList<>();
            List<String> stops = new ArrayList<>();
            for (ProxmoxVM vm : own) {
                if ("stopped".equals(vm.getStatus())) {
                    continue;
                }
                ResponseEntity<ProxmoxActionResponse> stop = sendProxmoxRequest(
                        nodeApi(remoteServer, "/qemu/" + vm.getVmid() + "/status/stop"), Map.of(),
                        HttpMethod.POST, remoteServer);
                responses.add("Stop " + vm.getVmid() + ": " + describe(stop));
                if (stop.getStatusCode().is2xxSuccessful()) {
                    stopping.add(vm);
                    stops.add(upid(stop));
                } else {
                    notStopped.add(vm.getVmid());
                }
            }
            boolean[] stopped = waitForTasks(remoteServer, stops, TASK_TIMEOUT);
            for (int i = 0; i < stopped.length; i++) {
                if (!stopped[i]) {
                    notStopped.add(stopping.get(i).getVmid());
                }
            }
            failures += notStopped.size();
            List<String> destroys = new ArrayList<>();
            for (ProxmoxVM vm : own) {
                if (notStopped.contains(vm.getVmid())) {
                    continue;
                }
                ResponseEntity<ProxmoxActionResponse> destroy = sendProxmoxRequest(
                        nodeApi(remoteServer, "/qemu/" + vm.getVmid() + "?purge=1&destroy-unreferenced-disks=1"),
                        null, HttpMethod.DELETE, remoteServer);
                responses.add("Destroy " + vm.getVmid() + ": " + describe(destroy));
                if (destroy.getStatusCode().is2xxSuccessful()) {
                    destroys.add(upid(destroy));
                } else {
                    failures++;
                }
            }
            for (boolean worked : waitForTasks(remoteServer, destroys, TASK_TIMEOUT)) {
                failures += worked ? 0 : 1;
            }

            if (failures == 0) {
                labTracker.setVms(new ArrayList<>());
                labTracker.setAccessPassword(null);
                if (removeLabBridges(remoteServer, labTracker, responses)) {
                    labTracker.setBridges(new ArrayList<>());
                } else {
                    failures++;
                }
                if (!removeSegments(remoteServer, labTracker, responses)) {
                    failures++;
                }
            } else {
                refreshVMs(labTracker, remoteServer);
            }

            return LabActionResult.builder()
                    .labTracker(labTracker)
                    .isSuccessful(failures == 0)
                    .output(String.join("\n", responses))
                    .build();
        } catch (Exception e) {
            return failed(labTracker, "Teardown failed: " + e.getMessage());
        }
    }

    // --- Shared segments (mixed labs): one SDN VXLAN vnet per network shared with a Docker host -----------

    static final String SEGMENT_ZONE = "amlabs";
    static final int SEGMENT_VNI_BASE = 4100000;
    static final int SEGMENT_VNI_COUNT = 99999;

    /** The bridges the templates' lab NICs are on (not a bastion's uplink). */
    public Set<String> templateBridges(RemoteServer remoteServer, List<Integer> templateIds) {
        Set<String> bridges = new LinkedHashSet<>();
        for (Integer id : templateIds) {
            ProxmoxVMConfig config = getVmConfigById(remoteServer, id);
            config.getNetworks().forEach((nic, net) -> {
                String bridge = bridgeOf(net);
                if (bridge != null && !config.isUplink(nic)) {
                    bridges.add(bridge);
                }
            });
        }
        return bridges;
    }

    /**
     * Makes a vnet in the {@value #SEGMENT_ZONE} VXLAN zone for each of {@code networks} (template bridge to compose
     * network), with {@code dockerPeer} among the zone's peers, and applies the SDN. VNIs in {@code taken} are skipped
     * (other copies', on any node). Returns the segments made; fewer than asked means it failed and undid its vnets.
     */
    public List<LabSegment> createSegments(RemoteServer remoteServer, LabTracker labTracker, Map<String, String> networks,
                                           String dockerPeer, Set<Integer> taken, List<String> responses) {
        requireProxmox(remoteServer);
        List<LabSegment> made = new ArrayList<>();
        synchronized (bridgeLock(remoteServer)) {
            if (!ensureSegmentZone(remoteServer, dockerPeer, responses)) {
                return made;
            }
            Set<Integer> used = new HashSet<>(taken);
            getList(remoteServer, api(remoteServer, "/cluster/sdn/vnets")).forEach(vnet -> {
                Object tag = vnet.get("tag");
                if (tag != null) {
                    used.add(Integer.parseInt(tag.toString()));
                }
            });
            int next = SEGMENT_VNI_BASE + 1;
            for (Map.Entry<String, String> entry : networks.entrySet()) {
                while (used.contains(next)) {
                    next++;
                }
                if (next > SEGMENT_VNI_BASE + SEGMENT_VNI_COUNT) {
                    responses.add("No free VXLAN id left");
                    break;
                }
                int vni = next;
                used.add(vni);
                String vnet = String.format("amx%05d", vni - SEGMENT_VNI_BASE);
                ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(api(remoteServer, "/cluster/sdn/vnets"),
                        Map.of("vnet", vnet, "zone", SEGMENT_ZONE, "tag", vni, "alias", "amaterasu lab " + labTracker.getId()),
                        HttpMethod.POST, remoteServer);
                responses.add("Create vnet " + vnet + " (VXLAN " + vni + ") for " + entry.getKey() + ": " + describe(response));
                if (!response.getStatusCode().is2xxSuccessful()) {
                    break;
                }
                made.add(new LabSegment(entry.getKey(), entry.getValue(), vnet, vni));
                // Saved as each exists, so a restart before the first clone still leaves a record of it
                labTracker.setSegments(new ArrayList<>(made));
                recorded(labTracker);
            }
            labTracker.setSegments(new ArrayList<>(made));
            if (made.size() != networks.size() || !applySdn(remoteServer, responses)) {
                removeSegments(remoteServer, labTracker, responses);
                return new ArrayList<>();
            }
        }
        return made;
    }

    private boolean ensureSegmentZone(RemoteServer remoteServer, String dockerPeer, List<String> responses) {
        Map<String, Object> zone = getList(remoteServer, api(remoteServer, "/cluster/sdn/zones")).stream()
                .filter(z -> SEGMENT_ZONE.equals(z.get("zone")))
                .findFirst().orElse(null);
        if (zone == null) {
            ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(api(remoteServer, "/cluster/sdn/zones"),
                    Map.of("zone", SEGMENT_ZONE, "type", "vxlan", "mtu", 1450,
                            "peers", remoteServer.getIpAddress() + "," + dockerPeer),
                    HttpMethod.POST, remoteServer);
            responses.add("Create SDN zone " + SEGMENT_ZONE + ": " + describe(response));
            return response.getStatusCode().is2xxSuccessful();
        }
        if (!"vxlan".equals(zone.get("type"))) {
            responses.add("SDN zone " + SEGMENT_ZONE + " exists but is not a VXLAN zone");
            return false;
        }
        Set<String> peers = new LinkedHashSet<>(List.of(String.valueOf(zone.getOrDefault("peers", "")).split("[,\\s]+")));
        peers.remove("");
        if (peers.contains(dockerPeer) && peers.contains(remoteServer.getIpAddress())) {
            return true;
        }
        peers.add(remoteServer.getIpAddress());
        peers.add(dockerPeer);
        ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(
                api(remoteServer, "/cluster/sdn/zones/" + SEGMENT_ZONE), Map.of("peers", String.join(",", peers)),
                HttpMethod.PUT, remoteServer);
        responses.add("Add " + dockerPeer + " to SDN zone " + SEGMENT_ZONE + ": " + describe(response));
        return response.getStatusCode().is2xxSuccessful();
    }

    /** Removes the copy's vnets and applies the SDN; the zone stays for other copies. */
    public boolean removeSegments(RemoteServer remoteServer, LabTracker labTracker, List<String> responses) {
        List<LabSegment> segments = labTracker.getSegments() == null ? List.of() : labTracker.getSegments();
        if (segments.isEmpty()) {
            return true;
        }
        synchronized (bridgeLock(remoteServer)) {
            Set<String> existing = getList(remoteServer, api(remoteServer, "/cluster/sdn/vnets")).stream()
                    .map(v -> String.valueOf(v.get("vnet"))).collect(Collectors.toSet());
            boolean ok = true;
            for (LabSegment segment : segments) {
                if (!existing.contains(segment.vnet())) {
                    continue;
                }
                ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(
                        api(remoteServer, "/cluster/sdn/vnets/" + segment.vnet()), null, HttpMethod.DELETE, remoteServer);
                responses.add("Remove vnet " + segment.vnet() + ": " + describe(response));
                ok &= response.getStatusCode().is2xxSuccessful();
            }
            ok &= applySdn(remoteServer, responses);
            if (ok) {
                labTracker.setSegments(new ArrayList<>());
                recorded(labTracker);
            }
            return ok;
        }
    }

    private boolean applySdn(RemoteServer remoteServer, List<String> responses) {
        ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(
                api(remoteServer, "/cluster/sdn"), Map.of(), HttpMethod.PUT, remoteServer);
        responses.add("Apply SDN: " + describe(response));
        return response.getStatusCode().is2xxSuccessful() && waitForTask(remoteServer, upid(response), TASK_TIMEOUT);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getList(RemoteServer remoteServer, String url) {
        ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(createHeaders(remoteServer)), new ParameterizedTypeReference<>() { });
        Object data = response.getBody() != null ? response.getBody().get("data") : null;
        if (!(data instanceof List<?> list)) {
            throw new RestClientException("Proxmox sent no list for " + url);
        }
        return (List<Map<String, Object>>) list;
    }

    private Map<String, String> createLabBridges(RemoteServer remoteServer, Set<String> sourceBridges,
                                                 LabTracker labTracker, List<String> responses) {
        Map<String, String> bridgeMap = new LinkedHashMap<>();
        if (sourceBridges.isEmpty()) {
            return bridgeMap;
        }
        synchronized (bridgeLock(remoteServer)) {
            NodeNetwork network = readNetwork(remoteServer);
            // Numbers past any leftover, so a copy that still lists one never shares its number
            int next = labBridgeNumbers(network.interfaces()).max().orElse(-1) + 1;
            LeftoverBridges leftovers = leftoverBridges(network, labTracker.getBridges());
            if (!leftovers.added().isEmpty()) {
                takeBack(remoteServer, leftovers.added(), responses);
                network = readNetwork(remoteServer);
            }
            List<String> allowed = new ArrayList<>(labTracker.getBridges());
            allowed.addAll(leftovers.removed());
            requireNoOtherNetworkChanges(remoteServer, network.changes(), allowed);

            List<String> created = new ArrayList<>(labTracker.getBridges());
            labTracker.setBridges(created);
            for (String source : sourceBridges) {
                String bridge = "abr" + next++;
                // No address and no ports: an isolated segment that only this lab's VMs join
                Map<String, Object> payload = Map.of("iface", bridge, "type", "bridge", "autostart", 1,
                        "comments", BRIDGE_COMMENT + labTracker.getId());
                ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(
                        nodeApi(remoteServer, "/network"), payload, HttpMethod.POST, remoteServer);
                responses.add("Create bridge " + bridge + " for " + source + ": " + describe(response));
                if (!response.getStatusCode().is2xxSuccessful()) {
                    break;
                }
                bridgeMap.put(source, bridge);
                created.add(bridge);
                recorded(labTracker);
            }

            // Someone may have edited the node's network since the check above
            List<String> ours = new ArrayList<>(created);
            ours.addAll(leftovers.removed());
            String problem = otherNetworkChanges(remoteServer, readNetwork(remoteServer).changes(), ours);
            if (problem != null) {
                responses.add(problem);
                for (String bridge : bridgeMap.values()) {
                    ResponseEntity<ProxmoxActionResponse> undo = sendProxmoxRequest(
                            nodeApi(remoteServer, "/network/" + bridge), null, HttpMethod.DELETE, remoteServer);
                    responses.add("Take back bridge " + bridge + ": " + describe(undo));
                    if (undo.getStatusCode().is2xxSuccessful()) {
                        created.remove(bridge);
                    }
                }
                labTracker.setBridges(created);
                recorded(labTracker);
                bridgeMap.clear();
            } else if (!applyNetworkChanges(remoteServer, responses)) {
                bridgeMap.clear();
            }
        }
        return bridgeMap;
    }

    static final String BRIDGE_COMMENT = "amaterasu lab ";

    private static java.util.stream.IntStream labBridgeNumbers(List<ProxmoxNetwork> interfaces) {
        return interfaces.stream()
                .map(ProxmoxNetwork::getIface)
                .filter(Objects::nonNull)
                .map(LAB_BRIDGE::matcher)
                .filter(Matcher::matches)
                .mapToInt(m -> Integer.parseInt(m.group(1)));
    }

    /** Unapplied lab bridge edits no copy is working on: bridges only in interfaces.new, and removals. */
    record LeftoverBridges(List<String> added, List<String> removed) { }

    /**
     * With the node's bridge lock held, a pending edit to a lab bridge that is not {@code own} was left by a start or
     * stop that never got to reload the network (REST restarted, the reload failed). Unapplied, it would block every
     * start on the node. A bridge only in interfaces.new (not up, with a copy's comment) is unused and can be taken
     * back; a pending removal is finished by the next reload.
     */
    static LeftoverBridges leftoverBridges(NodeNetwork network, Collection<String> own) {
        Map<String, ProxmoxNetwork> listed = new HashMap<>();
        network.interfaces().forEach(iface -> listed.put(iface.getIface(), iface));
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (String iface : touchedInterfaces(network.changes())) {
            if (own.contains(iface) || !LAB_BRIDGE.matcher(iface).matches()) {
                continue;
            }
            ProxmoxNetwork entry = listed.get(iface);
            if (entry == null) {
                removed.add(iface);
            } else if (!Integer.valueOf(1).equals(entry.getActive()) && entry.getComments() != null
                    && entry.getComments().trim().startsWith(BRIDGE_COMMENT)) {
                added.add(iface);
            }
        }
        return new LeftoverBridges(added, removed);
    }

    private void takeBack(RemoteServer remoteServer, List<String> bridges, List<String> responses) {
        for (String bridge : bridges) {
            ResponseEntity<ProxmoxActionResponse> undo = sendProxmoxRequest(
                    nodeApi(remoteServer, "/network/" + bridge), null, HttpMethod.DELETE, remoteServer);
            responses.add("Take back unapplied bridge " + bridge + " left by an earlier start: " + describe(undo));
        }
    }

    private boolean removeLabBridges(RemoteServer remoteServer, LabTracker labTracker, List<String> responses) {
        List<String> bridges = labTracker.getBridges().stream()
                .filter(bridge -> LAB_BRIDGE.matcher(bridge).matches())
                .toList();
        if (bridges.isEmpty()) {
            return true;
        }
        synchronized (bridgeLock(remoteServer)) {
            NodeNetwork network = readNetwork(remoteServer);
            // A bridge whose comment names another copy got this number after ours was gone
            Set<String> existing = network.interfaces().stream()
                    .filter(iface -> iface.getComments() == null || !iface.getComments().trim().startsWith(BRIDGE_COMMENT)
                            || iface.getComments().trim().equals(BRIDGE_COMMENT + labTracker.getId()))
                    .map(ProxmoxNetwork::getIface)
                    .collect(Collectors.toSet());
            List<String> present = bridges.stream().filter(existing::contains).toList();
            // A removal still pending from an earlier attempt needs the reload too
            boolean pending = touchedInterfaces(network.changes()).stream().anyMatch(bridges::contains);
            if (present.isEmpty() && !pending) {
                return true;
            }
            String problem = otherNetworkChanges(remoteServer, network.changes(), bridges);
            if (problem != null) {
                responses.add(problem);
                return false;
            }
            boolean ok = true;
            for (String bridge : present) {
                ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(
                        nodeApi(remoteServer, "/network/" + bridge), null, HttpMethod.DELETE, remoteServer);
                responses.add("Remove bridge " + bridge + ": " + describe(response));
                ok &= response.getStatusCode().is2xxSuccessful();
            }
            problem = otherNetworkChanges(remoteServer, readNetwork(remoteServer).changes(), bridges);
            if (problem != null) {
                responses.add(problem);
                return false;
            }
            return applyNetworkChanges(remoteServer, responses) && ok;
        }
    }

    /** One lock per server: nodes are separate hosts, so bridge work on one never waits for another. */
    static Object bridgeLock(RemoteServer remoteServer) {
        String key = remoteServer.getId() != null ? remoteServer.getId() : remoteServer.getIpAddress();
        return BRIDGE_LOCKS.computeIfAbsent(String.valueOf(key), k -> new Object());
    }

    private boolean applyNetworkChanges(RemoteServer remoteServer, List<String> responses) {
        ResponseEntity<ProxmoxActionResponse> response = sendProxmoxRequest(
                nodeApi(remoteServer, "/network"), Map.of(), HttpMethod.PUT, remoteServer);
        responses.add("Apply network changes: " + describe(response));
        return response.getStatusCode().is2xxSuccessful() && waitForTask(remoteServer, upid(response), TASK_TIMEOUT);
    }

    private int startVMs(List<ProxmoxVM> vms, RemoteServer remoteServer, List<String> responses) {
        int failures = 0;
        for (ProxmoxVM vm : vms) {
            ResponseEntity<ProxmoxActionResponse> start = sendProxmoxRequest(
                    nodeApi(remoteServer, "/qemu/" + vm.getVmid() + "/status/start"), Map.of(),
                    HttpMethod.POST, remoteServer);
            responses.add("Start " + vm.getVmid() + ": " + describe(start));
            if (!start.getStatusCode().is2xxSuccessful() || !waitForTask(remoteServer, upid(start), TASK_TIMEOUT)) {
                failures++;
            }
        }
        return failures;
    }

    private int nextVmid(RemoteServer remoteServer) {
        HttpEntity<String> entity = new HttpEntity<>(createHeaders(remoteServer));
        ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                api(remoteServer, "/cluster/nextid"), HttpMethod.GET, entity, new ParameterizedTypeReference<>() { });
        if (response.getBody() == null || response.getBody().get("data") == null) {
            throw new IllegalStateException("Proxmox did not return a free VM id");
        }
        return Integer.parseInt(response.getBody().get("data").toString());
    }

    /** Waits for an asynchronous Proxmox task. Calls that return no task id finished synchronously. */
    private boolean waitForTask(RemoteServer remoteServer, String upid, Duration timeout) {
        return Boolean.TRUE.equals(taskResult(remoteServer, upid, timeout));
    }

    /** Whether the task worked; null when it did not end in time or could not be read, so its outcome is unknown. */
    private Boolean taskResult(RemoteServer remoteServer, String upid, Duration timeout) {
        if (upid == null || !upid.startsWith("UPID:")) {
            return true;
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Map<String, Object> data = readTask(remoteServer, upid);
            if (data != null && "stopped".equals(data.get("status"))) {
                return taskSucceeded(upid, data.get("exitstatus"));
            }
            if (!sleep(2000)) {
                return null;
            }
        }
        LOGGER.warn("Timed out waiting for Proxmox task {}", upid);
        return null;
    }

    /** Waits for several tasks together; whether each worked, in order. A call with no task id finished already. */
    private boolean[] waitForTasks(RemoteServer remoteServer, List<String> upids, Duration timeout) {
        boolean[] worked = new boolean[upids.size()];
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < upids.size(); i++) {
            String upid = upids.get(i);
            if (upid == null || !upid.startsWith("UPID:")) {
                worked[i] = true;
            } else {
                pending.add(i);
            }
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!pending.isEmpty()) {
            for (Iterator<Integer> it = pending.iterator(); it.hasNext(); ) {
                int i = it.next();
                Map<String, Object> data = readTask(remoteServer, upids.get(i));
                if (data != null && "stopped".equals(data.get("status"))) {
                    worked[i] = taskSucceeded(upids.get(i), data.get("exitstatus"));
                    it.remove();
                }
            }
            if (!pending.isEmpty() && (System.nanoTime() >= deadline || !sleep(2000))) {
                LOGGER.warn("Timed out waiting for {} Proxmox task(s)", pending.size());
                break;
            }
        }
        return worked;
    }

    /** A task's status, or null when it could not be read. */
    private Map<String, Object> readTask(RemoteServer remoteServer, String upid) {
        try {
            ResponseEntity<Map<String, Map<String, Object>>> response = restTemplate.exchange(
                    nodeApi(remoteServer, "/tasks/" + upid + "/status"), HttpMethod.GET,
                    new HttpEntity<>(createHeaders(remoteServer)), new ParameterizedTypeReference<>() { });
            return response.getBody() != null ? response.getBody().get("data") : null;
        } catch (RestClientException e) {
            LOGGER.warn("Could not read Proxmox task {}: {}", upid, e.getMessage());
            return null;
        }
    }

    /** PVE ends a task with "OK", "WARNINGS: n" when it worked but logged warnings, or the error. */
    boolean taskSucceeded(String upid, Object exitstatus) {
        String status = exitstatus != null ? exitstatus.toString().trim() : "";
        if ("OK".equals(status)) {
            return true;
        }
        if (status.startsWith("WARNINGS")) {
            LOGGER.warn("Proxmox task {} worked with {}", upid, status);
            return true;
        }
        LOGGER.warn("Proxmox task {} ended with {}", upid, status);
        return false;
    }

    private boolean waitForVMsToReachStatus(List<ProxmoxVM> vms, RemoteServer remoteServer, String targetStatus) {
        Set<Integer> ids = vms.stream().map(ProxmoxVM::getVmid).collect(Collectors.toSet());
        long deadline = System.nanoTime() + STATUS_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            long matching = getVMs(remoteServer).stream()
                    .filter(vm -> ids.contains(vm.getVmid()))
                    .filter(vm -> targetStatus.equalsIgnoreCase(vm.getStatus()))
                    .count();
            if (matching == ids.size()) {
                return true;
            }
            if (!sleep(2000)) {
                return false;
            }
        }
        return false;
    }

    private void refreshVMs(LabTracker labTracker, RemoteServer remoteServer) {
        try {
            // Ids Proxmox says are gone are dropped: PVE gives them to the next clone
            List<ProxmoxVM> current = getVMsByIds(remoteServer, vmIds(labTracker));
            labTracker.setVms(new ArrayList<>(keepLabDetails(labTracker.getVms(), current)));
        } catch (Exception e) {
            LOGGER.warn("Could not refresh VMs for lab tracker {}: {}", labTracker.getId(), e.getMessage());
        }
    }

    /** The tracked copy of a clone: its role, login user and whether its guest agent is watched. */
    static ProxmoxVM labCopy(int vmid, ProxmoxVM template, ProxmoxVMConfig source) {
        ProxmoxVM copy = new ProxmoxVM(vmid, template);
        copy.setTemplate(0);
        if (source.hasCiuser()) {
            copy.setCiuser(source.getCiuser());
        }
        if (source.isAgentEnabled()) {
            copy.setGuestAgent(true);
            copy.setReady(false);
        }
        copy.setAccounts(source.isAccounts());
        copy.setWindows(source.isWindows());
        if (source.isBastion()) {
            copy.setRole(ProxmoxVM.BASTION);
            String uplink = source.getNetworks().get(ProxmoxVMConfig.UPLINK_NIC);
            copy.setUplinkBridge(uplink != null ? bridgeOf(uplink) : null);
            copy.setAccessPort(source.getSshPort());
            copy.setLabSubnet(source.getIpconfigs().entrySet().stream()
                    .filter(entry -> !source.isUplink("net" + entry.getKey().substring("ipconfig".length())))
                    .sorted(Map.Entry.comparingByKey())
                    .map(entry -> staticSubnet(entry.getValue()))
                    .filter(Objects::nonNull)
                    .findFirst().orElse(null));
        }
        return copy;
    }

    /**
     * A clone's NICs: each moves to its lab bridge except a bastion's uplink, and none keeps the
     * template's MAC, so PVE generates a fresh one per clone.
     */
    static Map<String, Object> labNetworkConfig(ProxmoxVMConfig source, Map<String, String> bridgeMap) {
        return labNetworkConfig(source, bridgeMap, Set.of());
    }

    /** NICs moved onto a {@code vnets} bridge take its MTU (1450 for VXLAN) with mtu=1. */
    static Map<String, Object> labNetworkConfig(ProxmoxVMConfig source, Map<String, String> bridgeMap, Set<String> vnets) {
        Map<String, Object> config = new TreeMap<>();
        source.getNetworks().forEach((nic, value) -> {
            String fresh = withoutMac(value);
            String bridge = bridgeOf(fresh);
            if (bridge != null && !source.isUplink(nic)) {
                // Never leave a lab NIC on the template's bridge
                if (!bridgeMap.containsKey(bridge)) {
                    throw new IllegalStateException("No lab bridge for " + nic + " on " + bridge);
                }
                fresh = BRIDGE.matcher(fresh).replaceFirst("bridge=" + Matcher.quoteReplacement(bridgeMap.get(bridge)));
                if (vnets.contains(bridgeMap.get(bridge))) {
                    fresh = withMtuFromBridge(fresh);
                }
            }
            config.put(nic, fresh);
        });
        config.put("agent", "1");
        return config;
    }

    static String withMtuFromBridge(String nic) {
        List<String> kept = new ArrayList<>();
        for (String part : nic.split(",")) {
            if (!part.trim().startsWith("mtu=")) {
                kept.add(part);
            }
        }
        kept.add("mtu=1");
        return String.join(",", kept);
    }

    /** "virtio=BC:24:11:D1:F1:8C,bridge=vmbr0,firewall=1" becomes "virtio,bridge=vmbr0,firewall=1". */
    static String withoutMac(String nic) {
        List<String> kept = new ArrayList<>();
        for (String part : nic.split(",")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2 && kv[0].trim().equals("macaddr")) {
                continue;
            }
            kept.add(kv.length == 2 && MAC.matcher(kv[1].trim()).matches() ? kv[0].trim() : part);
        }
        return String.join(",", kept);
    }

    static String bridgeOf(String nic) {
        Matcher matcher = BRIDGE.matcher(nic);
        return matcher.find() ? matcher.group(1) : null;
    }

    static String macOf(String nic) {
        for (String part : nic.split(",")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2 && MAC.matcher(kv[1].trim()).matches()) {
                return kv[1].trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    /** "ip=172.16.0.1/24,gw=..." gives 172.16.0.0/24; dhcp and IPv6 give null. */
    static String staticSubnet(String ipconfig) {
        Matcher matcher = STATIC_IP.matcher(ipconfig);
        return matcher.find() ? subnet(matcher.group(1), Integer.parseInt(matcher.group(2))) : null;
    }

    static String subnet(String ip, int prefix) {
        if (prefix < 0 || prefix > 32) {
            return null;
        }
        String[] octets = ip.split("\\.");
        if (octets.length != 4) {
            return null;
        }
        long address = 0;
        for (String octet : octets) {
            address = (address << 8) | (Integer.parseInt(octet) & 0xff);
        }
        long mask = prefix == 0 ? 0 : (0xffffffffL << (32 - prefix)) & 0xffffffffL;
        long network = address & mask;
        return String.format("%d.%d.%d.%d/%d", network >> 24 & 0xff, network >> 16 & 0xff, network >> 8 & 0xff,
                network & 0xff, prefix);
    }

    /** Four groups of four from an alphabet without look-alikes: about 80 bits. */
    public static String newPassword() {
        StringBuilder password = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            if (i > 0 && i % 4 == 0) {
                password.append('-');
            }
            password.append(PASSWORD_ALPHABET.charAt(RANDOM.nextInt(PASSWORD_ALPHABET.length())));
        }
        return password.toString();
    }

    /** Reads the MACs PVE generated for a clone, to find its interfaces in the guest agent's answer. */
    private boolean readMacs(RemoteServer remoteServer, ProxmoxVM vm, List<String> responses) {
        try {
            Map<String, String> macs = new TreeMap<>();
            getVmConfigById(remoteServer, vm.getVmid()).getNetworks().forEach((nic, value) -> {
                String mac = macOf(value);
                if (mac != null) {
                    macs.put(nic, mac);
                }
            });
            vm.setMacs(macs);
            return true;
        } catch (RuntimeException e) {
            if (responses != null) {
                responses.add("Could not read the MACs of " + vm.getVmid() + ": " + e.getMessage());
            }
            return false;
        }
    }

    /**
     * Waits up to {@link #GUEST_TIMEOUT} for every bastion's address. A lab without one gets a single
     * readiness pass; either way the minute cron fills in what is still missing.
     */
    private void awaitGuests(LabTracker labTracker, RemoteServer remoteServer, List<String> responses) {
        List<ProxmoxVM> vms = labTracker.getVms();
        long deadline = System.nanoTime() + guestTimeout.toNanos();
        while (true) {
            updateGuests(remoteServer, vms);
            boolean waiting = vms.stream().anyMatch(vm -> vm.isBastion() && vm.getAccessAddress() == null);
            if (!waiting || System.nanoTime() >= deadline || !sleep(guestPollMillis)) {
                break;
            }
        }
        vms.stream().filter(ProxmoxVM::isBastion).forEach(vm -> responses.add(vm.getAccessAddress() != null
                ? "Bastion " + vm.getName() + " is at " + vm.getAccessAddress()
                : "Bastion " + vm.getName() + " has no address yet; it shows once its guest agent answers"));
    }

    /**
     * Fresh status reads with what the tracker learned about each VM, then one pass over the guest
     * agents. For the minute cron.
     */
    public List<ProxmoxVM> refreshLabVMs(RemoteServer remoteServer, List<ProxmoxVM> tracked, List<ProxmoxVM> current) {
        List<ProxmoxVM> vms = keepLabDetails(tracked, current);
        updateGuests(remoteServer, vms);
        return vms;
    }

    private static List<ProxmoxVM> keepLabDetails(List<ProxmoxVM> tracked, List<ProxmoxVM> current) {
        Map<Integer, ProxmoxVM> byId = new HashMap<>();
        tracked.forEach(vm -> byId.put(vm.getVmid(), vm));
        return current.stream().map(vm -> vm.keepLabDetails(byId.get(vm.getVmid()))).collect(Collectors.toList());
    }

    /**
     * Asks the guest agent of each running VM that is not ready yet, and of each bastion still without
     * an address. An answer means ready; a bastion's address is the IPv4 on the interface whose MAC is
     * its uplink's.
     */
    void updateGuests(RemoteServer remoteServer, List<ProxmoxVM> vms) {
        for (ProxmoxVM vm : vms) {
            boolean watched = vm.isGuestAgent() && !Boolean.TRUE.equals(vm.getReady());
            boolean needsAddress = vm.isBastion() && vm.getAccessAddress() == null;
            if (!"running".equals(vm.getStatus()) || (!watched && !needsAddress)) {
                continue;
            }
            List<Map<String, Object>> interfaces = guestInterfaces(remoteServer, vm.getVmid());
            if (vm.isGuestAgent()) {
                vm.setReady(interfaces != null);
            }
            if (interfaces == null || !vm.isBastion()) {
                continue;
            }
            if ((vm.getMacs() == null || vm.getMacs().isEmpty()) && !readMacs(remoteServer, vm, null)) {
                continue;
            }
            Map<String, Object> uplink = ipv4(interfaces, vm.getMacs().get(ProxmoxVMConfig.UPLINK_NIC));
            if (uplink != null) {
                vm.setAccessAddress(String.valueOf(uplink.get("ip-address")));
            }
            // The lab subnet hint: the first other NIC with an IPv4
            vm.getMacs().entrySet().stream()
                    .filter(entry -> !ProxmoxVMConfig.UPLINK_NIC.equals(entry.getKey()))
                    .map(entry -> ipv4(interfaces, entry.getValue()))
                    .filter(address -> address != null && address.get("prefix") instanceof Number)
                    .map(address -> subnet(String.valueOf(address.get("ip-address")), ((Number) address.get("prefix")).intValue()))
                    .filter(Objects::nonNull)
                    .findFirst()
                    .ifPresent(vm::setLabSubnet);
        }
    }

    /** What a command run through a guest agent did. */
    public record GuestRun(int exitCode, String out, String err) {
    }

    /** A guest-agent call that failed; {@code retryable} while the agent may just not be up yet. */
    public static class GuestAgentException extends RuntimeException {
        private final boolean retryable;

        public GuestAgentException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    /**
     * Runs a command in a VM through its guest agent (POST …/agent/exec, then …/agent/exec-status) and waits up to
     * {@code timeout} for it to finish. {@code stdin} goes as input-data, never in the command; neither the request
     * body nor stdin is logged.
     */
    @SuppressWarnings("unchecked")
    public GuestRun guestExec(RemoteServer remoteServer, int vmid, List<String> command, String stdin, Duration timeout) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("command", command);
        if (stdin != null) {
            body.put("input-data", stdin);
        }
        Object pid;
        try {
            HttpHeaders headers = createHeaders(remoteServer);
            ResponseEntity<Map<String, Object>> started = restTemplate.exchange(
                    nodeApi(remoteServer, "/qemu/" + vmid + "/agent/exec"), HttpMethod.POST,
                    new HttpEntity<>(objectMapper.writeValueAsString(body), headers), new ParameterizedTypeReference<>() { });
            Object data = started.getBody() != null ? started.getBody().get("data") : null;
            pid = data instanceof Map<?, ?> map ? map.get("pid") : null;
        } catch (RestClientResponseException e) {
            throw guestFailure(vmid, e);
        } catch (RestClientException e) {
            throw new GuestAgentException("No answer from " + address(remoteServer) + " for VM " + vmid, true);
        } catch (JsonProcessingException e) {
            throw new GuestAgentException("Could not write the command for VM " + vmid, false);
        }
        if (pid == null) {
            throw new GuestAgentException("VM " + vmid + "'s guest agent started no process", true);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            try {
                Map<String, Object> status = getData(remoteServer,
                        nodeApi(remoteServer, "/qemu/" + vmid + "/agent/exec-status?pid=" + pid));
                if (truthy(status.get("exited"))) {
                    int code = status.get("exitcode") instanceof Number n ? n.intValue()
                            : status.get("signal") != null ? 128 : -1;
                    return new GuestRun(code, text(status.get("out-data")), text(status.get("err-data")));
                }
            } catch (RestClientResponseException e) {
                throw guestFailure(vmid, e);
            } catch (RestClientException e) {
                LOGGER.debug("exec-status of VM {} on {}: {}", vmid, remoteServer.getName(), e.getMessage());
            }
            if (System.nanoTime() >= deadline || !sleep(execPollMillis)) {
                throw new GuestAgentException("The command in VM " + vmid + " did not finish within "
                        + timeout.toSeconds() + " s", false);
            }
        }
    }

    /** PVE's "QEMU guest agent is not running" and qmp timeouts mean the guest is still booting. */
    static GuestAgentException guestFailure(int vmid, RestClientResponseException e) {
        String message = proxmoxMessage(e);
        String lower = message.toLowerCase(Locale.ROOT);
        boolean retryable = lower.contains("guest agent is not running") || lower.contains("timeout")
                || lower.contains("qmp") || e.getStatusCode().value() == 595;
        if (e.getStatusCode().value() == 403) {
            message += " (the token needs VM.Monitor on Proxmox 8, or VM.GuestAgent.Unrestricted on Proxmox 9)";
        }
        return new GuestAgentException("VM " + vmid + ": " + message, retryable);
    }

    private static boolean truthy(Object value) {
        return value instanceof Boolean b ? b : value instanceof Number n ? n.intValue() != 0
                : value != null && ("1".equals(value.toString()) || "true".equalsIgnoreCase(value.toString()));
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }

    /** GET …/agent/network-get-interfaces; null while the agent does not answer. */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> guestInterfaces(RemoteServer remoteServer, int vmid) {
        try {
            Object result = getData(remoteServer, nodeApi(remoteServer, "/qemu/" + vmid + "/agent/network-get-interfaces"))
                    .get("result");
            return result instanceof List<?> list ? (List<Map<String, Object>>) list : null;
        } catch (RestClientException e) {
            LOGGER.debug("Guest agent of VM {} on {} did not answer: {}", vmid, remoteServer.getName(), e.getMessage());
            return null;
        }
    }

    /** The first usable IPv4 of the interface with this MAC. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> ipv4(List<Map<String, Object>> interfaces, String mac) {
        if (mac == null) {
            return null;
        }
        for (Map<String, Object> iface : interfaces) {
            if (!mac.equalsIgnoreCase(String.valueOf(iface.get("hardware-address")))
                    || !(iface.get("ip-addresses") instanceof List<?> addresses)) {
                continue;
            }
            for (Object entry : addresses) {
                if (entry instanceof Map<?, ?> address && "ipv4".equals(address.get("ip-address-type"))) {
                    String ip = String.valueOf(address.get("ip-address"));
                    if (!ip.startsWith("127.") && !ip.startsWith("169.254.")) {
                        return (Map<String, Object>) address;
                    }
                }
            }
        }
        return null;
    }

    private static List<Integer> vmIds(LabTracker labTracker) {
        return labTracker.getVms().stream().map(ProxmoxVM::getVmid).toList();
    }

    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void requireProxmox(RemoteServer remoteServer) {
        if (remoteServer.getServerType() != ServerType.PROXMOX) {
            throw new IllegalArgumentException("Invalid server type");
        }
    }

    private static LabActionResult failed(LabTracker labTracker, String output) {
        return LabActionResult.builder().labTracker(labTracker).isSuccessful(false).output(output).build();
    }

    /** PVE's 500 "unable to create VM 105: config file already exists" when a clone's new id is taken. */
    static boolean idTaken(ResponseEntity<ProxmoxActionResponse> response) {
        return !response.getStatusCode().is2xxSuccessful() && String.valueOf(upid(response)).contains("already exists");
    }

    private static String upid(ResponseEntity<ProxmoxActionResponse> response) {
        return response.getBody() != null ? response.getBody().getData() : null;
    }

    private static String describe(ResponseEntity<ProxmoxActionResponse> response) {
        String body = response.getBody() != null ? response.getBody().getData() : null;
        return response.getStatusCode().value() + (body != null && !body.isBlank() ? " " + body : "");
    }

    private ResponseEntity<ProxmoxActionResponse> sendProxmoxRequest(String url, Map<String, Object> payload,
                                                                     HttpMethod httpMethod, RemoteServer remoteServer) {
        try {
            HttpHeaders headers = createHeaders(remoteServer);
            HttpEntity<String> entity;
            if (payload != null && (httpMethod == HttpMethod.POST || httpMethod == HttpMethod.PUT)) {
                String jsonPayload = objectMapper.writeValueAsString(payload);
                headers.setContentLength(jsonPayload.getBytes(StandardCharsets.UTF_8).length);
                entity = new HttpEntity<>(jsonPayload, headers);
            } else {
                entity = new HttpEntity<>(headers);
            }
            return restTemplate.exchange(url, httpMethod, entity, ProxmoxActionResponse.class);
        } catch (HttpStatusCodeException e) {
            LOGGER.error("Proxmox {} {} failed: {} {}", httpMethod, url, e.getStatusCode(), e.getResponseBodyAsString());
            return ResponseEntity.status(e.getStatusCode()).body(new ProxmoxActionResponse(e.getResponseBodyAsString()));
        } catch (Exception e) {
            LOGGER.error("Error sending request to Proxmox: {}", e.getMessage());
            return ResponseEntity.badRequest().body(new ProxmoxActionResponse(e.getMessage()));
        }
    }

    private HttpHeaders createHeaders(RemoteServer remoteServer) {
        HttpHeaders headers = new HttpHeaders();
        String apiToken = remoteServer.getId() != null ? aesUtil.decrypt(remoteServer.getApiToken()) : remoteServer.getApiToken();
        headers.set("Authorization", "PVEAPIToken " + apiToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return headers;
    }

    /** Who a copy is for: its team, or "Shared" for a lab's one shared copy. */
    static String ownerLabel(LabTracker labTracker) {
        return labTracker.getLabOwner() != null ? labTracker.getLabOwner().getName() : "Shared";
    }

    public String sanitizeName(String name) {
        String sanitized = name.replaceAll("[^a-zA-Z0-9-]", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-+|-+$", "");
        return sanitized.length() > 63 ? sanitized.substring(0, 63).replaceAll("-+$", "") : sanitized;
    }

    /** Sized so a wave of deploys polling tasks does not leave a console open waiting for a connection. */
    static PoolingHttpClientConnectionManager connectionManager(TlsSocketStrategy tlsSocketStrategy) {
        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setTlsSocketStrategy(tlsSocketStrategy)
                .setMaxConnPerRoute(MAX_CONNECTIONS_PER_NODE)
                .setMaxConnTotal(MAX_CONNECTIONS)
                .build();
        connectionManager.setDefaultConnectionConfig(
                ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(10))
                        .setSocketTimeout(Timeout.ofSeconds(30))
                        .build());
        return connectionManager;
    }

    public static RestTemplate createRestTemplate() {
        try {
            SSLContext sslContext = SSLContextBuilder.create()
                    .loadTrustMaterial((X509Certificate[] chain, String authType) -> true)
                    .build();

            TlsSocketStrategy tlsSocketStrategy = new DefaultClientTlsStrategy(
                    sslContext,
                    HostnameVerificationPolicy.CLIENT,
                    NoopHostnameVerifier.INSTANCE);

            CloseableHttpClient httpClient = HttpClients.custom()
                    .setConnectionManager(connectionManager(tlsSocketStrategy))
                    .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(CONNECTION_WAIT).build())
                    .build();

            return new RestTemplate(new HttpComponentsClientHttpRequestFactory(httpClient));
        } catch (Exception e) {
            throw new RuntimeException("Failed to create SSL-ignoring RestTemplate", e);
        }
    }
}
