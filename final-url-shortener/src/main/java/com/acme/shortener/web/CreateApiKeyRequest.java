package com.acme.shortener.web;

import com.acme.shortener.domain.Role;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Body of POST /api/v1/keys. */
@Schema(description = "A new API key to provision")
public record CreateApiKeyRequest(
        @Schema(description = "Owner of the key; links created with it belong to this owner",
                example = "team-marketing", maxLength = 100)
        @NotBlank @Size(max = 100) String owner,
        @Schema(description = "Role of the key", example = "CLIENT")
        @NotNull Role role) {
}
