package com.infernokun.amaterasu.models.entities.lab;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** The TLS certificate an agent host presented on first contact, which later contacts must present again. */
@Entity
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "agent_certificate_pin")
public class AgentCertificatePin {
    @Id
    private String serverId;
    private String fingerprintSha256;
    /** A hash of the address, port and stored token it was taken with; editing any of them approves anew. */
    private String approvedFor;
    private LocalDateTime pinnedAt;
}
