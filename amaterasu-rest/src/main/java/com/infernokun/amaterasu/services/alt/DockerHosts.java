package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import org.springframework.stereotype.Service;

/** The client for a Docker host: the agent's when it has one, SSH otherwise. */
@Service
public class DockerHosts {
    private final DockerService ssh;
    private final AgentDockerClient agent;

    public DockerHosts(DockerService ssh, AgentDockerClient agent) {
        this.ssh = ssh;
        this.agent = agent;
    }

    public DockerHostClient client(RemoteServer server) {
        return RemoteServer.usesAgent(server) ? agent : ssh;
    }

    public AgentDockerClient agent() {
        return agent;
    }
}
