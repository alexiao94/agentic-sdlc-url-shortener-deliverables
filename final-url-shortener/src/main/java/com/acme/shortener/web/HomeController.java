package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import io.swagger.v3.oas.annotations.Hidden;
import java.net.URI;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The canonical homepage is {@code /app/}. The bare root and {@code /app} both answer a 302 to it; the
 * page itself is public. A pure redirect or a static render: no database or Redis access. The GET handlers
 * also answer HEAD. The API documentation stays at {@code /swagger-ui/index.html}.
 */
@Hidden
@RestController
public class HomeController {

    static final URI WEB = URI.create("/app/");

    private final boolean registrationEnabled;

    public HomeController(ShortenerProperties properties) {
        this.registrationEnabled = properties.registration().enabled();
    }

    @Hidden
    @GetMapping("/")
    public ResponseEntity<Void> home() {
        return redirect();
    }

    @Hidden
    @GetMapping("/app")
    public ResponseEntity<Void> app() {
        return redirect();
    }

    @Hidden
    @GetMapping("/app/")
    public ResponseEntity<String> homepage(Principal principal) {
        return ResponseEntity.ok()
                .contentType(WebResponses.HTML)
                .cacheControl(CacheControl.noStore())
                .body(AuthPages.home(registrationEnabled, principal != null));
    }

    private static ResponseEntity<Void> redirect() {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(WEB)
                .cacheControl(CacheControl.noStore())
                .build();
    }
}
