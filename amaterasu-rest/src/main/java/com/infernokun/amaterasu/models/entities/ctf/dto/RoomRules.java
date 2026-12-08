package com.infernokun.amaterasu.models.entities.ctf.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.infernokun.amaterasu.models.entities.ctf.Room;

import java.time.Instant;

/**
 * A lab's clock, scoreboard freeze and answer rate, replaced as a whole: a null time is no limit and a null
 * or zero {@code answersPerMinute} lets players answer as fast as they like. Times are ISO instants.
 */
public record RoomRules(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant opensAt,
                        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant closesAt,
                        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant freezeAt,
                        Integer answersPerMinute) {
    public static RoomRules of(Room room) {
        return new RoomRules(room.getOpensAt(), room.getClosesAt(), room.getFreezeAt(), room.getAnswersPerMinute());
    }
}
