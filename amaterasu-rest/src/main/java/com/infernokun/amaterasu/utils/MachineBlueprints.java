package com.infernokun.amaterasu.utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.LabBlueprint.Machine;
import com.infernokun.amaterasu.models.LabBlueprint.MachineFile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules for an environment built from base machines: what a blueprint may hold, the build context the Docker
 * agent gets per machine (POST /v1/images/build), the image tags, and the compose file written from the images.
 */
public final class MachineBlueprints {
    public static final int MAX_MACHINES = 6;
    public static final int MAX_SETUP_BYTES = 64 * 1024;
    static final int MAX_PATH = 1024;
    public static final String BASTION = "bastion";
    public static final String SERVICE = "service";
    public static final String TAG_REPO = "amaterasu-built/";

    static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,30}");
    /** As the agent checks owner and group in amaterasu-build.json. */
    public static final Pattern OWNER = Pattern.compile("[a-z_][a-z0-9_-]{0,31}");
    static final Pattern MODE = Pattern.compile("[0-7]{3,4}");
    static final Pattern IMAGE = Pattern.compile("[a-z0-9][a-z0-9._/-]{0,199}(:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})?");
    static final Pattern TAG = Pattern.compile("amaterasu-built/[a-z0-9][a-z0-9._-]{0,63}:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");

    private static final ObjectMapper JSON = new ObjectMapper();

    private MachineBlueprints() {
    }

    /**
     * The machines as stored: trimmed, paths normalised, blank owner, mode and setup left out. Throws
     * IllegalArgumentException naming the first problem. {@code fileIds} are the environment's uploaded files.
     */
    public static List<Machine> clean(List<Machine> machines, Set<String> fileIds) {
        if (machines == null || machines.isEmpty()) {
            throw new IllegalArgumentException("Add at least one machine");
        }
        if (machines.size() > MAX_MACHINES) {
            throw new IllegalArgumentException("An environment can have up to " + MAX_MACHINES + " machines");
        }
        List<Machine> cleaned = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int bastions = 0;
        for (Machine machine : machines) {
            if (machine == null) {
                throw new IllegalArgumentException("A machine is empty");
            }
            String name = trim(machine.name());
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Machine name \"" + (name == null ? "" : name) + "\" is not valid: use up to 31 "
                        + "lowercase letters, digits and dashes, starting with a letter");
            }
            if (!names.add(name)) {
                throw new IllegalArgumentException("Two machines are named " + name + "; each needs its own name");
            }
            String base = trim(machine.base());
            if (base == null || !IMAGE.matcher(base).matches()) {
                throw new IllegalArgumentException("Pick a base for " + name);
            }
            String role = machine.role() == null ? SERVICE : machine.role().trim().toLowerCase(Locale.ROOT);
            if (!role.equals(BASTION) && !role.equals(SERVICE)) {
                throw new IllegalArgumentException(name + " has an unknown role " + role);
            }
            if (role.equals(BASTION)) {
                bastions++;
            }
            String setup = machine.setup() == null || machine.setup().isBlank() ? null : machine.setup().replace("\r\n", "\n");
            if (setup != null && setup.getBytes(StandardCharsets.UTF_8).length > MAX_SETUP_BYTES) {
                throw new IllegalArgumentException("The setup script of " + name + " is over 64 KB");
            }
            List<MachineFile> files = new ArrayList<>();
            Set<String> paths = new HashSet<>();
            for (MachineFile file : machine.files()) {
                if (file == null || file.id() == null || !fileIds.contains(file.id())) {
                    throw new IllegalArgumentException("A file of " + name + " is no longer uploaded; upload it again");
                }
                String path = path(file.path(), name);
                if (!paths.add(path)) {
                    throw new IllegalArgumentException(name + " has two files at " + path);
                }
                String owner = trim(file.owner());
                if (owner != null && !OWNER.matcher(owner).matches()) {
                    throw new IllegalArgumentException("Owner \"" + owner + "\" of " + path + " on " + name
                            + " is not a valid user name: lowercase letters, digits, _ and -, up to 32");
                }
                String mode = trim(file.mode());
                if (mode != null && !MODE.matcher(mode).matches()) {
                    throw new IllegalArgumentException("Mode \"" + mode + "\" of " + path + " on " + name
                            + " is not an octal mode such as 0644");
                }
                files.add(new MachineFile(file.id(), path, owner, mode));
            }
            cleaned.add(new Machine(name, base, role, Boolean.TRUE.equals(machine.accounts()), setup, files));
        }
        if (bastions != 1) {
            throw new IllegalArgumentException(bastions == 0
                    ? "Add a Linux box: players need one machine to SSH into"
                    : "Only one machine can be the one players SSH into; keep one Linux box");
        }
        return cleaned;
    }

    /** An absolute path with plain segments. */
    static String path(String raw, String machine) {
        String path = raw == null ? "" : raw.trim();
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("Paths on " + machine + " start with /, as in /home/player/notes.txt");
        }
        if (path.length() > MAX_PATH || path.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("The path " + path.strip() + " on " + machine + " is too long or has control characters");
        }
        path = path.replaceAll("/+", "/");
        if (path.endsWith("/")) {
            throw new IllegalArgumentException("The path " + path + " on " + machine + " names a folder; add the file name");
        }
        for (String part : path.substring(1).split("/")) {
            if (part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("Paths on " + machine + " cannot contain . or .. folders");
            }
        }
        return path;
    }

    private static String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** {@code amaterasu-built/<lab id, letters and digits, 16 at most>-<machine>:<version>}. */
    public static String tag(String labId, String machine, int version) {
        String slug = labId == null ? "" : labId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        slug = slug.isEmpty() ? "lab" : slug.substring(0, Math.min(16, slug.length()));
        String tag = TAG_REPO + slug + "-" + machine + ":" + version;
        if (!TAG.matcher(tag).matches()) {
            throw new IllegalArgumentException("Cannot tag " + machine + " as " + tag);
        }
        return tag;
    }

    /** amaterasu-build.json: each file's path, owner and mode, as the agent applies them after the copy. */
    public static String manifest(Machine machine) {
        List<Map<String, String>> files = new ArrayList<>();
        for (MachineFile file : machine.files()) {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("path", file.path());
            entry.put("owner", file.owner() == null ? "root" : file.owner());
            entry.put("mode", file.mode() == null ? "0644" : file.mode());
            files.add(entry);
        }
        try {
            return JSON.writeValueAsString(Map.of("files", files));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Where uploaded files come from when a build context is written. */
    public interface FileSource {
        long size(String fileId);

        void copy(String fileId, OutputStream out) throws IOException;
    }

    /** One machine's build context: root/&lt;path&gt; per file, setup.sh when there is a script, and the manifest. */
    public static void writeContext(Machine machine, FileSource source, OutputStream out) throws IOException {
        TarWriter tar = new TarWriter(out);
        for (MachineFile file : machine.files()) {
            int mode = Integer.parseInt(file.mode() == null ? "0644" : file.mode(), 8) & 07777;
            tar.file("root" + file.path(), mode, source.size(file.id()), sink -> source.copy(file.id(), sink));
        }
        if (machine.setup() != null && !machine.setup().isBlank()) {
            tar.file("setup.sh", 0755, machine.setup().getBytes(StandardCharsets.UTF_8));
        }
        tar.file("amaterasu-build.json", 0644, manifest(machine).getBytes(StandardCharsets.UTF_8));
        tar.finish();
    }

    /**
     * The compose file for the built images: one service per machine, named and reachable by its name on one internal
     * network. The bastion is labelled for SSH and every machine whose base makes per-player logins for accounts.
     */
    public static String compose(List<Machine> machines, Map<String, String> images) {
        StringBuilder yml = new StringBuilder()
                .append("# Written by Amaterasu from this environment's machines. Change the machines and build again.\n")
                .append("services:\n");
        for (Machine machine : machines) {
            String image = images.get(machine.name());
            if (image == null) {
                throw new IllegalStateException(machine.name() + " has no built image");
            }
            yml.append("  ").append(machine.name()).append(":\n")
                    .append("    image: ").append(image).append('\n')
                    .append("    hostname: ").append(machine.name()).append('\n');
            if (machine.bastion() || machine.hasAccounts()) {
                yml.append("    labels:\n");
                if (machine.bastion()) {
                    yml.append("      ").append(ComposeFacts.BASTION_LABEL).append(": \"true\"\n");
                }
                if (machine.hasAccounts()) {
                    yml.append("      ").append(ComposeFacts.ACCOUNTS_LABEL).append(": \"true\"\n");
                }
            }
            yml.append("    networks:\n      - lab\n");
        }
        yml.append("networks:\n  lab:\n    internal: true\n");
        return yml.toString();
    }
}
