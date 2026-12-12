package com.infernokun.amaterasu.utils;

import org.yaml.snakeyaml.Yaml;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the app reads from a lab's compose file itself: its bastion service and its memory and CPU limits. */
public final class ComposeFacts {
    public static final String BASTION_LABEL = "amaterasu.bastion";
    public static final String ACCOUNTS_LABEL = "amaterasu.accounts";
    /** The bastion image's default login (amaterasu-labs/docker/bastion). */
    public static final String DEFAULT_USER = "player";
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._-]{0,31}");
    private static final Pattern MEMORY = Pattern.compile("(?i)\\s*(\\d+(?:\\.\\d+)?)\\s*([kmgt]?)i?b?\\s*");

    private ComposeFacts() {
    }

    /** Each service's memory per copy in bytes; services without a limit count {@code defaultBytes} each. */
    public record Memory(long totalBytes, Map<String, Long> perService, List<String> unlimited) {
    }

    /** CPU cores per copy; services without a limit count {@code defaultCpus} each. */
    public record Cpus(double total, Map<String, Double> perService, List<String> unlimited) {
    }

    static final long DEFAULT_CPU_PERIOD = 100_000;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> services(String compose) {
        if (compose == null || compose.isBlank()) {
            return Map.of();
        }
        try {
            Object data = new Yaml().load(compose);
            if (data instanceof Map<?, ?> map && map.get("services") instanceof Map<?, ?> services) {
                return (Map<String, Object>) services;
            }
        } catch (RuntimeException e) {
            // Not YAML: nothing to read
        }
        return Map.of();
    }

    /** The compose file's top-level network names. */
    public static Set<String> networks(String compose) {
        if (compose == null || compose.isBlank()) {
            return Set.of();
        }
        try {
            Object data = new Yaml().load(compose);
            if (data instanceof Map<?, ?> map && map.get("networks") instanceof Map<?, ?> networks) {
                Set<String> names = new LinkedHashSet<>();
                networks.keySet().forEach(key -> names.add(String.valueOf(key)));
                return names;
            }
        } catch (RuntimeException e) {
            // Not YAML: nothing to read
        }
        return Set.of();
    }

    private static Map<?, ?> map(Object value) {
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    /** The service labelled amaterasu.bastion: "true", if any. */
    public static Optional<String> bastionService(String compose) {
        return services(compose).entrySet().stream().filter(service -> labelled(service.getValue(), BASTION_LABEL))
                .map(Map.Entry::getKey).findFirst();
    }

    /** The services labelled amaterasu.accounts: "true", where each player gets their own login. */
    public static Set<String> accountServices(String compose) {
        Set<String> names = new LinkedHashSet<>();
        services(compose).forEach((name, service) -> {
            if (labelled(service, ACCOUNTS_LABEL)) {
                names.add(name);
            }
        });
        return names;
    }

    /** Whether players log in to the bastion with their own account rather than the copy's shared one. */
    public static boolean bastionHasAccounts(String compose) {
        return bastionService(compose).map(name -> accountServices(compose).contains(name)).orElse(false);
    }

    private static boolean labelled(Object service, String label) {
        Object labels = map(service).get("labels");
        String value = null;
        if (labels instanceof Map<?, ?> byKey) {
            value = byKey.get(label) != null ? String.valueOf(byKey.get(label)) : null;
        } else if (labels instanceof List<?> list) {
            for (Object item : list) {
                String text = String.valueOf(item);
                if (text.startsWith(label + "=")) {
                    value = text.substring(label.length() + 1);
                }
            }
        }
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    /** The bastion's login: AMATERASU_USER from its environment when the author set one, else "player". */
    public static String bastionUser(String compose) {
        return bastionService(compose).map(name -> {
            Object environment = map(services(compose).get(name)).get("environment");
            Object user = null;
            if (environment instanceof Map<?, ?> byKey) {
                user = byKey.get("AMATERASU_USER");
            } else if (environment instanceof List<?> list) {
                for (Object item : list) {
                    String text = String.valueOf(item);
                    if (text.startsWith("AMATERASU_USER=")) {
                        user = text.substring("AMATERASU_USER=".length());
                    }
                }
            }
            return user != null && USER.matcher(String.valueOf(user).trim()).matches() ? String.valueOf(user).trim() : null;
        }).orElse(DEFAULT_USER);
    }

    /** A login name the bastion image and {@code su} accept. */
    public static boolean validUser(String user) {
        return user != null && USER.matcher(user).matches();
    }

    /**
     * Memory per copy from {@code deploy.resources.limits.memory} or {@code mem_limit}, times {@code scale} or
     * {@code deploy.replicas}.
     */
    public static Memory memory(String compose, long defaultBytes) {
        Map<String, Long> perService = new LinkedHashMap<>();
        List<String> unlimited = new ArrayList<>();
        long total = 0;
        for (Map.Entry<String, Object> entry : services(compose).entrySet()) {
            Map<?, ?> service = map(entry.getValue());
            Map<?, ?> deploy = map(service.get("deploy"));
            Long limit = bytes(map(map(deploy.get("resources")).get("limits")).get("memory"));
            if (limit == null) {
                limit = bytes(service.get("mem_limit"));
            }
            if (limit == null || limit <= 0) {
                unlimited.add(entry.getKey());
                limit = defaultBytes;
            }
            long copies = Math.max(1, count(service.get("scale") != null ? service.get("scale") : deploy.get("replicas")));
            perService.put(entry.getKey(), limit * copies);
            total += limit * copies;
        }
        return new Memory(total, perService, unlimited);
    }

    /**
     * CPU cores per copy from {@code deploy.resources.limits.cpus}, {@code cpus} or {@code cpu_quota}/{@code cpu_period},
     * times {@code scale} or {@code deploy.replicas}.
     */
    public static Cpus cpus(String compose, double defaultCpus) {
        Map<String, Double> perService = new LinkedHashMap<>();
        List<String> unlimited = new ArrayList<>();
        double total = 0;
        for (Map.Entry<String, Object> entry : services(compose).entrySet()) {
            Map<?, ?> service = map(entry.getValue());
            Double limit = cpuLimit(service);
            if (limit == null) {
                unlimited.add(entry.getKey());
                limit = defaultCpus;
            }
            long copies = replicas(service);
            perService.put(entry.getKey(), limit * copies);
            total += limit * copies;
        }
        return new Cpus(total, perService, unlimited);
    }

    /** A service's own memory limit in bytes, or null without one. */
    static Long memoryLimit(Map<?, ?> service) {
        Long limit = bytes(limits(service).get("memory"));
        if (limit == null) {
            limit = bytes(service.get("mem_limit"));
        }
        return limit == null || limit <= 0 ? null : limit;
    }

    /** A service's own CPU limit in cores, or null without one. */
    static Double cpuLimit(Map<?, ?> service) {
        Double cpus = number(limits(service).get("cpus"));
        if (cpus == null) {
            cpus = number(service.get("cpus"));
        }
        if (cpus == null && service.get("cpu_quota") != null) {
            Double quota = number(service.get("cpu_quota"));
            Double period = service.get("cpu_period") != null ? number(service.get("cpu_period")) : (double) DEFAULT_CPU_PERIOD;
            cpus = quota != null && period != null && period > 0 ? quota / period : null;
        }
        return cpus == null || cpus <= 0 ? null : cpus;
    }

    static Map<?, ?> limits(Map<?, ?> service) {
        return map(map(map(service.get("deploy")).get("resources")).get("limits"));
    }

    /** How many containers a service runs per copy. */
    static long replicas(Map<?, ?> service) {
        return Math.max(1, count(service.get("scale") != null ? service.get("scale") : map(service.get("deploy")).get("replicas")));
    }

    static Double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value != null ? Double.parseDouble(String.valueOf(value).trim()) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Compose's byte values: a number of bytes, or an amount with b, k, m, g or t (binary units). */
    static Long bytes(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        Matcher match = MEMORY.matcher(String.valueOf(value));
        if (!match.matches()) {
            return null;
        }
        double amount = Double.parseDouble(match.group(1));
        int power = switch (match.group(2).toLowerCase(Locale.ROOT)) {
            case "k" -> 1;
            case "m" -> 2;
            case "g" -> 3;
            case "t" -> 4;
            default -> 0;
        };
        return (long) (amount * Math.pow(1024, power));
    }

    private static long count(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value != null ? Long.parseLong(String.valueOf(value).trim()) : 1;
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
