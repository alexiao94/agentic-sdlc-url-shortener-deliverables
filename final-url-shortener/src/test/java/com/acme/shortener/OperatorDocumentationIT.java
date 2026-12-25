package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.web.ApiKeyAdminController;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

/**
 * The operator documentation (docs/) is generated from the code, so this test checks the sources the
 * generator reads: the OpenAPI descriptions, application.yml with its comments, the properties record and
 * README.md. It never reads docs/.
 */
class OperatorDocumentationIT extends AbstractIntegrationTest {

    @Test
    void keyIssuingOperationDescribesBrowserOnboarding() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String description = JsonPath.read(body, "$.paths['/api/v1/keys'].post.description");
        assertThat(description)
                .contains(ApiKeyAdminController.BROWSER_ONBOARDING)
                .contains("CLIENT")
                .contains("/app/login");
    }

    @Test
    void applicationYamlDocumentsTheWebSessionSettings() throws IOException {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();

        assertThat(properties).isNotNull();
        assertThat(properties.getProperty("shortener.web.session-idle-timeout")).isEqualTo("30m");
        assertThat(properties.getProperty("shortener.web.session-max-lifetime")).isEqualTo("8h");
        assertThat(properties.getProperty("shortener.web.cookie-secure")).isEqualTo("true");

        try (InputStream in = new ClassPathResource("application.yml").getInputStream()) {
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(raw).contains("# Browser sessions of the web interface (/app/**).");
        }
    }

    @Test
    void configurationDocumentsRegistrationProperties() throws IOException {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();
        assertThat(properties).isNotNull();
        assertThat(properties.getProperty("shortener.registration.enabled")).isEqualTo("true");
        assertThat(properties.getProperty("shortener.registration.rate-limit-per-hour")).isEqualTo("5");

        ShortenerProperties.Registration defaults = ShortenerProperties.Registration.defaults();
        assertThat(defaults.enabled()).isTrue();
        assertThat(defaults.rateLimitPerHour()).isEqualTo(5);

        try (InputStream in = new ClassPathResource("application.yml").getInputStream()) {
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(raw)
                    .contains("SHORTENER_REGISTRATION_ENABLED")
                    .contains("SHORTENER_REGISTRATION_RATE_LIMIT_PER_HOUR")
                    .contains("server.tomcat.remoteip.internal-proxies")
                    .contains("SHORTENER_API_KEY_PEPPER");
        }
    }

    @Test
    void changelogHasRegistrationEntry() throws IOException {
        String readme = Files.readString(Path.of("README.md"));
        assertThat(readme).contains("0.3.1").containsIgnoringCase("self-service registration");
        assertThat(Files.readString(Path.of("pom.xml"))).contains("<version>0.4.4</version>");
    }

    @Test
    void readmeDescribesHomeRedirectAndSwaggerLocation() throws IOException {
        String readme = Files.readString(Path.of("README.md"));
        assertThat(readme)
                .contains("Opening `/` redirects to the web interface at `/app/`")
                .contains("`/app` also redirects there")
                .contains("/swagger-ui/index.html");
    }

    @Test
    void readmeExplainsRegistration() throws IOException {
        String doc = Files.readString(Path.of("README.md"));
        assertThat(doc).contains("/app/register").contains("X-API-Key").contains("/app/login")
                .contains("shortener.registration.enabled")
                .contains("shortener.registration.rate-limit-per-hour");
    }
}
