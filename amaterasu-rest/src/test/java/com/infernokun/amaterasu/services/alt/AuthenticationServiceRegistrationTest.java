package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.exceptions.AuthFailedException;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.alt.RegistrationRequest;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.services.accounts.HubDirectorySync;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.RefreshTokenService;
import com.infernokun.amaterasu.services.entity.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Registration and the event directory: a name the directory holds for someone else cannot be registered. */
class AuthenticationServiceRegistrationTest {
    private final UserRepository users = mock(UserRepository.class);
    private final UserService userService = mock(UserService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final HubDirectorySync directory = mock(HubDirectorySync.class);
    private AuthenticationService service;

    @BeforeEach
    void setUp() {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenReturn("{bcrypt}");
        when(users.save(any(User.class))).thenAnswer(call -> {
            User user = call.getArgument(0);
            user.setId("id-" + user.getUsername());
            return user;
        });
        service = new AuthenticationService(users, encoder, mock(AuthenticationManager.class),
                mock(RefreshTokenService.class), userService, mock(LoginAttemptService.class), mock(AuditService.class),
                events, directory);
    }

    private static RegistrationRequest request(String username) {
        RegistrationRequest request = new RegistrationRequest();
        request.setUsername(username);
        request.setPassword("Str0ng-password");
        return request;
    }

    @Test
    void aNameTheDirectoryHoldsForSomeoneElseIsTaken() {
        when(directory.takenInDirectory("carol")).thenReturn(true);

        assertThatThrownBy(() -> service.registerUser(request("carol")))
                .isInstanceOf(AuthFailedException.class).hasMessage("That username is taken.");
        verify(users, never()).save(any());
        verifyNoInteractions(events);
    }

    @Test
    void aFreeNameRegisters() {
        assertThat(service.registerUser(request("dana"))).isTrue();
        verify(directory).takenInDirectory("dana");
        verify(users).save(any(User.class));
    }
}
