package com.infernokun.amaterasu.services.entity.ctf;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;

import java.util.function.Supplier;

/**
 * Runs an answer once more when it lost a race with another write to the same records, such as a double-clicked
 * Submit or a run finishing beside a flag answer. The second try sees what the first one's rival committed.
 */
public final class RetryOnConflict {
    private RetryOnConflict() {
    }

    public static <T> T once(Supplier<T> work) {
        try {
            return work.get();
        } catch (OptimisticLockingFailureException | DataIntegrityViolationException e) {
            return work.get();
        }
    }
}
