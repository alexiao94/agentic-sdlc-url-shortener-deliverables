package com.acme.shortener.service;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import com.acme.shortener.error.ShortenerException;
import com.acme.shortener.repository.BlockedDomainRepository;
import com.acme.shortener.repository.BlockedDomainRepository.BlockedDomain;
import org.springframework.stereotype.Service;

/**
 * Operator-managed denylist of destination domains (FEAT-82). A blocked
 * domain also blocks all its subdomains. The set is held in memory so the
 * redirect path pays a hash lookup, not a query; it is loaded at start-up and
 * updated on every change. Multi-instance deployments need a refresh
 * mechanism (recorded as a risk).
 */
@Service
public class BlockedDomainService {

    private static final Pattern DOMAIN = Pattern.compile("^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");

    private final BlockedDomainRepository repository;
    private final Clock clock;
    private final Set<String> blocked = ConcurrentHashMap.newKeySet();

    public BlockedDomainService(BlockedDomainRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
        repository.findAll().forEach(d -> blocked.add(d.domain()));
    }

    public BlockedDomain block(String domain, String reason) {
        String d = normalise(domain);
        BlockedDomain saved = repository.upsert(d, reason, clock.instant());
        blocked.add(d);
        return saved;
    }

    public void unblock(String domain) {
        String d = normalise(domain);
        if (!repository.delete(d)) {
            throw new ShortenerException.NotFound(d);
        }
        blocked.remove(d);
    }

    public List<BlockedDomain> list() {
        return repository.findAll();
    }

    /** True when the URL's host, or any parent domain of it, is on the denylist. */
    public boolean isBlockedUrl(String url) {
        String host = URI.create(url).getHost();
        if (host == null || blocked.isEmpty()) {
            return false;
        }
        for (String h = host.toLowerCase(Locale.ROOT); h.contains("."); h = h.substring(h.indexOf('.') + 1)) {
            if (blocked.contains(h)) {
                return true;
            }
        }
        return false;
    }

    static String normalise(String domain) {
        String d = domain == null ? "" : domain.strip().toLowerCase(Locale.ROOT);
        if (d.endsWith(".")) {
            d = d.substring(0, d.length() - 1);
        }
        if (!DOMAIN.matcher(d).matches()) {
            throw new ShortenerException.InvalidUrl("'" + domain + "' is not a valid domain name");
        }
        return d;
    }
}
