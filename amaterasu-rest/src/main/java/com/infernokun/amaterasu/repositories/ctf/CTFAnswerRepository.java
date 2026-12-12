package com.infernokun.amaterasu.repositories.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.AnswerFacts;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.HintFacts;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CTFAnswerRepository extends JpaRepository<CTFEntityAnswer, String> {
    Optional<CTFEntityAnswer> findByRoomUserIdAndCtfEntityId(String roomUserId, String ctfEntityId);

    List<CTFEntityAnswer> findByRoomUserId(String roomUserId);

    List<CTFEntityAnswer> findByRoomUserRoomId(String roomId);
    List<CTFEntityAnswer> findByCtfEntityId(String ctfEntityId);

    /** Every answer record in the lab, without the attempts' text, code and output. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.ctf.dto.play.AnswerFacts(a.id, ru.id, u.id, u.username, c.id, a.correct, a.solvedAt, a.attempts, a.score, a.creditedBy, a.attemptTimes, a.teamId, a.teamMode) FROM CTFEntityAnswer a JOIN a.roomUser ru JOIN ru.user u JOIN a.ctfEntity c"
            + " WHERE ru.room.id = :roomId")
    List<AnswerFacts> factsByRoom(@Param("roomId") String roomId);

    /** The lab's answer records for one question, without the attempts' text, code and output. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.ctf.dto.play.AnswerFacts(a.id, ru.id, u.id, u.username, c.id, a.correct, a.solvedAt, a.attempts, a.score, a.creditedBy, a.attemptTimes, a.teamId, a.teamMode) FROM CTFEntityAnswer a JOIN a.roomUser ru JOIN ru.user u JOIN a.ctfEntity c"
            + " WHERE ru.room.id = :roomId AND c.id = :questionId")
    List<AnswerFacts> factsByRoomAndQuestion(@Param("roomId") String roomId, @Param("questionId") String questionId);

    /** Hints unlocked in the lab. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.ctf.dto.play.HintFacts(a.id, h.usedAt, h.pointsDeducted, h.usageOrder, h.teamId, h.teamMode)"
            + " FROM CTFEntityHintUsage h JOIN h.ctfEntityAnswer a JOIN a.roomUser ru WHERE ru.room.id = :roomId")
    List<HintFacts> hintFactsByRoom(@Param("roomId") String roomId);

    /** Visible, active questions of its own lab the user solved, per lab. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount(ru.room.id, COUNT(a)) FROM CTFEntityAnswer a JOIN a.roomUser ru JOIN a.ctfEntity c"
            + " WHERE ru.user.id = :userId AND a.correct = true AND c.room.id = ru.room.id"
            + " AND (c.visible IS NULL OR c.visible = true) AND (c.isActive IS NULL OR c.isActive = true)"
            + " GROUP BY ru.room.id")
    List<RoomCount> playableSolvesByRoom(@Param("userId") String userId);
}
