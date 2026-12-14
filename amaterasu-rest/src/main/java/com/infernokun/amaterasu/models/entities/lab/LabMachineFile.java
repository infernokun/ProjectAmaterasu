package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.infernokun.amaterasu.models.entities.StoredObject;
import jakarta.persistence.*;
import lombok.*;

/**
 * A file uploaded for a machine of an environment built from base machines; the blueprint places it at a path in
 * one or more machines. The bytes live in the database, as for LabFile.
 */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab_machine_file", indexes = @Index(columnList = "lab_id"))
public class LabMachineFile extends StoredObject {
    /** The multipart limit (spring.servlet.multipart.max-file-size). */
    public static final int MAX_BYTES = 50 * 1024 * 1024;
    /** All of one environment's files together. */
    public static final long MAX_TOTAL_BYTES = 200L * 1024 * 1024;

    @ManyToOne(optional = false)
    @JoinColumn(name = "lab_id", nullable = false)
    @JsonIgnore
    private Lab lab;
    @Column(nullable = false)
    private String name;
    private String contentType;
    private long size;
    private String sha256;
    @JsonIgnore
    @Basic(fetch = FetchType.LAZY)
    @Column(nullable = false, length = MAX_BYTES)
    private byte[] data;
}
