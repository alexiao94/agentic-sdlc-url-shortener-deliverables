package com.acme.shortener.web;

import java.util.List;

import com.acme.shortener.repository.BlockedDomainRepository.BlockedDomain;
import com.acme.shortener.service.BlockedDomainService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operator API for the destination denylist (behind the API-key interceptor like all of /api/**). */
@RestController
@RequestMapping("/api/v1/blocked-domains")
public class BlockedDomainController {

    private static final Logger log = LoggerFactory.getLogger(BlockedDomainController.class);

    public record BlockDomainRequest(@NotBlank @Size(max = 253) String domain, @NotBlank @Size(max = 500) String reason) {
    }

    private final BlockedDomainService service;

    public BlockedDomainController(BlockedDomainService service) {
        this.service = service;
    }

    /** Lists blocked destination domains. */
    @GetMapping
    public List<BlockedDomain> list() {
        return service.list();
    }

    /** Blocks a domain and all of its subdomains, for new and existing links. */
    @PostMapping
    public ResponseEntity<BlockedDomain> block(@Valid @RequestBody BlockDomainRequest body) {
        BlockedDomain d = service.block(body.domain(), body.reason());
        log.info("domain_blocked domain={}", d.domain());
        return ResponseEntity.status(HttpStatus.CREATED).body(d);
    }

    /** Removes a domain from the denylist. */
    @DeleteMapping("/{domain}")
    public ResponseEntity<Void> unblock(@PathVariable String domain) {
        service.unblock(domain);
        log.info("domain_unblocked domain={}", domain);
        return ResponseEntity.noContent().build();
    }
}
