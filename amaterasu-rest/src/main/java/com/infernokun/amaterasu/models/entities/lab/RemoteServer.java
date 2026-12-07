package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.DockerConnection;
import com.infernokun.amaterasu.models.enums.ServerType;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "remote_server")
@ToString(exclude = "remoteServerStats")
public class RemoteServer extends StoredObject {
    private String name;
    private String ipAddress;
    private Integer port;
    @JsonIgnore
    private String username;
    @JsonIgnore
    private String password;
    @JsonIgnore
    private String apiToken;
    private ServerType serverType;
    private String nodeName;
    /** Docker hosts only; null is SSH, as every host was before the agent. */
    @Enumerated(EnumType.STRING)
    private DockerConnection dockerConnection;
    /** Set by an admin: no new deployments start here. Labs already on it keep running, pausing and resuming. */
    @Builder.Default
    private Boolean noNewLabs = false;
    @OneToOne(mappedBy = "remoteServer", cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "stats_id", referencedColumnName = "id")
    private RemoteServerStats remoteServerStats;

    /** A Docker host driven through the Amaterasu Docker agent. */
    public static boolean usesAgent(RemoteServer server) {
        return server != null && server.getServerType() == ServerType.DOCKER_HOST
                && server.getDockerConnection() == DockerConnection.AGENT;
    }
}
