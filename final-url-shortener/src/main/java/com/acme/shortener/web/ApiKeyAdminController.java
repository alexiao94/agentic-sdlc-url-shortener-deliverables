package com.acme.shortener.web;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.error.ErrorEnvelope;
import com.acme.shortener.security.SecurityConfig;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.AccountService.IssuedLink;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator-only provisioning and revocation of API keys, and set-password links for legacy accounts.
 *
 * <p>A legacy account (an API key but no password) gets web access through
 * {@code POST /api/v1/keys/{id}/set-password-link}: hand the returned link to the user through a private
 * channel. Revoking the key with {@code DELETE /api/v1/keys/{id}} ends their browser session on the next request.
 */
@RestController
@RequestMapping(path = "/api/v1/keys", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "API keys", description = "Operator-only API key administration")
@SecurityRequirement(name = SecurityConfig.BEARER_SCHEME)
@SecurityRequirement(name = SecurityConfig.API_KEY_SCHEME)
public class ApiKeyAdminController {

    /** Operator guidance on issuing a key for browser sign-in, published with the create operation. */
    public static final String BROWSER_ONBOARDING =
            "To onboard a non-technical user of the web interface, create a CLIENT key for them and hand the "
            + "plaintext key over through a secure channel; they sign in with it at /app/login. "
            + "Revoking the key signs them out on their next request.";

    private final ApiKeyService apiKeyService;
    private final AccountService accountService;
    private final String baseUrl;

    public ApiKeyAdminController(ApiKeyService apiKeyService, AccountService accountService,
            ShortenerProperties properties) {
        this.apiKeyService = apiKeyService;
        this.accountService = accountService;
        String base = properties.baseUrl();
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Create an API key",
            description = "Provisions a key for an owner and role. The plaintext key is returned only once. "
                    + BROWSER_ONBOARDING)
    @ApiResponse(responseCode = "201", description = "Key created",
            content = @Content(schema = @Schema(implementation = ApiKeyResponse.class)))
    @ApiResponse(responseCode = "400", description = "VALIDATION_FAILED",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: caller is not an OPERATOR",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public ResponseEntity<ApiKeyResponse> create(@Valid @RequestBody CreateApiKeyRequest request) {
        CreatedApiKey created = apiKeyService.create(request.owner(), request.role());
        ApiKeyResponse body = new ApiKeyResponse(
                created.key().id(), created.key().owner(), created.key().role(), created.plaintext());
        return ResponseEntity.status(HttpStatus.CREATED).body(body);
    }

    @PostMapping("/{id}/set-password-link")
    @Operation(summary = "Issue a set-password link",
            description = "Issues a single-use link, valid for 24 hours, under /app/set-password for an account "
                    + "that has no password, so the user can sign in to the web interface. An earlier unused "
                    + "link of the account is invalidated. The link is returned only once and only its hash is "
                    + "stored; hand it over through a private channel.")
    @ApiResponse(responseCode = "201", description = "Link issued",
            content = @Content(schema = @Schema(implementation = SetPasswordLinkResponse.class)))
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: caller is not an OPERATOR",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "404", description = "KEY_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "409", description = "PASSWORD_ALREADY_SET: the account already has a password",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public ResponseEntity<SetPasswordLinkResponse> issueSetPasswordLink(
            @Parameter(description = "Account (key) id") @PathVariable long id) {
        IssuedLink link = accountService.issueSetPasswordLink(id);
        SetPasswordLinkResponse body = new SetPasswordLinkResponse(
                baseUrl + "/app/set-password?token=" + link.token(), link.expiresAt());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(body);
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Revoke an API key",
            description = "Revokes the key; requests using it are rejected with 401 from the next request on.")
    @ApiResponse(responseCode = "204", description = "Key revoked")
    @ApiResponse(responseCode = "401", description = "UNAUTHORIZED: missing, malformed, unknown or revoked key",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "403", description = "FORBIDDEN: caller is not an OPERATOR",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    @ApiResponse(responseCode = "404", description = "KEY_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ErrorEnvelope.class)))
    public ResponseEntity<Void> revoke(@Parameter(description = "Key id") @PathVariable long id) {
        apiKeyService.revoke(id);
        return ResponseEntity.noContent().build();
    }
}
