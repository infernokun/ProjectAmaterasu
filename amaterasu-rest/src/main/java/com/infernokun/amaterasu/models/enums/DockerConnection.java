package com.infernokun.amaterasu.models.enums;

/** How the API reaches a Docker host: SSH commands, or the Amaterasu Docker agent over HTTPS. */
public enum DockerConnection {
    SSH,
    AGENT
}
