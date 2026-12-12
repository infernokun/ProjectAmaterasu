package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.LabRunJobMark;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

public interface LabRunJobMarkRepository extends JpaRepository<LabRunJobMark, String> {
    /** Removes the lab's mark only if it is still the one for this job; a newer job keeps its own. */
    @Modifying
    @Transactional
    @Query("delete from LabRunJobMark m where m.roomId = :roomId and m.stateAt = :stateAt")
    int finished(@Param("roomId") String roomId, @Param("stateAt") Instant stateAt);
}
