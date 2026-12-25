package com.acme.shortener.web;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The self-registration form ({@code POST /app/register}): e-mail and password. The e-mail is trimmed and
 * normalised (lower-case) by the service before it is hashed; the password is checked by the password
 * policy. {@link #toString()} redacts both values, so a logged form never leaks them.
 */
public record RegistrationForm(
        @NotBlank @Email @Size(max = 254) String email,
        String password) {

    public RegistrationForm {
        if (email != null) {
            email = email.trim();
        }
    }

    @Override
    public String toString() {
        return "RegistrationForm[email=***, password=***]";
    }
}
