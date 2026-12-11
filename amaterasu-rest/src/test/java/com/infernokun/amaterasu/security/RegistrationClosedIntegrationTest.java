package com.infernokun.amaterasu.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** With self-registration turned off, only staff make accounts, and the web app is told so. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:registration-closed;DB_CLOSE_DELAY=-1",
        "amaterasu.registration-open=false"})
@AutoConfigureMockMvc
class RegistrationClosedIntegrationTest extends IntegrationSupport {

    @Test
    void registeringIsRefusedAndApplicationInfoSaysSo() throws Exception {
        String username = unique("walkin");
        send(post("/api/auth/register"), Map.of("username", username, "password", "password123"), null)
                .andExpect(status().isForbidden());
        assertThat(userRepository.findByUsername(username)).isEmpty();

        send(post("/api/application-info"), Map.of("name", "Range", "description", "Event"), null).andExpect(status().isOk());
        assertThat(data(call(get("/api/application-info"), null).andExpect(status().isOk()).andReturn())
                .get("registrationOpen").asBoolean()).isFalse();
    }
}
