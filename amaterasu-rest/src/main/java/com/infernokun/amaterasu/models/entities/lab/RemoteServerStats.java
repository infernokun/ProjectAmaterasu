package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.LabStatus;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
// One row per server; ServerStatsCleanup removes duplicates before Hibernate adds the key
@Table(name = "remote_server_stats", uniqueConstraints = @UniqueConstraint(
        name = "uk_remote_server_stats_server", columnNames = "remote_server_id"))
@ToString(exclude = "remoteServer")
public class RemoteServerStats extends StoredObject {
    private String hostname;
    private String osName;
    private String osVersion;
    private float totalRam;
    private float availableRam;
    private float usedRam;
    private int cpu;
    private double cpuUsagePercent;
    private float totalDiskSpace;
    private float availableDiskSpace;
    private float usedDiskSpace;
    /** Seconds. */
    private long uptime;
    @Enumerated(EnumType.STRING)
    private LabStatus status;
    /** Why the last check failed, or what a usable server cannot do yet. */
    @Column(length = 1000)
    private String warning;
    /** Agent hosts: the agent's, Docker's and Compose's versions, and the agent's TLS certificate. */
    private String agentVersion;
    private String dockerVersion;
    private String composeVersion;
    private String tlsFingerprint;
    @ManyToOne
    @JoinColumn(name = "remote_server_id")
    @JsonIgnore
    private RemoteServer remoteServer;
}
