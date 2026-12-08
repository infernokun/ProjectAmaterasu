package com.infernokun.amaterasu.models;

/**
 * One network a mixed copy shares between its VMs and its containers: the templates' {@code bridge}, the
 * compose {@code network} of the same name, and the Proxmox SDN {@code vnet} with VXLAN id {@code vni}
 * that joins them.
 */
public record LabSegment(String bridge, String network, String vnet, Integer vni) {
}
