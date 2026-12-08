package com.infernokun.amaterasu.models;

/**
 * A Docker copy's way in: the service labelled amaterasu.bastion, published by the agent. Shaped like a
 * Proxmox bastion VM's fields, so the web shows both the same way. {@code labSubnet} lists the lab
 * networks the bastion joins; {@code username} logs in with the copy's password.
 */
public record DockerBastion(String name, String accessAddress, Integer accessPort, String labSubnet, String username) {
}
