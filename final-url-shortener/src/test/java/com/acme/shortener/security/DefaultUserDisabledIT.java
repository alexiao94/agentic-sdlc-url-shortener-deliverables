package com.acme.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.TestPropertySource;

/** REQ-14: no default Spring Security user, no default credential and no generated password in the output. */
@ExtendWith(OutputCaptureExtension.class)
// A distinct property forces a fresh context, so the startup output is really produced inside this class.
@TestPropertySource(properties = "spring.application.name=default-user-disabled-it")
class DefaultUserDisabledIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    @Test
    void startupDoesNotLogGeneratedPassword(CapturedOutput output) {
        assertThat(output.getAll()).doesNotContain("Using generated security password");
    }

    @Test
    void contextHasNoInMemoryUserDetailsManager() {
        assertThat(context.getBeansOfType(InMemoryUserDetailsManager.class)).isEmpty();
        assertThat(context.getBeansOfType(UserDetailsService.class)).hasSize(1);
    }

    @Test
    void defaultCredentialsCannotSignInToTheWeb() throws Exception {
        for (String[] pair : new String[][] {{"user", "password"}, {"user@example.com", "changeme-please"},
                {"admin@example.com", "admin-admin-admin"}}) {
            MockHttpServletResponse response = mockMvc.perform(post("/app/login").with(csrf())
                            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .param("email", pair[0]).param("password", pair[1]))
                    .andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getHeaders("Set-Cookie")).noneMatch(h -> h.startsWith(
                    WebSessionRepository.COOKIE_NAME + "="));
        }
    }

    @Test
    void apiKeyCallStillSucceeds() throws Exception {
        String key = apiKeyService.create("default-user-it", Role.OPERATOR).plaintext();
        mockMvc.perform(get("/actuator/prometheus").header("X-API-Key", key)).andExpect(status().isOk());
    }

    @Test
    void unauthenticatedApiCallGets401() throws Exception {
        mockMvc.perform(get("/api/v1/links"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }
}
