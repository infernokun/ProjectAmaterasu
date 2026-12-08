package com.infernokun.amaterasu.components;

import com.infernokun.amaterasu.config.AmaterasuConfig;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.services.alt.AuthenticationService;
import com.infernokun.amaterasu.services.entity.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor
public class ApplicationInitializer implements ApplicationRunner {
    private final UserService userService;
    private final AmaterasuConfig amaterasuConfig;
    private final AuthenticationService authenticationService;
    private final PasswordEncoder passwordEncoder;

    @Override
    public void run(ApplicationArguments args) {
        String username = amaterasuConfig.getDefaultAdminUsername();
        String password = amaterasuConfig.getDefaultAdminPassword();
        Optional<User> existing = userService.findByUsernameIgnoreCase(username);
        if (existing.isPresent()) {
            resetFromConfig(existing.get(), password);
            return;
        }

        boolean generated = password == null || password.isBlank();
        if (generated) {
            byte[] bytes = new byte[18];
            new SecureRandom().nextBytes(bytes);
            password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }

        User admin = new User();
        admin.setRole(Role.ADMIN);
        admin.setUsername(username);
        admin.setEmail(username + "@amaterasu.local");
        admin.setPassword(password);
        userService.registerUser(admin);

        if (generated) {
            log.warn("Created admin account '{}' with generated password: {} (set ADMIN_PASSWORD to choose one)",
                    username, password);
        } else {
            log.info("Created admin account '{}'", username);
        }
    }

    // ADMIN_PASSWORD wins on every start, so an operator who lost the password can set a new one
    private void resetFromConfig(User admin, String password) {
        if (password == null || password.isBlank() || passwordEncoder.matches(password, admin.getPassword())) {
            return;
        }
        try {
            authenticationService.resetPassword(admin.getId(), password);
            log.info("Admin password for '{}' set from ADMIN_PASSWORD", admin.getUsername());
        } catch (IllegalArgumentException e) {
            log.error("ADMIN_PASSWORD not applied to '{}': {}", admin.getUsername(), e.getMessage());
        }
    }
}
