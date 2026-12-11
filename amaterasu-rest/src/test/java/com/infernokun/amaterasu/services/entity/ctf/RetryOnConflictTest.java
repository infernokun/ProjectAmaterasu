package com.infernokun.amaterasu.services.entity.ctf;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryOnConflictTest {
    @Test
    void aDoubleSubmitThatLostTheRaceIsTriedOnceMore() {
        AtomicInteger tries = new AtomicInteger();
        String result = RetryOnConflict.once(() -> {
            if (tries.incrementAndGet() == 1) {
                throw new DataIntegrityViolationException("duplicate answer record");
            }
            return "recorded";
        });
        assertThat(result).isEqualTo("recorded");
        assertThat(tries).hasValue(2);
    }

    @Test
    void aSecondConflictAndOtherErrorsReachTheCaller() {
        AtomicInteger tries = new AtomicInteger();
        assertThatThrownBy(() -> RetryOnConflict.once(() -> {
            tries.incrementAndGet();
            throw new OptimisticLockingFailureException("modified");
        })).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(tries).hasValue(2);

        assertThatThrownBy(() -> RetryOnConflict.once(() -> {
            throw new IllegalStateException("Maximum attempts reached");
        })).isInstanceOf(IllegalStateException.class);
    }
}
