package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.LabSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface LabSessionRepository extends JpaRepository<LabSession, String> {
    Optional<LabSession> findFirstByRoomIdAndEndedAtIsNullOrderByNumberDesc(String roomId);

    Optional<LabSession> findFirstByRoomIdOrderByNumberDesc(String roomId);

    List<LabSession> findByRoomIdOrderByNumberDesc(String roomId);
}
