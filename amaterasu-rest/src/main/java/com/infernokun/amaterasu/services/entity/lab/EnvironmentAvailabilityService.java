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
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.alt.DockerService;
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
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Which environments each server can start. A VM environment fits a Proxmox node that has every one of its
 * templates; a Compose environment fits a Docker host once its file has been validated and the host has every
 * image it uses (hosts never pull). Template and image lists are read from the servers and kept for a minute.
 * Not transactional: it talks to the servers.
 */
@Service
public class EnvironmentAvailabilityService {
    private static final Logger LOGGER = LoggerFactory.getLogger(EnvironmentAvailabilityService.class);
    static final Duration TEMPLATE_TTL = Duration.ofSeconds(60);

    private final RemoteServerService remoteServerService;
    private final LabService labService;
    private final ProxmoxService proxmoxService;
    private final DockerHosts dockerHosts;
    private final Clock clock;
    /** Reads templates outside the caller's transaction: a node that fails must not mark it rollback-only. */
    private final TransactionTemplate outside;
    private final Map<String, Templates> templates = new ConcurrentHashMap<>();
    private final Map<String, Images> images = new ConcurrentHashMap<>();

    /** A node's templates by VMID, or why they could not be read. */
    record Templates(Map<Integer, String> byId, String problem, Instant readAt) {
    }

    /** Whether a host has each image reference asked about so far, or why they could not be read. */
    record Images(Map<String, Boolean> present, String problem, Instant readAt) {
    }

    @Autowired
    public EnvironmentAvailabilityService(RemoteServerService remoteServerService, LabService labService,
                                          ProxmoxService proxmoxService, DockerHosts dockerHosts,
                                          PlatformTransactionManager transactionManager) {
        this(remoteServerService, labService, proxmoxService, dockerHosts, Clock.systemUTC(), notSupported(transactionManager));
    }

    EnvironmentAvailabilityService(RemoteServerService remoteServerService, LabService labService,
                                   ProxmoxService proxmoxService, DockerHosts dockerHosts, Clock clock,
                                   TransactionTemplate outside) {
        this.remoteServerService = remoteServerService;
        this.labService = labService;
        this.proxmoxService = proxmoxService;
        this.dockerHosts = dockerHosts;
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
                    boolean proxmox = server.getServerType() == ServerType.PROXMOX;
                    Templates found = online(server) && proxmox ? templates(server) : null;
                    Images loaded = online(server) && server.getServerType() == ServerType.DOCKER_HOST
                            ? images(server, environments.stream().filter(lab -> lab.getLabType() == LabType.DOCKER_COMPOSE)
                            .flatMap(lab -> composeImages(lab).stream()).toList()) : null;
                    String problem = found != null ? found.problem() : loaded != null ? loaded.problem() : null;
                    return new ServerAvailability(server.getId(), server.getName(), server.getServerType(), online(server),
                            RemoteServerService.takesNoNewLabs(server), problem,
                            environments.stream().map(lab -> fit(lab, server, found, loaded)).toList());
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
        boolean needsImages = server.getServerType() == ServerType.DOCKER_HOST
                && environment.getLabType() == LabType.DOCKER_COMPOSE && online(server) && environment.isReady();
        return fit(environment, server, needsTemplates ? templates(server) : null,
                needsImages ? images(server, composeImages(environment)) : null);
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
        Fit closest = fits.stream()
                .min(Comparator.comparingInt(fit -> fit.missing().size() + fit.missingImages().size())).orElseThrow();
        String server = open.get(fits.indexOf(closest)).getName();
        if (closest.fit() == EnvironmentFit.MISSING_IMAGES) {
            return "No online Docker host has every image " + environment.getName() + " needs: " + server
                    + " is missing " + String.join(", ", closest.missingImages()) + ". Load them on a host.";
        }
        return "No online " + kind + " has every template " + environment.getName() + " needs: "
                + server + " is missing " + ids(closest.missing()) + ".";
    }

    /** Drops a server's cached templates and images, after a check or an edit. */
    public void forget(String serverId) {
        templates.remove(serverId);
        images.remove(serverId);
    }

    /** The images a compose environment's stored file uses. */
    static List<String> composeImages(Lab environment) {
        String compose = environment.getComposeContent();
        return compose == null || compose.isBlank() ? List.of() : DockerService.composeImages(compose);
    }

    Fit fit(Lab environment, RemoteServer server, Templates found) {
        return fit(environment, server, found, null);
    }

    Fit fit(Lab environment, RemoteServer server, Templates found, Images loaded) {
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
            return composeFit(environment, loaded);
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

    private static Fit composeFit(Lab environment, Images loaded) {
        if (!environment.isReady()) {
            return fit(environment, EnvironmentFit.NOT_READY, List.of(), List.of(),
                    "Its compose file has not passed docker compose config yet");
        }
        List<String> wanted = composeImages(environment);
        if (wanted.isEmpty()) {
            return fit(environment, EnvironmentFit.READY, List.of(), List.of(), null);
        }
        if (loaded == null || loaded.problem() != null) {
            return imageFit(environment, EnvironmentFit.UNKNOWN, List.of(), List.of(),
                    "Images could not be read" + (loaded != null ? ": " + loaded.problem() : ""));
        }
        List<String> present = wanted.stream().filter(image -> Boolean.TRUE.equals(loaded.present().get(image))).toList();
        List<String> missing = wanted.stream().filter(image -> !Boolean.TRUE.equals(loaded.present().get(image))).toList();
        return missing.isEmpty()
                ? imageFit(environment, EnvironmentFit.READY, present, missing, null)
                : imageFit(environment, EnvironmentFit.MISSING_IMAGES, present, missing, "Missing " + String.join(", ", missing));
    }

    private static Fit imageFit(Lab environment, EnvironmentFit fit, List<String> images, List<String> missing, String note) {
        return new Fit(environment.getId(), environment.getName(), environment.getLabType(),
                LabService.isPublished(environment), fit, List.of(), List.of(), note, images, missing);
    }

    /** Whether the host has each image, from the cache when every one was asked about in the last minute. */
    Images images(RemoteServer server, Collection<String> wanted) {
        Instant now = clock.instant();
        Images cached = images.get(server.getId());
        if (cached != null && cached.readAt().plus(TEMPLATE_TTL).isAfter(now)
                && (cached.problem() != null || cached.present().keySet().containsAll(wanted))) {
            return cached;
        }
        Set<String> asked = new LinkedHashSet<>(wanted);
        if (cached != null && cached.problem() == null && cached.readAt().plus(TEMPLATE_TTL).isAfter(now)) {
            asked.addAll(cached.present().keySet());
        }
        Images read;
        try {
            var check = outside != null
                    ? outside.execute(status -> dockerHosts.client(server).checkImages(server, asked))
                    : dockerHosts.client(server).checkImages(server, asked);
            Map<String, Boolean> present = new LinkedHashMap<>();
            asked.forEach(image -> present.put(image, check != null && check.present().containsKey(image)));
            read = new Images(present, null, now);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not read the images on {}: {}", server.getName(), e.getMessage());
            read = new Images(Map.of(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), now);
        }
        images.put(server.getId(), read);
        return read;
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
