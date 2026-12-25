package com.acme.shortener.web;

import static com.acme.shortener.web.FormFields.field;
import static com.acme.shortener.web.HtmlEscaper.e;
import static com.acme.shortener.web.PageLayout.APP_NAME;
import static com.acme.shortener.web.PageLayout.layout;

import com.acme.shortener.web.PageLayout.Csrf;
import java.util.Map;

/** The homepage, sign-in and registration pages. */
public final class AuthPages {

    static final String INVALID_CREDENTIALS = "Invalid e-mail or password";

    private AuthPages() {
    }

    /** The values entered in the registration form, as typed (re-rendered escaped). Never the password. */
    public record RegisterValues(String email) {

        public static RegisterValues empty() {
            return new RegisterValues("");
        }
    }

    /**
     * The public homepage ({@code /app/}): a minimal landing page. Static content only, no user data.
     *
     * @param registrationEnabled whether to offer the link to the registration page
     * @param signedIn            whether to offer the link to the create-link page
     */
    public static String home(boolean registrationEnabled, boolean signedIn) {
        StringBuilder main = new StringBuilder(512);
        main.append("<h1>").append(e(APP_NAME)).append("</h1>\n")
                .append("<p>Create short links and see how they are used.</p>\n")
                .append("<ul class=\"home-links\">\n");
        if (signedIn) {
            main.append("<li><a id=\"create-link\" href=\"/app/links/new\">Create a short link</a></li>\n");
        }
        main.append("<li><a id=\"login-link\" href=\"/app/login\">Sign in</a></li>\n");
        if (registrationEnabled) {
            main.append("<li><a id=\"register-link\" href=\"/app/register\">Create an account</a></li>\n");
        }
        main.append("</ul>\n");
        return layout("Home", null, main.toString());
    }

    /** The sign-in form without a register link. */
    public static String login(Csrf csrf, boolean invalidCredentials) {
        return login(csrf, invalidCredentials, false);
    }

    /**
     * The sign-in form. The fields are always rendered empty: nothing submitted is echoed, so the page after
     * a failed sign-in is the same whatever the reason was.
     *
     * @param invalidCredentials  whether to show the generic 'Invalid e-mail or password' alert
     * @param registrationEnabled whether to offer the link to the self-registration page
     */
    public static String login(Csrf csrf, boolean invalidCredentials, boolean registrationEnabled) {
        StringBuilder main = new StringBuilder(1024);
        main.append("<h1>Sign in</h1>\n")
                .append("<form method=\"post\" action=\"/app/login\" class=\"form\">\n");
        if (csrf != null) {
            main.append(csrf.field()).append('\n');
        }
        main.append("<div class=\"field\">\n")
                .append("<label for=\"email\">E-mail address</label>\n")
                .append("<input id=\"email\" name=\"email\" type=\"email\" autocomplete=\"username\" ")
                .append("spellcheck=\"false\" required>\n</div>\n")
                .append("<div class=\"field\">\n")
                .append("<label for=\"password\">Password</label>\n");
        // The error sits next to the field it is about, announced and referenced by aria-describedby.
        if (invalidCredentials) {
            main.append("<p id=\"password-error\" class=\"error\" role=\"alert\">").append(e(INVALID_CREDENTIALS))
                    .append("</p>\n");
        }
        main.append("<input id=\"password\" name=\"password\" type=\"password\" autocomplete=\"current-password\" ")
                .append("spellcheck=\"false\" required");
        if (invalidCredentials) {
            main.append(" aria-invalid=\"true\" aria-describedby=\"password-error\"");
        }
        main.append(">\n</div>\n")
                .append("<button type=\"submit\">Sign in</button>\n")
                .append("</form>\n");
        if (registrationEnabled) {
            main.append("<p><a id=\"register-link\" href=\"/app/register\">Create an account</a></p>\n");
        }
        return layout("Sign in", null, main.toString());
    }

    /**
     * The registration form. Errors are rendered next to their field with {@code role="alert"} and linked by
     * {@code aria-describedby}; the entered e-mail is preserved, escaped, the password never.
     *
     * @param errors field name ({@code email}, {@code password}) to error message
     */
    public static String registerForm(Csrf csrf, RegisterValues values, Map<String, String> errors) {
        StringBuilder main = new StringBuilder(2048);
        main.append("<h1>Create an account</h1>\n")
                .append("<form method=\"post\" action=\"/app/register\" class=\"form\" novalidate>\n");
        if (csrf != null) {
            main.append(csrf.field()).append('\n');
        }
        field(main, "email", "Email address (required)", "email", values.email(), true,
                "Used to sign in. It is stored only as a one-way hash.", errors);
        field(main, "password", "Password (required)", "password", "", true,
                "At least 12 characters and at most 72 bytes; not a common password and not your e-mail address.",
                errors);
        main.append("<button type=\"submit\">Register</button>\n")
                .append("</form>\n")
                .append("<p><a id=\"login-link\" href=\"/app/login\">Already have an account? Sign in</a></p>\n");
        return layout("Register", null, main.toString());
    }
}
