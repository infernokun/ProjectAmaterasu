package com.infernokun.amaterasu.repositories.ctf;

import com.infernokun.amaterasu.models.entities.ctf.TestTick;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface TestTickRepository extends JpaRepository<TestTick, String> {
    List<TestTick> findByRoomId(String roomId);

    Optional<TestTick> findByRoomIdAndQuestionIdAndUserId(String roomId, String questionId, String userId);

    @Modifying
    @Transactional
    @Query("delete from TestTick t where t.roomId = :roomId")
    void deleteByRoomId(@Param("roomId") String roomId);
}
