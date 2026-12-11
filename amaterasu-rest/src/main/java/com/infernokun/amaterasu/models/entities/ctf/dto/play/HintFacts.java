package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import java.time.LocalDateTime;

/** One unlocked hint, by answer record, as the boards read it. */
public record HintFacts(String answerId, LocalDateTime usedAt, Integer pointsDeducted, Integer usageOrder) {
}
