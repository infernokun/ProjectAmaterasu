package com.infernokun.amaterasu.services.alt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.entities.lab.dto.ResourceView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads containers and their usage from the agent's answers, or from docker inspect and docker stats over SSH. */
public final class ContainerUsage {
    static final String MANAGED = "amaterasu.managed";
    static final String TRACKER = "amaterasu.tracker";
    private static final Pattern SIZE = Pattern.compile("^\\s*([\\d.]+)\\s*([a-zA-Z]*)\\s*$");
    private static final Map<String, Long> UNITS = Map.of("", 1L, "b", 1L, "kb", 1000L, "mb", 1000L * 1000,
            "gb", 1000L * 1000 * 1000, "tb", 1000L * 1000 * 1000 * 1000, "kib", 1L << 10, "mib", 1L << 20,
            "gib", 1L << 30, "tib", 1L << 40);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ContainerUsage() {
    }

    /** One entry of the agent's GET /v1/stats/containers (API.md). */
    public static ResourceView.Container fromAgent(JsonNode c) {
        JsonNode usage = c.path("usage");
        JsonNode limits = c.path("limits");
        Double percent = number(usage.path("cpuPercent"));
        return new ResourceView.Container(text(c, "id"), text(c, "name"), text(c, "service"), text(c, "project"),
                text(c, "tracker"), c.path("managed").asBoolean(false), text(c, "image"), c.path("state").asText("unknown"),
                text(c, "health"), text(c, "startedAt"), strings(c.path("ipAddresses")),
                percent == null ? null : percent / 100, number(limits.path("cpus")), whole(usage.path("memoryBytes")),
                whole(limits.path("memory")), whole(usage.path("netRxBytes")), whole(usage.path("netTxBytes")));
    }

    /** One service of an older agent's GET /v1/labs/{project}: state and limits, no usage. */
    public static ResourceView.Container fromStatus(JsonNode s, String project) {
        JsonNode limits = s.path("limits");
        return new ResourceView.Container(text(s, "id"), text(s, "name"), text(s, "service"), project, project, true,
                text(s, "image"), s.path("state").asText("unknown"), text(s, "health"), null, strings(s.path("ipAddresses")),
                null, number(limits.path("cpus")), null, whole(limits.path("memory")), null, null);
    }

    /**
     * docker inspect of every container and docker stats --format '{{json .}}' of the running ones. Over SSH a copy is
     * the Compose project named after its tracker, without the agent's labels.
     */
    public static List<ResourceView.Container> fromDocker(String inspect, String stats) {
        Map<String, JsonNode> usage = new HashMap<>();
        for (String line : stats.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            try {
                JsonNode row = MAPPER.readTree(line);
                String id = row.path("ID").asText(row.path("Container").asText(""));
                if (!id.isEmpty()) {
                    usage.put(id, row);
                }
            } catch (Exception ignored) {
                // A warning line from docker, not a row
            }
        }
        List<ResourceView.Container> containers = new ArrayList<>();
        JsonNode all;
        try {
            all = MAPPER.readTree(inspect.isBlank() ? "[]" : inspect);
        } catch (Exception e) {
            throw new IllegalStateException("docker inspect sent unreadable output");
        }
        for (JsonNode c : all) {
            JsonNode labels = c.path("Config").path("Labels");
            JsonNode host = c.path("HostConfig");
            String state = c.path("State").path("Status").asText("unknown");
            boolean running = "running".equals(state);
            JsonNode row = running ? usage.get(c.path("Id").asText()) : null;
            List<String> ips = new ArrayList<>();
            c.path("NetworkSettings").path("Networks").forEach(network -> {
                String ip = network.path("IPAddress").asText("");
                if (!ip.isEmpty()) {
                    ips.add(ip);
                }
            });
            String project = text(labels, "com.docker.compose.project");
            long nano = host.path("NanoCpus").asLong(0);
            long quota = host.path("CpuQuota").asLong(0);
            long period = host.path("CpuPeriod").asLong(0) > 0 ? host.path("CpuPeriod").asLong() : 100000;
            Double cpuLimit = nano > 0 ? Double.valueOf(nano / 1e9) : quota > 0 ? Double.valueOf((double) quota / period) : null;
            long memoryLimit = host.path("Memory").asLong(0);
            Double percent = row == null ? null : percent(row.path("CPUPerc").asText(""));
            long[] net = row == null ? new long[]{-1, -1} : pair(row.path("NetIO").asText(""));
            Long memory = row == null ? null : size(row.path("MemUsage").asText("").split("/")[0]);
            containers.add(new ResourceView.Container(c.path("Id").asText(null),
                    c.path("Name").asText("").replaceFirst("^/", ""), text(labels, "com.docker.compose.service"), project,
                    text(labels, TRACKER) != null ? text(labels, TRACKER) : project, "true".equals(text(labels, MANAGED)),
                    text(c.path("Config"), "Image"), state, text(c.path("State").path("Health"), "Status"),
                    running ? text(c.path("State"), "StartedAt") : null, ips, percent == null ? null : percent / 100,
                    cpuLimit, memory, memoryLimit > 0 ? memoryLimit : null, net[0] < 0 ? null : net[0],
                    net[1] < 0 ? null : net[1]));
        }
        return containers;
    }

    /** "12.3MiB", "1.2kB", "0B" in bytes; null when unreadable. */
    static Long size(String text) {
        Matcher match = SIZE.matcher(text == null ? "" : text);
        if (!match.matches()) {
            return null;
        }
        Long unit = UNITS.get(match.group(2).toLowerCase(Locale.ROOT));
        try {
            return unit == null ? null : (long) (Double.parseDouble(match.group(1)) * unit);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long[] pair(String text) {
        String[] parts = text.split("/");
        Long left = size(parts[0]);
        Long right = parts.length > 1 ? size(parts[1]) : null;
        return new long[]{left == null ? -1 : left, right == null ? -1 : right};
    }

    static Double percent(String text) {
        try {
            return Double.parseDouble(text.trim().replace("%", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isEmpty() ? value.asText() : null;
    }

    private static Double number(JsonNode node) {
        return node.isNumber() ? node.asDouble() : null;
    }

    private static Long whole(JsonNode node) {
        return node.isNumber() ? node.asLong() : null;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
    }
}
