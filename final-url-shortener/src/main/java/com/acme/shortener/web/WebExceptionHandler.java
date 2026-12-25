package com.acme.shortener.web;

import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.service.AnalyticsService.InvalidRangeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * HTML error pages for the web interface's controllers, ordered before the JSON
 * {@link com.acme.shortener.error.GlobalExceptionHandler}, which stays the error path of the REST
 * controllers. An unknown, deleted or another owner's link gives the 404 'Link not found' page (the same
 * page in every case, so existence is not revealed); an invalid analytics range or an unparsable date gives
 * the 400 page. Redis and database failures give the 503 page, anything else the 500 page. Exceptions are
 * logged by type only, never with request data.
 */
@ControllerAdvice(assignableTypes = {WebLoginController.class, WebAnalyticsController.class,
        WebLinkController.class, WebRegistrationController.class, WebPasswordController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(WebExceptionHandler.class);

    @ExceptionHandler(LinkNotFoundException.class)
    public ResponseEntity<String> handleLinkNotFound(LinkNotFoundException ex) {
        return WebResponses.page(HttpStatus.NOT_FOUND, ErrorPages.notFound(ErrorPages.LINK_NOT_FOUND));
    }

    @ExceptionHandler(InvalidRangeException.class)
    public ResponseEntity<String> handleInvalidRange(InvalidRangeException ex) {
        return WebResponses.page(HttpStatus.BAD_REQUEST, ErrorPages.badRequest(ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<String> handleBadParameter(MethodArgumentTypeMismatchException ex) {
        return WebResponses.page(HttpStatus.BAD_REQUEST,
                ErrorPages.badRequest("Dates must be given as YYYY-MM-DD."));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<String> handleStoreFailure(DataAccessException ex) {
        log.warn("Web page failed: data store unavailable ({})", ex.getClass().getSimpleName());
        return WebResponses.page(HttpStatus.SERVICE_UNAVAILABLE, ErrorPages.unavailable());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> handleOther(Exception ex) throws Exception {
        if (ex instanceof AccessDeniedException || ex instanceof AuthenticationException) {
            // Spring Security's handlers of the web chain render these (302 to sign-in, 403 page).
            throw ex;
        }
        log.error("Web page failed with an unhandled exception of type {}", ex.getClass().getName());
        return WebResponses.page(HttpStatus.INTERNAL_SERVER_ERROR, ErrorPages.serverError());
    }
}
