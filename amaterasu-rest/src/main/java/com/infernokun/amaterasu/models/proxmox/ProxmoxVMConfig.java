package com.infernokun.amaterasu.models.proxmox;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Data
@Getter
@Setter
@ToString
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ProxmoxVMConfig {
    public static final String BASTION_TAG = "bastion";
    /** Players get their own login in clones of a template with this tag (it has amaterasu-account baked in). */
    public static final String ACCOUNTS_TAG = "accounts";
    /** On a bastion template this NIC keeps its own bridge: the uplink players SSH in through. */
    public static final String UPLINK_NIC = "net0";

    private String name;
    /** Free text; a clone's carries the mark of the copy it was made for. */
    private String description;
    /** PVE separates tags with ';' and accepts ',' or spaces on input. */
    private String tags;
    /** The cloud-init user. Clones of a template that has one get the copy's password. */
    private String ciuser;
    /** "1", "0" or a property string such as "enabled=1,fstrim_cloned_disks=1". */
    private String agent;
    /** "l26", "win11", ...; Windows templates take the PowerShell account script. */
    private String ostype;
    private Map<String, String> networks = new HashMap<>();
    private Map<String, String> ipconfigs = new HashMap<>();

    @JsonAnySetter
    public void setDynamicProperties(String key, Object value) {
        if (value == null) {
            return;
        }
        if (key.matches("net\\d+")) {
            networks.put(key, value.toString());
        } else if (key.matches("ipconfig\\d+")) {
            ipconfigs.put(key, value.toString());
        }
    }

    @JsonIgnore
    public List<String> getTagList() {
        if (tags == null || tags.isBlank()) {
            return List.of();
        }
        return Arrays.stream(tags.trim().split("[;,\\s]+")).filter(tag -> !tag.isBlank()).toList();
    }

    @JsonIgnore
    public boolean isBastion() {
        return getTagList().stream().anyMatch(BASTION_TAG::equalsIgnoreCase);
    }

    /** Players get their own login here; it needs the guest agent, which runs the account script. */
    @JsonIgnore
    public boolean isAccounts() {
        return isAgentEnabled() && getTagList().stream().anyMatch(ACCOUNTS_TAG::equalsIgnoreCase);
    }

    @JsonIgnore
    public boolean isWindows() {
        return ostype != null && ostype.toLowerCase(Locale.ROOT).startsWith("win");
    }

    private static final Pattern SSH_PORT_TAG = Pattern.compile("(?i)ssh-port-(\\d{1,5})");

    /**
     * The SSH port a bastion answers on, from an {@code ssh-port-N} tag; null for the default 22. For bastions
     * behind a port forward, and the Proxmox mock, whose SSH server can't take port 22 without root.
     */
    @JsonIgnore
    public Integer getSshPort() {
        for (String tag : getTagList()) {
            Matcher matcher = SSH_PORT_TAG.matcher(tag);
            if (matcher.matches()) {
                int port = Integer.parseInt(matcher.group(1));
                if (port > 0 && port <= 65535) {
                    return port == 22 ? null : port;
                }
            }
        }
        return null;
    }

    /** The NIC keeps its template bridge instead of moving to the lab bridge. */
    public boolean isUplink(String nic) {
        return isBastion() && UPLINK_NIC.equals(nic);
    }

    @JsonIgnore
    public boolean isAgentEnabled() {
        if (agent == null || agent.isBlank()) {
            return false;
        }
        for (String part : agent.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 1 || kv[0].equals("enabled")) {
                String value = kv[kv.length - 1].trim();
                return value.equals("1") || value.equalsIgnoreCase("true") || value.equalsIgnoreCase("on")
                        || value.equalsIgnoreCase("yes");
            }
        }
        return false;
    }

    @JsonIgnore
    public boolean hasCiuser() {
        return ciuser != null && !ciuser.isBlank();
    }
}
