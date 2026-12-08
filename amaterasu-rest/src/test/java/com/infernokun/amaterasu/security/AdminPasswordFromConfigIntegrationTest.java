package com.infernokun.amaterasu.security;

import com.infernokun.amaterasu.components.ApplicationInitializer;
import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.services.alt.AuthenticationService;
import com.infernokun.amaterasu.services.entity.RefreshTokenService;
import com.infernokun.amaterasu.services.entity.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** ADMIN_PASSWORD creates the admin, and resets an existing admin's password on start when it differs. */
@SpringBootTest
@AutoConfigureMockMvc
class AdminPasswordFromConfigIntegrationTest extends IntegrationSupport {
    @Autowired UserService userService;
    @Autowired AuthenticationService authenticationService;
    @Autowired RefreshTokenService refreshTokenService;

    private void start(String username, String password) {
        AmaterasuConfig config = new AmaterasuConfig();
        config.setDefaultAdminUsername(username);
        config.setDefaultAdminPassword(password);
        new ApplicationInitializer(userService, config, authenticationService, passwordEncoder).run(null);
    }

    private User signedInAdmin() throws Exception {
        User admin = user(Role.ADMIN, null);
        token(admin);
        assertThat(refreshTokenService.getActiveSessionsForUser(admin.getId())).isNotEmpty();
        return admin;
    }

    private User reload(User user) {
        return userRepository.findById(user.getId()).orElseThrow();
    }

    @Test
    void createsTheAdminWithTheConfiguredPassword() throws Exception {
        String username = unique("adm");
        start(username, "Configured-pass1");

        User admin = userRepository.findByUsernameIgnoreCase(username).orElseThrow();
        assertThat(admin.getRole()).isEqualTo(Role.ADMIN);
        assertThat(passwordEncoder.matches("Configured-pass1", admin.getPassword())).isTrue();
        token(username, "Configured-pass1");
    }

    @Test
    void resetsADifferentPasswordAndSignsOutItsSessions() throws Exception {
        User admin = signedInAdmin();
        start(admin.getUsername(), "Reset-pass-1234");

        User after = reload(admin);
        assertThat(passwordEncoder.matches("Reset-pass-1234", after.getPassword())).isTrue();
        assertThat(after.getSessionsValidAfter()).isNotNull();
        assertThat(refreshTokenService.getActiveSessionsForUser(admin.getId())).isEmpty();
        assertThat(events("PASSWORD_RESET", admin.getId())).hasSize(1);
        token(admin.getUsername(), "Reset-pass-1234");
    }

    @Test
    void leavesAMatchingPasswordAndItsSessionsAlone() throws Exception {
        User admin = signedInAdmin();
        start(admin.getUsername(), PASSWORD);

        User after = reload(admin);
        assertThat(after.getPassword()).isEqualTo(admin.getPassword());
        assertThat(refreshTokenService.getActiveSessionsForUser(admin.getId())).isNotEmpty();
        assertThat(events("PASSWORD_RESET", admin.getId())).isEmpty();
    }

    @Test
    void blankLeavesTheExistingPasswordAlone() throws Exception {
        User admin = signedInAdmin();
        start(admin.getUsername(), "  ");
        start(admin.getUsername(), null);

        User after = reload(admin);
        assertThat(after.getPassword()).isEqualTo(admin.getPassword());
        assertThat(refreshTokenService.getActiveSessionsForUser(admin.getId())).isNotEmpty();
    }

    @Test
    void aTooShortPasswordIsNotAppliedAndDoesNotStopTheStart() throws Exception {
        User admin = signedInAdmin();
        start(admin.getUsername(), "short");

        assertThat(reload(admin).getPassword()).isEqualTo(admin.getPassword());
        assertThat(refreshTokenService.getActiveSessionsForUser(admin.getId())).isNotEmpty();
    }
}
