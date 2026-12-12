package com.infernokun.amaterasu.utils;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

/**
 * Keeps a Compose copy within its lab's per-copy spec. Services with a memory or CPU limit of their own keep it; the
 * others share what the spec leaves after those, evenly per container, never below {@link #MIN_BYTES} or
 * {@link #MIN_CPUS} and never above the agent's default maxima ({@link #MAX_BYTES}, {@link #MAX_CPUS}).
 */
public final class ComposeLimits {
    static final long MIB = 1024L * 1024;
    static final long MIN_BYTES = 64 * MIB;
    static final double MIN_CPUS = 0.1;
    /** AGENT_MAX_MEM and AGENT_MAX_CPUS as the agent ships: more would be refused there. */
    static final long MAX_BYTES = 4096 * MIB;
    static final double MAX_CPUS = 4;
    private static final double GIB = 1024d * MIB;

    private ComposeLimits() {
    }

    /** What each service without its own limit gets; null when nothing is filled in. */
    public record Shares(Long bytes, Double cpus) {
    }

    /** The compose file with limits filled in, or as it was when the spec leaves nothing to fill. */
    public static String fit(String compose, Double memoryGb, Double cpuCores) {
        if (compose == null || compose.isBlank() || (memoryGb == null && cpuCores == null)) {
            return compose;
        }
        Map<String, Object> data;
        try {
            Object loaded = new Yaml().load(compose);
            if (!(loaded instanceof Map<?, ?>)) {
                return compose;
            }
            data = cast(loaded);
        } catch (RuntimeException e) {
            return compose;
        }
        if (!(data.get("services") instanceof Map<?, ?> rawServices)) {
            return compose;
        }
        Map<String, Object> services = cast(rawServices);
        Shares shares = shares(services, memoryGb, cpuCores);
        if (shares.bytes() == null && shares.cpus() == null) {
            return compose;
        }
        for (Object value : services.values()) {
            if (value instanceof Map<?, ?> raw) {
                apply(cast(raw), shares);
            }
        }
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(options).dump(data);
    }

    /** The spec, less the explicit limits, split over the containers of services without one. */
    static Shares shares(Map<String, Object> services, Double memoryGb, Double cpuCores) {
        long explicitBytes = 0;
        double explicitCpus = 0;
        long unlimitedMemory = 0;
        long unlimitedCpu = 0;
        for (Object value : services.values()) {
            Map<?, ?> service = value instanceof Map<?, ?> map ? map : Map.of();
            long replicas = ComposeFacts.replicas(service);
            Long memory = ComposeFacts.memoryLimit(service);
            Double cpus = ComposeFacts.cpuLimit(service);
            if (memory != null) {
                explicitBytes += memory * replicas;
            } else {
                unlimitedMemory += replicas;
            }
            if (cpus != null) {
                explicitCpus += cpus * replicas;
            } else {
                unlimitedCpu += replicas;
            }
        }
        Long bytes = null;
        if (memoryGb != null && unlimitedMemory > 0) {
            long share = (long) ((memoryGb * GIB - explicitBytes) / unlimitedMemory);
            bytes = Math.min(MAX_BYTES, Math.max(MIN_BYTES, share / MIB * MIB));
        }
        Double cpus = null;
        if (cpuCores != null && unlimitedCpu > 0) {
            double share = Math.floor((cpuCores - explicitCpus) / unlimitedCpu * 100) / 100;
            cpus = Math.min(MAX_CPUS, Math.max(MIN_CPUS, share));
        }
        return new Shares(bytes, cpus);
    }

    /** Fills in what the service leaves out, where Compose takes it: deploy.resources.limits when it has one. */
    private static void apply(Map<String, Object> service, Shares shares) {
        Map<String, Object> limits = deployLimits(service);
        if (shares.bytes() != null && ComposeFacts.memoryLimit(service) == null) {
            String memory = shares.bytes() / MIB + "m";
            if (limits != null) {
                limits.put("memory", memory);
            } else {
                service.put("mem_limit", memory);
            }
        }
        if (shares.cpus() != null && ComposeFacts.cpuLimit(service) == null) {
            Double period = ComposeFacts.number(service.get("cpu_period"));
            if (period != null && period > 0) {
                // cpus cannot be set beside cpu_period
                service.put("cpu_quota", (long) (shares.cpus() * period));
            } else if (limits != null) {
                limits.put("cpus", shares.cpus());
            } else {
                service.put("cpus", shares.cpus());
            }
        }
    }

    private static Map<String, Object> deployLimits(Map<String, Object> service) {
        Object node = service;
        for (String key : List.of("deploy", "resources", "limits")) {
            if (!(node instanceof Map<?, ?> map) || !(map.get(key) instanceof Map<?, ?>)) {
                return null;
            }
            node = map.get(key);
        }
        return cast(node);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object map) {
        return (Map<String, Object>) map;
    }
}
