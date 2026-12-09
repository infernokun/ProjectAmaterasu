package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.LabAccount;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface LabAccountRepository extends JpaRepository<LabAccount, String> {
    Optional<LabAccount> findByTrackerIdAndUserId(String trackerId, String userId);

    List<LabAccount> findByTrackerId(String trackerId);

    List<LabAccount> findByUserId(String userId);

    List<LabAccount> findByUserIdStartingWith(String prefix);

    boolean existsByTrackerIdAndUsername(String trackerId, String username);
}
