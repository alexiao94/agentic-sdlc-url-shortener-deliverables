package com.acme.shortener.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    static Stream<Arguments> domainExceptions() {
        return Stream.of(
                Arguments.of(new LinkNotFoundException(), HttpStatus.NOT_FOUND, "LINK_NOT_FOUND"),
                Arguments.of(new LinkExpiredException(), HttpStatus.GONE, "LINK_EXPIRED"),
                Arguments.of(new AliasTakenException("promo"), HttpStatus.CONFLICT, "ALIAS_TAKEN"),
                Arguments.of(new AliasReservedException("api"), HttpStatus.BAD_REQUEST, "ALIAS_RESERVED"),
                Arguments.of(new RateLimitedException(12), HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED"),
                Arguments.of(new KeyNotFoundException(), HttpStatus.NOT_FOUND, "KEY_NOT_FOUND"),
                Arguments.of(new ForbiddenException(), HttpStatus.FORBIDDEN, "FORBIDDEN"));
    }

    @ParameterizedTest
    @MethodSource("domainExceptions")
    void mapsDomainExceptionsToEnvelope(ShortenerException ex, HttpStatus status, String code) {
        ResponseEntity<ErrorEnvelope> response = handler.handleShortener(ex);

        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().error().code()).isEqualTo(code);
        assertThat(response.getBody().error().message()).isNotBlank();
    }

    @Test
    void rateLimitedSetsRetryAfter() {
        ResponseEntity<ErrorEnvelope> response = handler.handleShortener(new RateLimitedException(17));

        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("17");
    }

    @Test
    void retryAfterIsAtLeastOneSecond() {
        ResponseEntity<ErrorEnvelope> response = handler.handleShortener(new RateLimitedException(0));

        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
    }

    @Test
    void otherDomainExceptionsHaveNoRetryAfter() {
        ResponseEntity<ErrorEnvelope> response = handler.handleShortener(new LinkNotFoundException());

        assertThat(response.getHeaders().containsHeader(HttpHeaders.RETRY_AFTER)).isFalse();
    }

    @Test
    void mapsBeanValidationErrorsToValidationFailed() throws Exception {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "request");
        bindingResult.addError(new FieldError("request", "targetUrl", "must be an http or https URL"));
        bindingResult.addError(new FieldError("request", "alias", "must match pattern"));
        MethodArgumentNotValidException ex =
                new MethodArgumentNotValidException(sampleParameter(), bindingResult);

        ResponseEntity<ErrorEnvelope> response = handler.handleInvalidBody(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_FAILED");
        assertThat(response.getBody().error().message())
                .isEqualTo("alias: must match pattern; targetUrl: must be an http or https URL");
    }

    @Test
    void mapsUnreadableBodyToValidationFailedWithoutEchoingInput() {
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException(
                "JSON parse error near 'secret-input'", new MockHttpInputMessage(new byte[0]));

        ResponseEntity<ErrorEnvelope> response = handler.handleUnreadable(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_FAILED");
        assertThat(response.getBody().error().message()).doesNotContain("secret-input");
    }

    @Test
    void mapsTypeMismatchToValidationFailed() throws Exception {
        MethodArgumentTypeMismatchException ex = new MethodArgumentTypeMismatchException(
                "not-a-date", java.time.LocalDate.class, "from", sampleParameter(),
                new IllegalArgumentException("bad"));

        ResponseEntity<ErrorEnvelope> response = handler.handleTypeMismatch(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_FAILED");
        assertThat(response.getBody().error().message()).contains("from");
    }

    @Test
    void mapsMissingParameterToValidationFailed() {
        ResponseEntity<ErrorEnvelope> response =
                handler.handleMissingParameter(new MissingServletRequestParameterException("to", "LocalDate"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().error().code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void unexpectedExceptionsBecome500WithoutDetails() throws Exception {
        ResponseEntity<ErrorEnvelope> response = handler.handleOther(new IllegalStateException("db password x"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().error().code()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.getBody().error().message()).doesNotContain("password");
    }

    @Test
    void securityExceptionsAreLeftToSpringSecurity() {
        assertThatThrownBy(() -> handler.handleOther(new AccessDeniedException("no")))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void envelopeWriterWritesSameShape() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        new ErrorEnvelopeWriter().write(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "A valid API key is required");

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString())
                .isEqualTo("{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"A valid API key is required\"}}");
    }

    private static MethodParameter sampleParameter() throws NoSuchMethodException {
        Method method = GlobalExceptionHandlerTest.class.getDeclaredMethod("sampleEndpoint", String.class);
        return new MethodParameter(method, 0);
    }

    @SuppressWarnings("unused")
    private static void sampleEndpoint(String body) {
    }
}
