package com.acme.shortener.web;

import com.acme.shortener.error.ErrorEnvelope;
import com.acme.shortener.security.ApiKeyPrincipal;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.service.AnalyticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Aggregated click analytics of the caller's links. */
@RestController
@RequestMapping(path = "/api/v1/links", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Analytics", description = "Aggregated click analytics of short links")
@SecurityRequirement(name = SecurityConfig.BEARER_SCHEME)
@SecurityRequirement(name = SecurityConfig.API_KEY_SCHEME)
public class AnalyticsController {

    private final AnalyticsService analyticsService;

    public AnalyticsController(AnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    @GetMapping("/{code}/analytics")
    @Operation(summary = "Get link analytics",
            description = "Totals, daily series and referrer, device, browser and country breakdowns over an "
                    + "inclusive UTC day range. Defaults to the last 30 UTC days ending today; at most 365 days.")
    @ApiResponse(responseCode = "200", description = "Aggregated analytics",
            content = @Content(schema = @Schema(implementation = AnalyticsResponse.class)))
    @ApiResponse(responseCode = "400",
            description = "VALIDATION_FAILED: bad date, from after to, or a range over 365 days",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "404", description = "LINK_NOT_FOUND: unknown, deleted or another owner's link",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public AnalyticsResponse analytics(@Parameter(hidden = true) @AuthenticationPrincipal ApiKeyPrincipal caller,
            @Parameter(description = "Short code or alias") @PathVariable String code,
            @Parameter(description = "First UTC day (inclusive), YYYY-MM-DD", example = "2025-01-01")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "Last UTC day (inclusive), YYYY-MM-DD", example = "2025-01-30")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return analyticsService.analytics(code, caller.id(), from, to);
    }
}
