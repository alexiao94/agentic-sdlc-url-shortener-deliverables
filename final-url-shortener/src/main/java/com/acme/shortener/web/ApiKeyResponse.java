package com.acme.shortener.web;

import com.acme.shortener.domain.Role;
import io.swagger.v3.oas.annotations.media.Schema;

/** Response of POST /api/v1/keys. The plaintext key appears here once and is never stored. */
@Schema(description = "A provisioned API key; apiKey is shown only in this response")
public record ApiKeyResponse(
        @Schema(description = "Key id, used to revoke it", example = "42") long id,
        @Schema(description = "Owner of the key", example = "team-marketing") String owner,
        @Schema(description = "Role of the key", example = "CLIENT") Role role,
        @Schema(description = "The plaintext API key; store it now, it cannot be retrieved again")
        String apiKey) {

    @Override
    public String toString() {
        return "ApiKeyResponse[id=" + id + ", role=" + role + ", apiKey=***]";
    }
}
