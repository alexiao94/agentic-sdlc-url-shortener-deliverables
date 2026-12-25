package com.acme.shortener.web;

import java.net.URI;

import com.acme.shortener.domain.Link;
import com.acme.shortener.domain.LinkStats;
import com.acme.shortener.service.LinkService;
import com.acme.shortener.service.TokenBucketRateLimiter;
import com.acme.shortener.web.dto.CreateLinkRequest;
import com.acme.shortener.web.dto.LinkResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Management API (authenticated when API keys are configured). HTTP concerns only. */
@RestController
@RequestMapping("/api/v1/links")
public class LinkController {

    private static final Logger log = LoggerFactory.getLogger(LinkController.class);

    private final LinkService service;
    private final TokenBucketRateLimiter createLimiter;

    public LinkController(LinkService service, TokenBucketRateLimiter createLimiter) {
        this.service = service;
        this.createLimiter = createLimiter;
    }

    @PostMapping
    public ResponseEntity<LinkResponse> create(@Valid @RequestBody CreateLinkRequest body, HttpServletRequest request) {
        createLimiter.acquire(request.getRemoteAddr());
        Link link = service.create(body.url(), body.customAlias());
        log.info("link_created code={}", link.code());
        return ResponseEntity.created(URI.create("/api/v1/links/" + link.code())).body(toResponse(link));
    }

    @GetMapping("/{code}")
    public LinkResponse get(@PathVariable String code) {
        return toResponse(service.get(code));
    }

    @DeleteMapping("/{code}")
    public ResponseEntity<Void> delete(@PathVariable String code) {
        service.delete(code);
        log.info("link_disabled code={}", code);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{code}/stats")
    public LinkStats stats(@PathVariable String code) {
        return service.stats(code);
    }

    private LinkResponse toResponse(Link link) {
        return LinkResponse.from(link, service.shortUrl(link.code()));
    }
}
