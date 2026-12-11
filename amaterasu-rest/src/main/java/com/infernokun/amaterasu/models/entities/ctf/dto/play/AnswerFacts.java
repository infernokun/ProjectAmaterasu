package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import java.time.LocalDateTime;
import java.util.List;

/**
 * An answer record as the boards read it: who, which question, the outcome and the attempt times, without the
 * attempts' text, code and output.
 */
public record AnswerFacts(String id, String roomUserId, String userId, String username, String questionId,
                          Boolean correct, LocalDateTime solvedAt, Integer attempts, Integer score, String creditedBy,
                          List<LocalDateTime> attemptTimes) {
}
