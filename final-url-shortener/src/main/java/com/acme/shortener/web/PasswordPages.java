package com.acme.shortener.web;

import static com.acme.shortener.web.FormFields.field;
import static com.acme.shortener.web.HtmlEscaper.e;
import static com.acme.shortener.web.PageLayout.layout;

import com.acme.shortener.web.PageLayout.Csrf;
import java.util.Map;

/** The change-password, set-password and invalid-link pages. */
public final class PasswordPages {

    static final String INVALID_LINK = "This link is invalid or has expired";

    private PasswordPages() {
    }

    /**
     * The change-password form of a signed-in user. Nothing typed is echoed.
     *
     * @param csrf    the CSRF token of this form and of the sign-out form
     * @param changed whether to show the 'password changed' status
     * @param errors  field name ({@code current}, {@code newPassword}, {@code confirm}) to error message
     */
    public static String changePasswordForm(Csrf csrf, boolean changed, Map<String, String> errors) {
        StringBuilder main = new StringBuilder(2048);
        main.append("<h1>Change password</h1>\n");
        if (changed) {
            main.append("<p id=\"password-changed\" role=\"status\">Your password has been changed.</p>\n");
        }
        main.append("<form method=\"post\" action=\"/app/password\" class=\"form\" novalidate>\n");
        if (csrf != null) {
            main.append(csrf.field()).append('\n');
        }
        field(main, "current", "Current password (required)", "password", "", true,
                "Your password today.", errors);
        field(main, "newPassword", "New password (required)", "password", "", true,
                "At least 12 characters and at most 72 bytes; not a common password.", errors);
        field(main, "confirm", "Confirm new password (required)", "password", "", true,
                "Type the new password again.", errors);
        main.append("<button type=\"submit\">Change password</button>\n")
                .append("</form>\n")
                .append("<p><a href=\"/app/links/new\">Back to your links</a></p>\n");
        return layout("Change password", csrf, main.toString());
    }

    /**
     * The set-password form reached through an operator-issued link. The token travels in a hidden field;
     * the e-mail is preserved, escaped, the passwords never.
     *
     * @param errors field name ({@code email}, {@code password}, {@code confirm}) to error message
     */
    public static String setPasswordForm(Csrf csrf, String token, String email, Map<String, String> errors) {
        StringBuilder main = new StringBuilder(2048);
        main.append("<h1>Set your password</h1>\n")
                .append("<form method=\"post\" action=\"/app/set-password\" class=\"form\" novalidate>\n");
        if (csrf != null) {
            main.append(csrf.field()).append('\n');
        }
        main.append("<input type=\"hidden\" name=\"token\" value=\"").append(e(token)).append("\">\n");
        field(main, "email", "E-mail address (required)", "email", email, true,
                "Used to sign in. It is stored only as a one-way hash.", errors);
        field(main, "password", "New password (required)", "password", "", true,
                "At least 12 characters and at most 72 bytes; not a common password and not your e-mail address.",
                errors);
        field(main, "confirm", "Confirm new password (required)", "password", "", true,
                "Type the new password again.", errors);
        main.append("<button type=\"submit\">Set password</button>\n")
                .append("</form>\n");
        return layout("Set your password", null, main.toString());
    }

    /** The one generic page for an unknown, malformed, used or expired set-password link. */
    public static String invalidLink() {
        String main = "<h1>Link invalid or expired</h1>\n"
                + "<p role=\"alert\">" + e(INVALID_LINK) + "</p>\n"
                + "<p>Ask your operator for a new link.</p>\n"
                + "<p><a href=\"/app/login\">Go to sign in</a></p>\n";
        return layout("Link invalid or expired", null, main);
    }
}
