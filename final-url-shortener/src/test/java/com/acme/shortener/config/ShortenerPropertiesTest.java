package com.acme.shortener.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.acme.shortener.error.AliasReservedException;
import com.acme.shortener.repository.LinkRepository;
import com.acme.shortener.service.CodeGenerator;
import com.acme.shortener.service.LinkService;
import com.acme.shortener.service.RedirectCache;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ShortenerPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void failsToStartWithoutAnalyticsSecret() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.api-key-pepper=pepper")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(causeChainMessages(context.getStartupFailure())).contains("analyticsSecret");
                });
    }

    @Test
    void failsToStartWithBlankAnalyticsSecret() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.api-key-pepper=pepper",
                        "shortener.analytics-secret= ")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(causeChainMessages(context.getStartupFailure())).contains("analyticsSecret");
                });
    }

    @Test
    void failsToStartWithoutApiKeyPepper() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(causeChainMessages(context.getStartupFailure())).contains("apiKeyPepper");
                });
    }

    @Test
    void bindsDefaultsWhenSecretsArePresent() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ShortenerProperties props = context.getBean(ShortenerProperties.class);
                    assertThat(props.rateLimit().writePerMinute()).isEqualTo(60);
                    assertThat(props.rateLimit().readPerMinute()).isEqualTo(600);
                    assertThat(props.rateLimit().redirectPerMinute()).isEqualTo(300);
                    assertThat(props.analytics().bufferCapacity()).isEqualTo(100_000);
                    assertThat(props.analytics().batchSize()).isEqualTo(500);
                    assertThat(props.analytics().streamMaxLen()).isPositive();
                    assertThat(props.redirectCacheTtl()).isEqualTo(Duration.ofMinutes(10));
                    assertThat(props.reservedAliases()).containsExactlyInAnyOrder(
                            "api", "healthz", "readyz", "actuator", "v3", "swagger-ui", "app");
                    assertThat(props.geoip().csvPath()).isNull();
                    assertThat(props.bootstrapApiKey()).isNull();
                });
    }

    @Test
    void limitsAreConfigurable() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper", "shortener.rate-limit.write-per-minute=5",
                        "shortener.analytics.buffer-capacity=10", "shortener.redirect-cache-ttl=30s")
                .run(context -> {
                    ShortenerProperties props = context.getBean(ShortenerProperties.class);
                    assertThat(props.rateLimit().writePerMinute()).isEqualTo(5);
                    assertThat(props.analytics().bufferCapacity()).isEqualTo(10);
                    assertThat(props.redirectCacheTtl()).isEqualTo(Duration.ofSeconds(30));
                });
    }

    // ---------- registration settings ----------

    @Test
    void registrationDefaultsAreEnabledWithLimitFive() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ShortenerProperties.Registration registration =
                            context.getBean(ShortenerProperties.class).registration();
                    assertThat(registration.enabled()).isTrue();
                    assertThat(registration.rateLimitPerHour()).isEqualTo(5);
                    assertThat(registration).isEqualTo(ShortenerProperties.Registration.defaults());
                });
    }

    @Test
    void registrationSettingsAreConfigurable() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper", "shortener.registration.enabled=false",
                        "shortener.registration.rate-limit-per-hour=12")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ShortenerProperties.Registration registration =
                            context.getBean(ShortenerProperties.class).registration();
                    assertThat(registration.enabled()).isFalse();
                    assertThat(registration.rateLimitPerHour()).isEqualTo(12);
                });
    }

    @Test
    void nonPositiveRegistrationLimitFailsValidation() {
        for (String value : new String[] {"0", "-1"}) {
            runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                            "shortener.api-key-pepper=pepper", "shortener.registration.rate-limit-per-hour=" + value)
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(causeChainMessages(context.getStartupFailure())).contains("rateLimitPerHour");
                    });
        }
    }

    @Test
    void delegatingConstructorsUseDefaultRegistration() {
        ShortenerProperties props = new ShortenerProperties("http://s.test", "secret", "pepper", null,
                new ShortenerProperties.RateLimit(1, 1, 1), new ShortenerProperties.Analytics(1, 1, 1),
                Duration.ofMinutes(1), java.util.List.of("app"), new ShortenerProperties.Geoip(null));
        assertThat(props.registration()).isEqualTo(ShortenerProperties.Registration.defaults());
        assertThat(props.web()).isEqualTo(ShortenerProperties.Web.defaults());
        assertThat(props.auth()).isEqualTo(ShortenerProperties.Auth.defaults());
    }

    // ---------- auth settings ----------

    @Test
    void authDefaultsBind() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ShortenerProperties.Auth auth = context.getBean(ShortenerProperties.class).auth();
                    assertThat(auth.bcryptCost()).isEqualTo(12);
                    assertThat(auth.accountFailureLimit()).isEqualTo(5);
                    assertThat(auth.addressFailureLimit()).isEqualTo(20);
                    assertThat(auth.failureWindow()).isEqualTo(Duration.ofMinutes(15));
                    assertThat(auth.setPasswordLinkTtl()).isEqualTo(Duration.ofHours(24));
                    assertThat(auth).isEqualTo(ShortenerProperties.Auth.defaults());
                });
    }

    @Test
    void authSettingsAreConfigurable() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper", "shortener.auth.bcrypt-cost=13",
                        "shortener.auth.account-failure-limit=3", "shortener.auth.failure-window=5m")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ShortenerProperties.Auth auth = context.getBean(ShortenerProperties.class).auth();
                    assertThat(auth.bcryptCost()).isEqualTo(13);
                    assertThat(auth.accountFailureLimit()).isEqualTo(3);
                    assertThat(auth.failureWindow()).isEqualTo(Duration.ofMinutes(5));
                });
    }

    @Test
    void bcryptCostBelowTwelveFailsValidation() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper", "shortener.auth.bcrypt-cost=11")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(causeChainMessages(context.getStartupFailure())).contains("bcryptCost");
                });
    }

    // ---------- web interface settings ----------

    @Test
    void webDefaultsBind() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ShortenerProperties.Web web = context.getBean(ShortenerProperties.class).web();
                    assertThat(web.sessionIdleTimeout()).isEqualTo(Duration.ofMinutes(30));
                    assertThat(web.sessionMaxLifetime()).isEqualTo(Duration.ofHours(8));
                    assertThat(web.cookieSecure()).isTrue();
                    assertThat(web).isEqualTo(ShortenerProperties.Web.defaults());
                });
    }

    @Test
    void webSettingsAreConfigurable() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper", "shortener.web.session-idle-timeout=5m",
                        "shortener.web.session-max-lifetime=2h", "shortener.web.cookie-secure=false")
                .run(context -> {
                    ShortenerProperties.Web web = context.getBean(ShortenerProperties.class).web();
                    assertThat(web.sessionIdleTimeout()).isEqualTo(Duration.ofMinutes(5));
                    assertThat(web.sessionMaxLifetime()).isEqualTo(Duration.ofHours(2));
                    assertThat(web.cookieSecure()).isFalse();
                });
    }

    @Test
    void appIsStillReservedWhenReservedAliasesAreOverridden() {
        runner.withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                        "shortener.api-key-pepper=pepper", "shortener.reserved-aliases=api,healthz")
                .run(context -> {
                    ShortenerProperties props = context.getBean(ShortenerProperties.class);
                    assertThat(props.reservedAliases()).containsExactly("api", "healthz");

                    LinkRepository repository = mock(LinkRepository.class);
                    LinkService service = new LinkService(repository, mock(CodeGenerator.class),
                            mock(RedirectCache.class), props);
                    for (String alias : new String[] {"app", "APP", "App"}) {
                        assertThatThrownBy(() -> service.create(1L, "https://example.com", alias, null))
                                .isInstanceOf(AliasReservedException.class);
                    }
                    verify(repository, never()).insert(anyString(), anyString(), anyLong(), anyBoolean(), any());
                });
    }

    private static String causeChainMessages(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        return messages.toString();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ShortenerProperties.class)
    static class PropertiesConfiguration {
    }
}
