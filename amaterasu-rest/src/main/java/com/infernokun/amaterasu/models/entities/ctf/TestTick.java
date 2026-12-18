package com.infernokun.amaterasu.models.entities.ctf;

import com.infernokun.amaterasu.models.entities.StoredObject;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * An author answered a question correctly in a test copy of its lab (or, in a lab without an environment, in Try it).
 * It counts while {@code fingerprint} still matches the question's answer settings. Never a score or an answer.
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
@Table(name = "lab_test_tick", uniqueConstraints = @UniqueConstraint(columnNames = {"room_id", "question_id", "user_id"}))
public class TestTick extends StoredObject {
    @Column(name = "room_id", nullable = false)
    private String roomId;

    @Column(name = "question_id", nullable = false)
    private String questionId;

    @Column(name = "user_id", nullable = false)
    private String userId;

    private Instant answeredAt;

    /** LabTestService.fingerprint of the question when it was answered. */
    private String fingerprint;
}
