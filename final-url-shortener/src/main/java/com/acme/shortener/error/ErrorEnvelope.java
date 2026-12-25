package com.acme.shortener.error;

/** The single error body of the service: {"error":{"code","message"}}. */
public record ErrorEnvelope(Detail error) {

    public record Detail(String code, String message) {
    }

    public static ErrorEnvelope of(String code, String message) {
        return new ErrorEnvelope(new Detail(code, message));
    }
}
