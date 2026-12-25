package com.acme.shortener.service;

import java.time.Clock;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Link;
import com.acme.shortener.domain.LinkStats;
import com.acme.shortener.error.ShortenerException;
import com.acme.shortener.repository.LinkRepository;
import com.acme.shortener.validation.UrlValidator;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** Business rules for links. Framework-light so it can be unit tested directly. */
@Service
public class LinkService {

    static final int MAX_CODE_ATTEMPTS = 5;

    private final LinkRepository repository;
    private final CodeGenerator codes;
    private final ShortenerProperties props;
    private final Clock clock;
    private final LruCache<String, Link> cache;

    public LinkService(LinkRepository repository, CodeGenerator codes, ShortenerProperties props, Clock clock) {
        this.repository = repository;
        this.codes = codes;
        this.props = props;
        this.clock = clock;
        this.cache = new LruCache<>(props.cacheSize());
    }

    public String shortUrl(String code) {
        return props.baseUrlNormalized() + "/" + code;
    }

    public Link create(String url, String customAlias) {
        String clean = UrlValidator.validateUrl(url, props.maxUrlLength(), props.ownHost(), props.blockPrivateHosts());
        var now = clock.instant();
        if (customAlias != null) {
            String alias = UrlValidator.validateAlias(customAlias);
            try {
                return repository.insert(alias, clean, now);
            } catch (DuplicateKeyException e) {
                throw new ShortenerException.AliasTaken(alias);
            }
        }
        for (int attempt = 0; attempt < MAX_CODE_ATTEMPTS; attempt++) {
            try {
                return repository.insert(codes.next(props.codeLength()), clean, now);
            } catch (DuplicateKeyException collision) {
                // retry with a fresh random code
            }
        }
        throw new ShortenerException.CodeSpaceExhausted();
    }

    public Link get(String code) {
        return repository.find(code).orElseThrow(() -> new ShortenerException.NotFound(code));
    }

    /** Redirect hot path: cached lookup that only returns active links. */
    public Link resolve(String code) {
        Link link = cache.get(code).orElse(null);
        if (link == null) {
            link = repository.find(code).orElse(null);
            if (link != null) {
                cache.put(code, link);
            }
        }
        if (link == null || link.disabled()) {
            throw new ShortenerException.NotFound(code);
        }
        return link;
    }

    public void delete(String code) {
        if (!repository.disable(code)) {
            throw new ShortenerException.NotFound(code);
        }
    }

    public LinkStats stats(String code) {
        get(code);
        return repository.stats(code);
    }
}
