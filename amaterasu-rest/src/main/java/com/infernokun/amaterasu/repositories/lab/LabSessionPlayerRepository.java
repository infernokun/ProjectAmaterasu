package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.LabSessionPlayer;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface LabSessionPlayerRepository extends JpaRepository<LabSessionPlayer, String> {
    List<LabSessionPlayer> findBySessionIdOrderByJoinedAtAsc(String sessionId);

    List<LabSessionPlayer> findBySessionIdIn(Collection<String> sessionIds);

    boolean existsBySessionIdAndUserId(String sessionId, String userId);

    long countBySessionId(String sessionId);
}
