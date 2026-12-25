package com.acme.shortener.service;

import com.acme.shortener.repository.SetPasswordTokenRepository;
import java.time.Clock;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Read-only check of a set-password token, used to decide whether to render the form. Malformed tokens are
 * rejected without touching the database; nothing is consumed or logged.
 */
@Service
public class SetPasswordLinkChecker {

    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final SetPasswordTokenRepository tokens;
    private final Clock clock;

    public SetPasswordLinkChecker(SetPasswordTokenRepository tokens, Clock clock) {
        this.tokens = tokens;
        this.clock = clock;
    }

    /** Whether the token is well-formed, known, unused and unexpired. */
    public boolean isValid(String token) {
        if (token == null || !TOKEN_FORMAT.matcher(token).matches()) {
            return false;
        }
        return tokens.isActive(AccountService.hashToken(token), clock.instant());
    }
}
