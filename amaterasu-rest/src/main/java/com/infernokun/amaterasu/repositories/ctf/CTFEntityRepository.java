package com.infernokun.amaterasu.repositories.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CTFEntityRepository extends JpaRepository<CTFEntity, String> {

    @Query("SELECT DISTINCT c FROM CTFEntity c LEFT JOIN FETCH c.flags")
    List<CTFEntity> findAllWithFlags();

    @Query("SELECT DISTINCT c FROM CTFEntity c LEFT JOIN FETCH c.flags WHERE c.id = :id")
    Optional<CTFEntity> findByIdWithFlags(@Param("id") String id);

    List<CTFEntity> findByRoomId(String roomId);

    List<CTFEntity> findByLabId(String labId);

    /** Visible, active questions per lab. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount(c.room.id, COUNT(c)) FROM CTFEntity c WHERE c.room IS NOT NULL"
            + " AND (c.visible IS NULL OR c.visible = true) AND (c.isActive IS NULL OR c.isActive = true)"
            + " GROUP BY c.room.id")
    List<RoomCount> playableCountsByRoom();
}