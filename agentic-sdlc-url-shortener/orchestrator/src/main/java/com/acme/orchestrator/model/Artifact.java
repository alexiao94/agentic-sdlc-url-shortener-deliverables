package com.acme.orchestrator.model;

import java.time.Instant;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/**
 * A versioned output in the cross-stage context. {@code derivedFrom} records
 * the exact versions (by hash) of the inputs it was produced from, which is
 * what makes decision lineage and staleness detection possible.
 */
public record Artifact(String key, int version, String producer, int attempt, String hash, Instant createdAt,
                       Map<String, String> derivedFrom, JsonNode value) {
}
