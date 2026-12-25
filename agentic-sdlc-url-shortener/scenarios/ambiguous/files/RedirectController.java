package com.acme.shortener.web;

import java.net.URI;

import com.acme.shortener.domain.Campaign;
import com.acme.shortener.domain.Link;
import com.acme.shortener.service.ClickRecorder;
import com.acme.shortener.service.LinkService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Public redirect endpoint: the latency-critical path. */
@RestController
public class RedirectController {

    private final LinkService service;
    private final ClickRecorder clicks;

    public RedirectController(LinkService service, ClickRecorder clicks) {
        this.service = service;
        this.clicks = clicks;
    }

    /**
     * 302 rather than 301: browsers must not cache the hop, so every click is
     * counted and a link can still be disabled after it has been shared.
     * UTM parameters on the short link attribute the click to a campaign.
     */
    @GetMapping("/{code:[A-Za-z0-9_-]{3,32}}")
    public ResponseEntity<Void> redirect(@PathVariable String code, HttpServletRequest request) {
        Link link = service.resolve(code);
        clicks.record(code, request.getRemoteAddr(), request.getHeader(HttpHeaders.USER_AGENT),
                request.getHeader(HttpHeaders.REFERER), Campaign.fromQuery(request::getParameter));
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(link.url()))
                .cacheControl(CacheControl.noStore().cachePrivate())
                .build();
    }
}
