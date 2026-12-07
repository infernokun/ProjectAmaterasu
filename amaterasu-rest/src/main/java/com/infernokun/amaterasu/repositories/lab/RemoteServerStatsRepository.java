package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
public interface RemoteServerStatsRepository extends JpaRepository<RemoteServerStats, String> {

    // Newest first, so a duplicate row cannot make the lookup throw
    Optional<RemoteServerStats> findFirstByRemoteServerIdOrderByUpdatedAtDesc(String remoteServerId);

    default Optional<RemoteServerStats> findByRemoteServerId(String remoteServerId) {
        return findFirstByRemoteServerIdOrderByUpdatedAtDesc(remoteServerId);
    }

    // Loads and removes each row, so a session still holding one does not trip over the deleted server
    @Transactional
    void deleteByRemoteServerId(String remoteServerId);
}
