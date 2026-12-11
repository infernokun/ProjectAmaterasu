package com.infernokun.amaterasu.models.proxmox;

import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.*;

import java.util.Map;

@Data
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ProxmoxVM {
    private int vmid;
    private String name;
    private String status;
    private long uptime;
    private long mem;
    private long maxmem;
    /** What the VM's process uses on the host (PVE 9); 0 when not reported. mem is the guest's own figure. */
    private long memhost;
    private double cpu;
    private int cpus;
    @JsonProperty("template")
    @Builder.Default
    private boolean template = false; // Default to false

    // Set by the deploy and kept across status reads; PVE never sends these
    public static final String BASTION = "bastion";
    /** "bastion" for the lab's way in from the LAN, else null. */
    private String role;
    /** The template's cloud-init user, who logs in with the copy's password. */
    private String ciuser;
    /** The template enables the guest agent, so readiness is tracked. */
    private boolean guestAgent;
    /** Players get their own login on this VM, made through its guest agent (template tag "accounts"). */
    private boolean accounts;
    /** A Windows guest: its account script is PowerShell. */
    private boolean windows;
    /** Whether the guest agent answers; null when it is not tracked. */
    private Boolean ready;
    /** A bastion's IPv4 on its uplink, from the guest agent. */
    private String accessAddress;
    /** A bastion's SSH port when it isn't 22, from an {@code ssh-port-N} tag on its template; null means 22. */
    private Integer accessPort;
    /** The bridge a bastion's uplink stays on, e.g. vmbr0. */
    private String uplinkBridge;
    /** The lab network behind a bastion, e.g. 172.16.0.0/24. */
    private String labSubnet;
    /** A bastion's NIC MACs as PVE generated them, by NIC (net0, net1, ...). */
    private Map<String, String> macs;
    /** The deploy finished setting this clone up (its NICs and password); null on VMs deployed before this was kept. */
    private Boolean configured;
    /** How many VMs the deploy that made this one was to clone; null on VMs deployed before this was kept. */
    private Integer deploymentSize;

    public ProxmoxVM(Integer vmid, ProxmoxVM proxmoxVM) {
        this.vmid = vmid;
        this.name = proxmoxVM.name;
        this.status = proxmoxVM.status;
        this.uptime = proxmoxVM.uptime;
        this.mem = proxmoxVM.mem;
        this.maxmem = proxmoxVM.maxmem;
        this.memhost = proxmoxVM.memhost;
        this.cpu = proxmoxVM.cpu;
        this.cpus = proxmoxVM.cpus;
        this.template = proxmoxVM.template;
    }

    @JsonIgnore
    public boolean isBastion() {
        return BASTION.equals(role);
    }

    /** Copies what the deploy and guest agent learned from the tracked copy of this VM. */
    public ProxmoxVM keepLabDetails(ProxmoxVM tracked) {
        if (tracked != null) {
            role = tracked.role;
            ciuser = tracked.ciuser;
            guestAgent = tracked.guestAgent;
            accounts = tracked.accounts;
            windows = tracked.windows;
            ready = tracked.ready;
            accessAddress = tracked.accessAddress;
            accessPort = tracked.accessPort;
            uplinkBridge = tracked.uplinkBridge;
            labSubnet = tracked.labSubnet;
            macs = tracked.macs;
            configured = tracked.configured;
            deploymentSize = tracked.deploymentSize;
        }
        if (guestAgent && !"running".equals(status)) {
            ready = false;
        }
        // A stopped bastion's lease may change by the next start, so it is read again then
        if (isBastion() && !"running".equals(status)) {
            accessAddress = null;
        }
        return this;
    }

    @JsonSetter("template")
    public void setTemplate(Integer template) {
        this.template = template != null && template == 1;
    }

    @JsonGetter("template")
    public int getTemplateAsInt() { // Force 1 or omit
        return template ? 1 : 0;
    }

    public String toJsonString() throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        return objectMapper.writeValueAsString(this);
    }


}