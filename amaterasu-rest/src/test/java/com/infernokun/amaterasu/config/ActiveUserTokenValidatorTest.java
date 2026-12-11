package com.infernokun.amaterasu.config;

import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.repositories.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ActiveUserTokenValidatorTest {
    private static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final UserRepository users = mock(UserRepository.class);
    private final MutableClock clock = new MutableClock();
    private final ActiveUserTokenValidator validator = new ActiveUserTokenValidator(users, clock);

    private static Jwt token(String userId, Instant issuedAt) {
        return Jwt.withTokenValue("t").header("alg", "none").subject(userId).issuedAt(issuedAt)
                .expiresAt(issuedAt.plusSeconds(900)).build();
    }

    @Test
    void readsTheUserOnceForABurstAndAgainAfterAChange() {
        String id = UUID.randomUUID().toString();
        User user = new User("ana", "x");
        user.setId(id);
        when(users.findById(id)).thenReturn(Optional.of(user));
        Jwt jwt = token(id, clock.now.minusSeconds(60));

        for (int i = 0; i < 20; i++) {
            assertThat(validator.validate(jwt).hasErrors()).isFalse();
        }
        verify(users, times(1)).findById(id);

        // Signed out everywhere: once evicted the old token stops working at once
        user.setSessionsValidAfter(clock.now);
        ActiveUserTokenValidator.evict(id);
        assertThat(validator.validate(jwt).hasErrors()).isTrue();
        verify(users, times(2)).findById(id);

        clock.now = clock.now.plus(ActiveUserTokenValidator.KEEP).plusSeconds(1);
        validator.validate(jwt);
        verify(users, times(3)).findById(id);
    }

    @Test
    void aMissingUserIsRefused() {
        String id = UUID.randomUUID().toString();
        when(users.findById(id)).thenReturn(Optional.empty());
        assertThat(validator.validate(token(id, clock.now)).hasErrors()).isTrue();
    }
}
