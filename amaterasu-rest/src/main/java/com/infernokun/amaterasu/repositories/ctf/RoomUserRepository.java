package com.infernokun.amaterasu.repositories.ctf;

import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface RoomUserRepository extends JpaRepository<RoomUser, String> {
    Optional<RoomUser> findByUserAndRoom(User user, Room room);

    List<RoomUser> findByRoomIdOrderByPointsDesc(String roomId);

    List<RoomUser> findByRoomId(String roomId);

    List<RoomUser> findAllByUserId(String userId);

    Optional<RoomUser> findByUserId(String userId);

    @Query("SELECT ru FROM RoomUser ru WHERE ru.user.id = :userId AND ru.room.id IN :roomIds")
    List<RoomUser> findByUserIdAndRoomIds(@Param("userId") String userId, @Param("roomIds") List<String> roomIds);

    /** Seats per lab, leaving out the given statuses. */
    @Query("SELECT new com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount(ru.room.id, COUNT(ru)) FROM RoomUser ru"
            + " WHERE ru.roomUserStatus IS NULL OR ru.roomUserStatus NOT IN :out GROUP BY ru.room.id")
    List<RoomCount> countsByRoom(@Param("out") List<RoomUserStatus> out);
}