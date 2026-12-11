package com.infernokun.amaterasu.models.proxmox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

@Data
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ProxmoxNetwork {
    private String iface;
    private String address;
    private String cidr;
    /** The text after '#' in the stanza; a lab bridge's names its copy. */
    private String comments;
    /** 1 when the interface is up on the node; a bridge only in interfaces.new is not. */
    private Integer active;
}
