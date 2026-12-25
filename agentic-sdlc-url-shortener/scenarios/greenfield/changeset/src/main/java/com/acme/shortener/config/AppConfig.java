package com.acme.shortener.config;

import java.time.Clock;

import com.acme.shortener.service.TokenBucketRateLimiter;
import com.acme.shortener.web.ApiKeyInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class AppConfig implements WebMvcConfigurer {

    private final ShortenerProperties props;

    public AppConfig(ShortenerProperties props) {
        this.props = props;
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TokenBucketRateLimiter createLinkRateLimiter() {
        return new TokenBucketRateLimiter(props.createRatePerMinute());
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Management API is authenticated; public redirects are not.
        registry.addInterceptor(new ApiKeyInterceptor(props.apiKeys())).addPathPatterns("/api/**");
    }
}
