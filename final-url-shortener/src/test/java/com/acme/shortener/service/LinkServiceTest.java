package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Link;
import com.acme.shortener.error.AliasReservedException;
import com.acme.shortener.error.AliasTakenException;
import com.acme.shortener.error.LinkNotFoundException;
import com.acme.shortener.repository.LinkRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DuplicateKeyException;

/** REQ-1, REQ-2, REQ-4, REQ-5: link service logic against a mocked repository. */
class LinkServiceTest {

    private static final long OWNER = 42L;
    private static final String TARGET = "https://example.com/a";

    private LinkRepository repository;
    private CodeGenerator codeGenerator;
    private RedirectCache redirectCache;
    private LinkService service;

    @BeforeEach
    void setUp() {
        repository = mock(LinkRepository.class);
        codeGenerator = mock(CodeGenerator.class);
        redirectCache = mock(RedirectCache.class);
        ShortenerProperties properties = new ShortenerProperties("http://localhost", "secret", "pepper", null,
                new ShortenerProperties.RateLimit(60, 600, 300),
                new ShortenerProperties.Analytics(100_000, 1_000_000, 500), Duration.ofMinutes(10),
                List.of("api", "healthz", "readyz", "actuator", "v3", "swagger-ui"),
                new ShortenerProperties.Geoip(null));
        service = new LinkService(repository, codeGenerator, redirectCache, properties);
    }

    private static Link link(String code, long owner, boolean custom, Instant expiresAt) {
        return new Link(1L, code, TARGET, owner, custom, expiresAt, Instant.now(), null);
    }

    @Test
    void createPassesCallerOwnerIdAndGeneratedCodeToInsert() {
        Instant expiresAt = Instant.parse("2030-01-01T00:00:00Z");
        when(codeGenerator.generate()).thenReturn("aB3dE5f");
        when(repository.insert("aB3dE5f", TARGET, OWNER, false, expiresAt))
                .thenReturn(link("aB3dE5f", OWNER, false, expiresAt));

        Link created = service.create(OWNER, TARGET, null, expiresAt);

        assertThat(created.code()).isEqualTo("aB3dE5f");
        assertThat(created.ownerKeyId()).isEqualTo(OWNER);
        verify(repository).insert("aB3dE5f", TARGET, OWNER, false, expiresAt);
    }

    @Test
    void createRetriesWithNewCodeOnCollision() {
        when(codeGenerator.generate()).thenReturn("Collide", "Unique1");
        when(repository.insert(eq("Collide"), anyString(), anyLong(), anyBoolean(), any()))
                .thenThrow(new DuplicateKeyException("uq_links_code"));
        when(repository.insert(eq("Unique1"), anyString(), anyLong(), anyBoolean(), any()))
                .thenReturn(link("Unique1", OWNER, false, null));

        Link created = service.create(OWNER, TARGET, null, null);

        assertThat(created.code()).isEqualTo("Unique1");
        verify(codeGenerator, times(2)).generate();
        verify(repository).insert("Unique1", TARGET, OWNER, false, null);
    }

    @Test
    void createGivesUpAfterFiveCollisions() {
        when(codeGenerator.generate()).thenReturn("Collide");
        when(repository.insert(anyString(), anyString(), anyLong(), anyBoolean(), any()))
                .thenThrow(new DuplicateKeyException("uq_links_code"));

        assertThatThrownBy(() -> service.create(OWNER, TARGET, null, null))
                .isInstanceOf(DuplicateKeyException.class);
        verify(repository, times(LinkService.MAX_GENERATION_ATTEMPTS))
                .insert(anyString(), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void createSkipsGeneratedCodeThatIsReserved() {
        when(codeGenerator.generate()).thenReturn("healthz", "Fine123");
        when(repository.insert(eq("Fine123"), anyString(), anyLong(), anyBoolean(), any()))
                .thenReturn(link("Fine123", OWNER, false, null));

        assertThat(service.create(OWNER, TARGET, null, null).code()).isEqualTo("Fine123");
        verify(repository, never()).insert(eq("healthz"), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void createWithAliasInsertsAliasAsCustomCode() {
        when(repository.insert("my-promo", TARGET, OWNER, true, null))
                .thenReturn(link("my-promo", OWNER, true, null));

        assertThat(service.create(OWNER, TARGET, "my-promo", null).code()).isEqualTo("my-promo");
        verify(codeGenerator, never()).generate();
    }

    @Test
    void aliasCollisionMapsToAliasTaken() {
        when(repository.insert(eq("my-promo"), anyString(), anyLong(), eq(true), isNull()))
                .thenThrow(new DuplicateKeyException("uq_links_code"));

        assertThatThrownBy(() -> service.create(OWNER, TARGET, "my-promo", null))
                .isInstanceOf(AliasTakenException.class)
                .satisfies(ex -> assertThat(((AliasTakenException) ex).getStatus().value()).isEqualTo(409));
        verify(repository, times(1)).insert(anyString(), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void reservedAliasIsRejectedCaseInsensitivelyWithoutInsert() {
        for (String alias : List.of("api", "healthz", "readyz", "Actuator", "swagger-ui")) {
            assertThatThrownBy(() -> service.create(OWNER, TARGET, alias, null))
                    .isInstanceOf(AliasReservedException.class)
                    .satisfies(ex -> assertThat(((AliasReservedException) ex).getStatus().value()).isEqualTo(400));
        }
        verify(repository, never()).insert(anyString(), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void appAliasIsAlwaysReservedCaseInsensitively() {
        // The configured list in setUp() does not contain 'app': it is reserved regardless.
        for (String alias : List.of("app", "APP", "App")) {
            assertThatThrownBy(() -> service.create(OWNER, TARGET, alias, null))
                    .isInstanceOf(AliasReservedException.class)
                    .satisfies(ex -> assertThat(((AliasReservedException) ex).getStatus().value()).isEqualTo(400));
        }
        verify(repository, never()).insert(anyString(), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void createSkipsGeneratedCodeApp() {
        when(codeGenerator.generate()).thenReturn("app", "Fine123");
        when(repository.insert(eq("Fine123"), anyString(), anyLong(), anyBoolean(), any()))
                .thenReturn(link("Fine123", OWNER, false, null));

        assertThat(service.create(OWNER, TARGET, null, null).code()).isEqualTo("Fine123");
        verify(repository, never()).insert(eq("app"), anyString(), anyLong(), anyBoolean(), any());
    }

    @Test
    void getFiltersByOwnerAndReturnsTotalClicks() {
        Link owned = link("aB3dE5f", OWNER, false, null);
        when(repository.findOwnedByCode("aB3dE5f", OWNER)).thenReturn(Optional.of(owned));
        when(repository.totalClicks(owned.id())).thenReturn(7L);

        LinkService.LinkDetails details = service.get("aB3dE5f", OWNER);

        assertThat(details.link()).isEqualTo(owned);
        assertThat(details.totalClicks()).isEqualTo(7L);
    }

    @Test
    void getOfForeignOrUnknownLinkThrowsLinkNotFound() {
        when(repository.findOwnedByCode("aB3dE5f", 7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get("aB3dE5f", 7L)).isInstanceOf(LinkNotFoundException.class);
    }

    @Test
    void deleteFiltersByOwner() {
        when(repository.softDelete("aB3dE5f", OWNER)).thenReturn(true);

        service.delete("aB3dE5f", OWNER);

        verify(repository).softDelete("aB3dE5f", OWNER);
    }

    @Test
    void deleteEvictsRedirectCacheAfterSoftDelete() {
        when(repository.softDelete("aB3dE5f", OWNER)).thenReturn(true);

        service.delete("aB3dE5f", OWNER);

        InOrder order = inOrder(repository, redirectCache);
        order.verify(repository).softDelete("aB3dE5f", OWNER);
        order.verify(redirectCache).evict("aB3dE5f");
    }

    @Test
    void deleteOfForeignOrUnknownLinkThrowsLinkNotFound() {
        when(repository.softDelete("aB3dE5f", 7L)).thenReturn(false);

        assertThatThrownBy(() -> service.delete("aB3dE5f", 7L)).isInstanceOf(LinkNotFoundException.class);
        verify(redirectCache, never()).evict(anyString());
    }
}
