package com.infernokun.amaterasu.config;

import com.infernokun.amaterasu.repositories.UserRepository;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rejects access tokens of users that no longer exist, are disabled, or changed their password after
 * the token was issued. Without this a stolen token would keep working until it expires. What it reads
 * about a user is kept for a few seconds, so a burst of requests does not read the user every time;
 * {@link #evict} drops it at once when the account changes.
 */
public class ActiveUserTokenValidator implements OAuth2TokenValidator<Jwt> {
    private static final OAuth2Error REVOKED = new OAuth2Error("invalid_token", "Token is no longer valid", null);
    static final Duration KEEP = Duration.ofSeconds(5);
    private static final Map<String, Entry> SEEN = new ConcurrentHashMap<>();

    private final UserRepository userRepository;
    private final Clock clock;

    /** Whether the user may sign in, and since when tokens count; {@code active} false for a missing user. */
    private record Entry(boolean active, Instant validAfter, Instant readAt) {
    }

    public ActiveUserTokenValidator(UserRepository userRepository) {
        this(userRepository, Clock.systemUTC());
    }

    ActiveUserTokenValidator(UserRepository userRepository, Clock clock) {
        this.userRepository = userRepository;
        this.clock = clock;
    }

    /** Forgets what was read about the user, after a role, password, session or disabled change. */
    public static void evict(String userId) {
        if (userId != null) {
            SEEN.remove(userId);
        }
    }

    static void evictAll() {
        SEEN.clear();
    }

    /** Account changes made elsewhere (deletion, team moves, directory syncs) also drop what was read. */
    @org.springframework.stereotype.Component
    static class Evictions {
        @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
        public void onAccess(com.infernokun.amaterasu.services.accounts.PlayerAccessChangedEvent event) {
            if (event.everyone()) {
                evictAll();
            } else {
                event.userIds().forEach(ActiveUserTokenValidator::evict);
            }
        }

        @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
        public void onAccount(com.infernokun.amaterasu.services.accounts.HubSyncEvent event) {
            event.userIds().forEach(ActiveUserTokenValidator::evict);
        }
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        Instant issuedAt = jwt.getIssuedAt();
        String userId = jwt.getSubject();
        if (userId == null) {
            return OAuth2TokenValidatorResult.failure(REVOKED);
        }
        Instant now = clock.instant();
        Entry entry = SEEN.get(userId);
        if (entry == null || entry.readAt().plus(KEEP).isBefore(now)) {
            entry = userRepository.findById(userId)
                    .map(user -> new Entry(user.isEnabled(), user.getSessionsValidAfter(), now))
                    .orElse(new Entry(false, null, now));
            SEEN.put(userId, entry);
        }
        boolean valid = entry.active() && (entry.validAfter() == null
                || (issuedAt != null && !issuedAt.isBefore(entry.validAfter())));
        return valid ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(REVOKED);
    }
}
