package com.acme.shortener.service;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Link;
import com.acme.shortener.error.AliasReservedException;
import com.acme.shortener.error.AliasTakenException;
import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.repository.LinkRepository;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Creates, reads and soft-deletes links. Races on codes are resolved by the unique constraint, never by
 * check-then-act. Reads and deletes are filtered by the caller's key id, so other owners get 404.
 */
@Service
public class LinkService {

    static final int MAX_GENERATION_ATTEMPTS = 5;

    /**
     * Aliases reserved regardless of {@code shortener.reserved-aliases}, because the service's own pages
     * live under these paths ({@code /app/**}).
     */
    public static final Set<String> ALWAYS_RESERVED_ALIASES = Set.of("app");

    private static final Logger log = LoggerFactory.getLogger(LinkService.class);

    private final LinkRepository repository;
    private final CodeGenerator codeGenerator;
    private final RedirectCache redirectCache;
    private final Set<String> reservedAliases;

    public LinkService(LinkRepository repository, CodeGenerator codeGenerator, RedirectCache redirectCache,
            ShortenerProperties properties) {
        this.repository = repository;
        this.codeGenerator = codeGenerator;
        this.redirectCache = redirectCache;
        this.reservedAliases = Stream.concat(properties.reservedAliases().stream(), ALWAYS_RESERVED_ALIASES.stream())
                .map(alias -> alias.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Creates a link owned by {@code ownerKeyId}. Without an alias a code is generated, retrying on
     * collisions up to {@value #MAX_GENERATION_ATTEMPTS} attempts in total.
     *
     * @throws AliasReservedException when the alias is a reserved path
     * @throws AliasTakenException when the alias is used by any link, including deleted or expired ones
     */
    public Link create(long ownerKeyId, String targetUrl, String alias, Instant expiresAt) {
        if (alias != null) {
            return createWithAlias(ownerKeyId, targetUrl, alias, expiresAt);
        }
        DuplicateKeyException lastCollision = null;
        for (int attempt = 1; attempt <= MAX_GENERATION_ATTEMPTS; attempt++) {
            String code = codeGenerator.generate();
            if (isReserved(code)) {
                continue;
            }
            try {
                Link link = repository.insert(code, targetUrl, ownerKeyId, false, expiresAt);
                log.info("Created link id={} for key id={}", link.id(), ownerKeyId);
                return link;
            } catch (DuplicateKeyException ex) {
                lastCollision = ex;
                log.warn("Generated code collided, retrying (attempt {})", attempt);
            }
        }
        log.error("Code generation failed after {} attempts", MAX_GENERATION_ATTEMPTS);
        if (lastCollision != null) {
            throw lastCollision;
        }
        throw new IllegalStateException("No usable code generated after " + MAX_GENERATION_ATTEMPTS + " attempts");
    }

    private Link createWithAlias(long ownerKeyId, String targetUrl, String alias, Instant expiresAt) {
        if (isReserved(alias)) {
            throw new AliasReservedException(alias);
        }
        try {
            Link link = repository.insert(alias, targetUrl, ownerKeyId, true, expiresAt);
            log.info("Created link id={} with custom alias for key id={}", link.id(), ownerKeyId);
            return link;
        } catch (DuplicateKeyException ex) {
            throw new AliasTakenException(alias);
        }
    }

    /** The caller's non-deleted link with its total click count. */
    public LinkDetails get(String code, long ownerKeyId) {
        Link link = repository.findOwnedByCode(code, ownerKeyId).orElseThrow(LinkNotFoundException::new);
        return new LinkDetails(link, repository.totalClicks(link.id()));
    }

    /**
     * Soft-deletes the caller's link, then evicts its redirect cache entry; unknown, deleted or foreign
     * links give LinkNotFound and leave the cache untouched.
     */
    public void delete(String code, long ownerKeyId) {
        if (!repository.softDelete(code, ownerKeyId)) {
            throw new LinkNotFoundException();
        }
        redirectCache.evict(code);
        log.info("Deleted link for key id={}", ownerKeyId);
    }

    boolean isReserved(String code) {
        return reservedAliases.contains(code.toLowerCase(Locale.ROOT));
    }

    /** A link together with its aggregated click count. */
    public record LinkDetails(Link link, long totalClicks) {
    }
}
