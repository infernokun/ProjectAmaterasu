package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.exceptions.AnswerRateLimitException;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import org.springframework.stereotype.Service;

import java.time.Duration;

/** Caps how many answers one player sends in a lab per minute, as the lab's answersPerMinute says. */
@Service
public class AnswerThrottle {
    private final AttemptCounter counter;

    public AnswerThrottle(AttemptCounter counter) {
        this.counter = counter;
    }

    public void check(Room room, String userId) {
        Integer limit = room.getAnswersPerMinute();
        if (limit == null || limit <= 0) {
            return;
        }
        String key = "answer:" + room.getId() + ":" + userId;
        if (counter.increment(key, Room.RATE_WINDOW) > limit) {
            Duration left = counter.remaining(key);
            long seconds = Math.max(1, (left.toMillis() + 999) / 1000);
            throw new AnswerRateLimitException("Too many answers. You can send " + limit + " a minute in this lab; try again in "
                    + seconds + (seconds == 1 ? " second" : " seconds") + ".", seconds);
        }
    }
}
