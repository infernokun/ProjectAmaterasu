package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability.Fit;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability.Template;
import com.infernokun.amaterasu.models.enums.EnvironmentFit;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Which environments each server can start. A VM environment fits a Proxmox node that has every one of its
 * templates; a Compose environment fits any Docker host once its file has been validated. Template lists are
 * read from the nodes and kept for a minute. Not transactional: it talks to Proxmox.
 */
@Service
public class EnvironmentAvailabilityService {
    private static final Logger LOGGER = LoggerFactory.getLogger(EnvironmentAvailabilityService.class);
    static final Duration TEMPLATE_TTL = Duration.ofSeconds(60);

    private final RemoteServerService remoteServerService;
    private final LabService labService;
    private final ProxmoxService proxmoxService;
    private final Clock clock;
    /** Reads templates outside the caller's transaction: a node that fails must not mark it rollback-only. */
    private final TransactionTemplate outside;
    private final Map<String, Templates> templates = new ConcurrentHashMap<>();

    /** A node's templates by VMID, or why they could not be read. */
    record Templates(Map<Integer, String> byId, String problem, Instant readAt) {
    }

    @Autowired
    public EnvironmentAvailabilityService(RemoteServerService remoteServerService, LabService labService,
                                          ProxmoxService proxmoxService, PlatformTransactionManager transactionManager) {
        this(remoteServerService, labService, proxmoxService, Clock.systemUTC(), notSupported(transactionManager));
    }

    EnvironmentAvailabilityService(RemoteServerService remoteServerService, LabService labService,
                                   ProxmoxService proxmoxService, Clock clock, TransactionTemplate outside) {
        this.remoteServerService = remoteServerService;
        this.labService = labService;
        this.proxmoxService = proxmoxService;
        this.clock = clock;
        this.outside = outside;
    }

    private static TransactionTemplate notSupported(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }

    /** Every server, by name, with every environment's fit on it. */
    public List<ServerAvailability> all() {
        List<Lab> environments = labService.findAllLabs().stream()
                .filter(lab -> lab.getStatus() != LabStatus.DELETED)
                .sorted(Comparator.comparing(lab -> String.valueOf(lab.getName()), String.CASE_INSENSITIVE_ORDER))
                .toList();
        return remoteServerService.findAllServers().stream()
                .sorted(Comparator.comparing(server -> String.valueOf(server.getName()), String.CASE_INSENSITIVE_ORDER))
                .map(server -> {
                    Templates found = online(server) && server.getServerType() == ServerType.PROXMOX ? templates(server) : null;
                    return new ServerAvailability(server.getId(), server.getName(), server.getServerType(), online(server),
                            RemoteServerService.takesNoNewLabs(server), found != null ? found.problem() : null,
                            environments.stream().map(lab -> fit(lab, server, found)).toList());
                })
                .toList();
    }

    /** One environment on every server of its kind, by name; each entry carries just its fit. */
    public List<ServerAvailability> forEnvironment(Lab environment) {
        ServerType wanted = serverTypeFor(environment);
        return remoteServerService.findAllServers().stream()
                .filter(server -> server.getServerType() == wanted)
                .sorted(Comparator.comparing(server -> String.valueOf(server.getName()), String.CASE_INSENSITIVE_ORDER))
                .map(server -> new ServerAvailability(server.getId(), server.getName(), server.getServerType(),
                        online(server), RemoteServerService.takesNoNewLabs(server), null,
                        List.of(fit(environment, server))))
                .toList();
    }

    /** One environment on one server. */
    public Fit fit(Lab environment, RemoteServer server) {
        boolean proxmox = server.getServerType() == ServerType.PROXMOX;
        boolean needsTemplates = proxmox && environment.getLabType() == LabType.VIRTUAL_MACHINE && online(server);
        return fit(environment, server, needsTemplates ? templates(server) : null);
    }

    /**
     * Where a new copy starts: among the servers of the right type that are online and take new labs, one
     * known to fit, else one that could not be checked; never one missing a template. Most free memory wins.
     */
    public Optional<RemoteServer> placement(Lab environment) {
        return choose(environment, remoteServerService.findAllServers(), server -> fit(environment, server).fit());
    }

    static Optional<RemoteServer> choose(Lab environment, List<RemoteServer> servers, Function<RemoteServer, EnvironmentFit> fitOf) {
        ServerType wanted = serverTypeFor(environment);
        Comparator<RemoteServer> byFreeMemory = Comparator.comparingDouble(server -> server.getRemoteServerStats().getAvailableRam());
        Map<RemoteServer, EnvironmentFit> candidates = new LinkedHashMap<>();
        servers.stream()
                .filter(server -> server.getServerType() == wanted && online(server)
                        && !RemoteServerService.takesNoNewLabs(server))
                .forEach(server -> candidates.put(server, fitOf.apply(server)));
        Optional<RemoteServer> ready = candidates.entrySet().stream()
                .filter(entry -> entry.getValue() == EnvironmentFit.READY)
                .map(Map.Entry::getKey).max(byFreeMemory);
        if (ready.isPresent()) {
            return ready;
        }
        return candidates.entrySet().stream()
                .filter(entry -> entry.getValue() == EnvironmentFit.UNKNOWN || entry.getValue() == EnvironmentFit.NOT_READY)
                .map(Map.Entry::getKey).max(byFreeMemory);
    }

    /** Why no server can take a new copy, for the start button. Null when one can. */
    public String whyNoServer(Lab environment) {
        String kind = serverTypeFor(environment) == ServerType.PROXMOX ? "Proxmox node" : "Docker host";
        List<RemoteServer> open = remoteServerService.findAllServers().stream()
                .filter(server -> server.getServerType() == serverTypeFor(environment) && online(server)
                        && !RemoteServerService.takesNoNewLabs(server))
                .toList();
        if (open.isEmpty()) {
            return "No " + kind + " is online and taking new labs for " + environment.getName() + ". Check the servers.";
        }
        List<Fit> fits = open.stream().map(server -> fit(environment, server)).toList();
        if (fits.stream().anyMatch(fit -> fit.fit() == EnvironmentFit.READY || fit.fit() == EnvironmentFit.UNKNOWN
                || fit.fit() == EnvironmentFit.NOT_READY)) {
            return null;
        }
        Fit closest = fits.stream().min(Comparator.comparingInt(fit -> fit.missing().size())).orElseThrow();
        return "No online " + kind + " has every template " + environment.getName() + " needs: "
                + open.get(fits.indexOf(closest)).getName() + " is missing " + ids(closest.missing()) + ".";
    }

    /** Drops a node's cached templates, after a check or an edit. */
    public void forget(String serverId) {
        templates.remove(serverId);
    }

    Fit fit(Lab environment, RemoteServer server, Templates found) {
        boolean vm = environment.getLabType() == LabType.VIRTUAL_MACHINE;
        boolean compose = environment.getLabType() == LabType.DOCKER_COMPOSE;
        List<Integer> vmIds = environment.getVmIds() != null ? environment.getVmIds() : List.of();
        boolean rightType = (vm && server.getServerType() == ServerType.PROXMOX)
                || (compose && server.getServerType() == ServerType.DOCKER_HOST);
        if (!rightType) {
            return fit(environment, EnvironmentFit.WRONG_TYPE, List.of(), List.of(),
                    vm || compose ? (vm ? "VM environments run on Proxmox nodes" : "Compose environments run on Docker hosts")
                            : "Not supported yet");
        }
        if (vm && vmIds.isEmpty()) {
            return fit(environment, EnvironmentFit.NOT_READY, List.of(), List.of(), "No VM templates picked yet");
        }
        if (!online(server)) {
            return fit(environment, EnvironmentFit.OFFLINE, List.of(), List.of(), server.getName() + " is offline");
        }
        if (compose) {
            return environment.isReady()
                    ? fit(environment, EnvironmentFit.READY, List.of(), List.of(), null)
                    : fit(environment, EnvironmentFit.NOT_READY, List.of(), List.of(),
                    "Its compose file has not passed docker compose config yet");
        }
        if (found == null || found.problem() != null) {
            return fit(environment, EnvironmentFit.UNKNOWN, List.of(), List.of(),
                    "Templates could not be read" + (found != null ? ": " + found.problem() : ""));
        }
        List<Template> present = vmIds.stream().filter(found.byId()::containsKey)
                .map(id -> new Template(id, found.byId().get(id))).toList();
        List<Integer> missing = vmIds.stream().filter(id -> !found.byId().containsKey(id)).toList();
        return missing.isEmpty()
                ? fit(environment, EnvironmentFit.READY, present, missing, null)
                : fit(environment, EnvironmentFit.MISSING_TEMPLATES, present, missing, "Missing " + ids(missing));
    }

    private static Fit fit(Lab environment, EnvironmentFit fit, List<Template> templates, List<Integer> missing, String note) {
        return new Fit(environment.getId(), environment.getName(), environment.getLabType(),
                LabService.isPublished(environment), fit, templates, missing, note);
    }

    Templates templates(RemoteServer server) {
        Instant now = clock.instant();
        Templates cached = templates.get(server.getId());
        if (cached != null && cached.readAt().plus(TEMPLATE_TTL).isAfter(now)) {
            return cached;
        }
        Templates read;
        try {
            Map<Integer, String> byId = new LinkedHashMap<>();
            List<ProxmoxVM> listed = outside != null
                    ? outside.execute(status -> proxmoxService.getVMTemplates(server))
                    : proxmoxService.getVMTemplates(server);
            for (ProxmoxVM template : listed != null ? listed : List.<ProxmoxVM>of()) {
                byId.put(template.getVmid(), template.getName());
            }
            read = new Templates(byId, null, now);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not read the templates on {}: {}", server.getName(), e.getMessage());
            read = new Templates(Map.of(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), now);
        }
        templates.put(server.getId(), read);
        return read;
    }

    static boolean online(RemoteServer server) {
        return server.getRemoteServerStats() != null && server.getRemoteServerStats().getStatus() == LabStatus.ACTIVE;
    }

    static ServerType serverTypeFor(Lab environment) {
        return environment.getLabType() == LabType.VIRTUAL_MACHINE ? ServerType.PROXMOX : ServerType.DOCKER_HOST;
    }

    private static String ids(List<Integer> ids) {
        return (ids.size() == 1 ? "template " : "templates ") + String.join(", ", ids.stream().map(String::valueOf).toList());
    }
}
