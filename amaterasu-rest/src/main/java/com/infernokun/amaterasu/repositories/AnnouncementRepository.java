package com.infernokun.amaterasu.repositories;

import com.infernokun.amaterasu.models.entities.Announcement;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface AnnouncementRepository extends JpaRepository<Announcement, String> {
    @Query("SELECT a FROM Announcement a WHERE (a.roomId = :roomId OR a.roomId IS NULL) AND a.createdAt > :since"
            + " ORDER BY a.createdAt DESC")
    List<Announcement> findForRoom(@Param("roomId") String roomId, @Param("since") Instant since, Pageable pageable);

    @Query("SELECT a FROM Announcement a WHERE a.roomId IS NULL AND a.createdAt > :since ORDER BY a.createdAt DESC")
    List<Announcement> findSiteWide(@Param("since") Instant since, Pageable pageable);

    @Modifying
    @Query("DELETE FROM Announcement a WHERE a.createdAt < :before")
    int deleteOlderThan(@Param("before") Instant before);
}
