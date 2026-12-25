package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Link;
import com.acme.shortener.error.ErrorEnvelope;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.service.LinkService;
import com.acme.shortener.service.LinkService.LinkDetails;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Create, get and delete short links. Every link belongs to the API key that created it. */
@RestController
@RequestMapping(path = "/api/v1/links", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Links", description = "Create, read and delete short links")
@SecurityRequirement(name = SecurityConfig.BEARER_SCHEME)
@SecurityRequirement(name = SecurityConfig.API_KEY_SCHEME)
public class LinkController {

    private final LinkService linkService;
    private final String baseUrl;

    public LinkController(LinkService linkService, ShortenerProperties properties) {
        this.linkService = linkService;
        this.baseUrl = properties.baseUrl();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Create a short link",
            description = "Creates a link with a generated 7-character code, or with the given custom alias.")
    @ApiResponse(responseCode = "201", description = "Link created",
            content = @Content(schema = @Schema(implementation = LinkResponse.class)))
    @ApiResponse(responseCode = "400",
            description = "VALIDATION_FAILED (target URL, alias or expiresAt invalid) or ALIAS_RESERVED",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "409", description = "ALIAS_TAKEN: alias used by any link, even deleted or expired",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public ResponseEntity<LinkResponse> create(@Parameter(hidden = true) @AuthenticationPrincipal ApiKeyPrincipal caller,
            @Valid @RequestBody CreateLinkRequest request) {
        Instant expiresAt = request.expiresAt() == null ? null : request.expiresAt().toInstant();
        Link link = linkService.create(caller.id(), request.targetUrl(), request.alias(), expiresAt);
        return ResponseEntity.status(HttpStatus.CREATED).body(LinkResponse.of(link, baseUrl, null));
    }

    @GetMapping("/{code}")
    @Operation(summary = "Get a short link", description = "Returns the caller's link with its total clicks.")
    @ApiResponse(responseCode = "200", description = "The link",
            content = @Content(schema = @Schema(implementation = LinkResponse.class)))
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "404", description = "LINK_NOT_FOUND: unknown, deleted or another owner's link",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public LinkResponse get(@Parameter(hidden = true) @AuthenticationPrincipal ApiKeyPrincipal caller,
            @Parameter(description = "Short code or alias") @PathVariable String code) {
        LinkDetails details = linkService.get(code, caller.id());
        return LinkResponse.of(details.link(), baseUrl, details.totalClicks());
    }

    @DeleteMapping("/{code}")
    @Operation(summary = "Delete a short link",
            description = "Soft-deletes the caller's link. Its code is never reused.")
    @ApiResponse(responseCode = "204", description = "Link deleted")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "404", description = "LINK_NOT_FOUND: unknown, deleted or another owner's link",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public ResponseEntity<Void> delete(@Parameter(hidden = true) @AuthenticationPrincipal ApiKeyPrincipal caller,
            @Parameter(description = "Short code or alias") @PathVariable String code) {
        linkService.delete(code, caller.id());
        return ResponseEntity.noContent().build();
    }
}
