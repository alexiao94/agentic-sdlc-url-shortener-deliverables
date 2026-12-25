package com.acme.orchestrator.agents;

import java.util.Locale;
import java.util.Set;

/**
 * The model provider cannot serve requests right now for a reason outside the run: no credit, a spending
 * limit, an invalid or revoked key, rate limiting or an overload that outlasted the SDK's own retries, a
 * server that cannot be reached (a local Ollama that is not running) or a model it does not have.
 * The work itself is fine, so the coordinator does not fail the stage or use an attempt: it stops the run
 * safely, with the reason, so a person can fix the cause (e.g. add credit) and resume where it stopped.
 */
public class ProviderUnavailableException extends RuntimeException {

    private static final Set<String> UNAVAILABLE_ERRORS = Set.of("UnauthorizedException", "PermissionDeniedException",
            "PaymentRequiredException", "RateLimitException", "OverloadedException", "ServiceUnavailableException",
            "InternalServerException", "GatewayTimeoutException");
    private static final java.util.List<String> BILLING_WORDS = java.util.List.of("credit balance", "billing",
            "spend limit", "spending limit", "usage limit", "quota", "insufficient");

    public ProviderUnavailableException(String provider, Throwable cause) {
        super(provider + " is unavailable: " + firstLine(cause.getMessage()), cause);
    }

    /** Whether {@code e}, thrown by a provider SDK, means the provider cannot serve requests right now. */
    public static boolean isProviderSide(Throwable e) {
        String type = e.getClass().getSimpleName();
        if (UNAVAILABLE_ERRORS.contains(type)) {
            return true;
        }
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        if (type.equals("BadRequestException") && BILLING_WORDS.stream().anyMatch(message::contains)) {
            return true;
        }
        // The model id is not known to the provider (e.g. an Ollama model that was never pulled): configuration.
        if (type.equals("NotFoundException") && message.contains("model")) {
            return true;
        }
        // The server could not be reached at all (e.g. Ollama is not running).
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.ConnectException || t instanceof java.net.UnknownHostException) {
                return true;
            }
        }
        return false;
    }

    private static String firstLine(String s) {
        return s == null ? "(no message)" : s.lines().findFirst().orElse(s);
    }
}
