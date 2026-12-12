package com.infernokun.amaterasu.models.entities.lab;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * A lab-wide Pause or Stop still pausing or stopping its copies in the background, kept until the job ends, so a
 * restart that cuts the job off can finish it on boot. {@code stateAt} is the lab state the job acts for.
 */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab_run_job_mark")
public class LabRunJobMark {
    @Id
    private String roomId;
    /** PAUSING or STOPPING. */
    private String kind;
    private Instant stateAt;
    private String byUsername;
}
