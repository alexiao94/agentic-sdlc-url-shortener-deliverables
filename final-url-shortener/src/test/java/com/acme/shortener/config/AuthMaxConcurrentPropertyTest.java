package com.acme.shortener.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class AuthMaxConcurrentPropertyTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class)
            .withPropertyValues("shortener.base-url=http://s.test", "shortener.analytics-secret=secret",
                    "shortener.api-key-pepper=pepper");

    @Test
    void bcryptMaxConcurrentIsNullByDefaultAndCostStaysTwelve() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ShortenerProperties.Auth auth = context.getBean(ShortenerProperties.class).auth();
            assertThat(auth.bcryptMaxConcurrent()).isNull();
            assertThat(auth.bcryptCost()).isEqualTo(12);
        });
    }

    @Test
    void bcryptMaxConcurrentIsConfigurable() {
        runner.withPropertyValues("shortener.auth.bcrypt-max-concurrent=6").run(context -> {
            assertThat(context.getBean(ShortenerProperties.class).auth().bcryptMaxConcurrent()).isEqualTo(6);
        });
    }

    @Test
    void nonPositiveBcryptMaxConcurrentFailsValidation() {
        runner.withPropertyValues("shortener.auth.bcrypt-max-concurrent=0")
                .run(context -> assertThat(context).hasFailed());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ShortenerProperties.class)
    static class PropertiesConfiguration {
    }
}
