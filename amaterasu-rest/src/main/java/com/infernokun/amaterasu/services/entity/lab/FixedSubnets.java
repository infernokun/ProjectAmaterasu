package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import org.yaml.snakeyaml.Yaml;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Subnets a compose file fixes for its networks (ipam config). Docker refuses a network whose subnet overlaps one
 * already on the host, so a second copy of such a lab, or of another lab fixing an overlapping subnet, cannot start
 * on a Docker host that already has one.
 */
public final class FixedSubnets {
    /** An IPv4 or IPv6 literal, which InetAddress parses without a name lookup. */
    private static final Pattern LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}|[0-9A-Fa-f]*:[0-9A-Fa-f:.]*");
    private static final Map<String, List<String>> PARSED = new ConcurrentHashMap<>();

    private FixedSubnets() {
    }

    /** The subnets the compose file fixes, as written; none for a file that is not YAML. */
    public static List<String> of(String compose) {
        if (compose == null || compose.isBlank()) {
            return List.of();
        }
        if (PARSED.size() > 256) {
            PARSED.clear();
        }
        return PARSED.computeIfAbsent(compose, FixedSubnets::parse);
    }

    private static List<String> parse(String compose) {
        List<String> subnets = new ArrayList<>();
        try {
            Object data = new Yaml().load(compose);
            if (data instanceof Map<?, ?> file && file.get("networks") instanceof Map<?, ?> networks) {
                for (Object network : networks.values()) {
                    if (network instanceof Map<?, ?> settings && settings.get("ipam") instanceof Map<?, ?> ipam
                            && ipam.get("config") instanceof List<?> pools) {
                        for (Object pool : pools) {
                            if (pool instanceof Map<?, ?> config && config.get("subnet") != null) {
                                subnets.add(String.valueOf(config.get("subnet")).trim());
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            // Not YAML: nothing fixed
        }
        return List.copyOf(subnets);
    }

    /**
     * Where the copy's containers run, or are being started: a mixed copy's Docker host, a compose copy's server; null
     * for neither, and for a failed copy with no containers (its failed start removed what it made).
     */
    static RemoteServer containersOn(LabTracker tracker) {
        Lab lab = tracker.getLabStarted();
        if (lab == null || tracker.getLabStatus() == LabStatus.DELETED) {
            return null;
        }
        boolean starting = tracker.getStartingSince() != null;
        if (!starting && (LabEnvironmentService.deployedOn(tracker) == null || tracker.getLabStatus() == LabStatus.FAILED
                && (tracker.getServices() == null || tracker.getServices().isEmpty()))) {
            return null;
        }
        return lab.getLabType() == LabType.MIXED ? tracker.getPeerServer()
                : lab.getLabType() == LabType.DOCKER_COMPOSE ? tracker.getRemoteServer() : null;
    }

    /**
     * A subnet {@code lab} fixes that overlaps one fixed by a copy whose containers are on {@code host} (other than the
     * copy {@code selfId}), as "10.200.1.0/24 (Web Lab)"; null when there is none.
     */
    public static String clash(Lab lab, RemoteServer host, Collection<LabTracker> copies, String selfId) {
        List<String> wanted = of(lab.getComposeContent());
        if (wanted.isEmpty() || host == null) {
            return null;
        }
        for (LabTracker copy : copies) {
            RemoteServer on = containersOn(copy);
            if (on == null || !Objects.equals(on.getId(), host.getId()) || Objects.equals(copy.getId(), selfId)) {
                continue;
            }
            for (String theirs : of(copy.getLabStarted().getComposeContent())) {
                for (String mine : wanted) {
                    if (overlap(mine, theirs)) {
                        return theirs + " (" + copy.getLabStarted().getName() + ")";
                    }
                }
            }
        }
        return null;
    }

    /** Whether two CIDR subnets share an address; false for anything that is not a literal subnet. */
    static boolean overlap(String a, String b) {
        Cidr first = Cidr.parse(a);
        Cidr second = Cidr.parse(b);
        if (first == null || second == null || first.bits() != second.bits()) {
            return false;
        }
        int prefix = Math.min(first.prefix(), second.prefix());
        int shift = first.bits() - prefix;
        return first.address().shiftRight(shift).equals(second.address().shiftRight(shift));
    }

    private record Cidr(BigInteger address, int prefix, int bits) {
        static Cidr parse(String text) {
            if (text == null) {
                return null;
            }
            String[] parts = text.trim().split("/", 2);
            if (!LITERAL.matcher(parts[0]).matches()) {
                return null;
            }
            try {
                // A literal address only, so no name is looked up
                byte[] bytes = InetAddress.getByName(parts[0]).getAddress();
                int bits = bytes.length * 8;
                int prefix = parts.length == 2 ? Integer.parseInt(parts[1].trim()) : bits;
                if (prefix < 0 || prefix > bits) {
                    return null;
                }
                return new Cidr(new BigInteger(1, bytes), prefix, bits);
            } catch (UnknownHostException | NumberFormatException e) {
                return null;
            }
        }
    }
}
