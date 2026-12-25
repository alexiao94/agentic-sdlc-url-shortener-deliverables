package com.acme.shortener.web;

import static com.acme.shortener.web.HtmlEscaper.e;

import java.util.Map;

/**
 * The form-field helper shared by the form pages: label, hint, an error with {@code role="alert"} and
 * {@code aria-describedby} linking the input to both.
 */
final class FormFields {

    private FormFields() {
    }

    static void field(StringBuilder html, String name, String label, String type, String value,
            boolean required, String hint, Map<String, String> errors) {
        String error = errors.get(name);
        String hintId = name + "-hint";
        String errorId = name + "-error";
        html.append("<div class=\"field\">\n")
                .append("<label for=\"").append(e(name)).append("\">").append(e(label)).append("</label>\n")
                .append("<p id=\"").append(e(hintId)).append("\" class=\"hint\">").append(e(hint)).append("</p>\n");
        if (error != null) {
            html.append("<p id=\"").append(e(errorId)).append("\" class=\"error\" role=\"alert\">")
                    .append(e(error)).append("</p>\n");
        }
        html.append("<input id=\"").append(e(name)).append("\" name=\"").append(e(name))
                .append("\" type=\"").append(e(type)).append("\" value=\"").append(e(value)).append('"');
        if (required) {
            html.append(" required");
        }
        if ("password".equals(type)) {
            html.append(" autocomplete=\"new-password\" spellcheck=\"false\"");
        } else if (!"datetime-local".equals(type)) {
            html.append(" autocomplete=\"off\" spellcheck=\"false\"");
        }
        html.append(" aria-describedby=\"").append(e(hintId));
        if (error != null) {
            html.append(' ').append(e(errorId)).append("\" aria-invalid=\"true\"");
        } else {
            html.append('"');
        }
        html.append(">\n</div>\n");
    }
}
