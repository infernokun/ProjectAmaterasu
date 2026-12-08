package com.infernokun.amaterasu.exceptions;

import lombok.Getter;

/** A player sent answers faster than the lab allows. Not an attempt. */
@Getter
public class AnswerRateLimitException extends TooManyAttemptsException {
    private final long retryAfterSeconds;

    public AnswerRateLimitException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
