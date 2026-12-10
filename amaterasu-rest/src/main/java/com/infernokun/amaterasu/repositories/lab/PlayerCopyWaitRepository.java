package com.infernokun.amaterasu.repositories.lab;

import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface PlayerCopyWaitRepository extends JpaRepository<PlayerCopyWait, String> {
    /** The line in order: first come, first served. */
    List<PlayerCopyWait> findByRoomIdOrderByJoinedAtAscIdAsc(String roomId);

    boolean existsByRoomId(String roomId);

    @Modifying
    @Transactional
    @Query("delete from PlayerCopyWait w where w.roomId = :roomId and w.userId = :userId")
    int leave(@Param("roomId") String roomId, @Param("userId") String userId);

    @Modifying
    @Transactional
    @Query("delete from PlayerCopyWait w where w.roomId = :roomId and w.target = :target")
    int leaveTarget(@Param("roomId") String roomId, @Param("target") String target);

    @Modifying
    @Transactional
    @Query("delete from PlayerCopyWait w where w.roomId = :roomId")
    int clear(@Param("roomId") String roomId);

    /** Every place a player holds, and every place held for their own copy. */
    @Modifying
    @Transactional
    @Query("delete from PlayerCopyWait w where w.userId = :userId or w.target = :target")
    int forget(@Param("userId") String userId, @Param("target") String target);
}
