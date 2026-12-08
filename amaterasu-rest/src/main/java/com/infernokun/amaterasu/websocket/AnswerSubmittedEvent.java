package com.infernokun.amaterasu.websocket;

/** Published when a player submits an answer in a lab, right or wrong. */
public record AnswerSubmittedEvent(String roomId, String userId) {
}
