package com.acme.shortener.security;

import com.acme.shortener.domain.Role;
import java.security.Principal;

/** The authenticated caller: the API key id, its owner and its role. Carries no key material. */
public record ApiKeyPrincipal(long id, String owner, Role role) implements Principal {

    /** The key id, so that authentication names in logs never contain the owner or the key. */
    @Override
    public String getName() {
        return String.valueOf(id);
    }
}
