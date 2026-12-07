package dev.chatconnect.gateway.security;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * JWKS with a refetch budget (ADR-027 amendment, REVIEW P2). Spring's stock sources refetch on
 * every unknown {@code kid}, so anyone can make a verifier hammer auth-service with random kids.
 * <ul>
 *   <li>Known kids are served from the cached set (refreshed after {@code ttl}).</li>
 *   <li>An unknown kid triggers at most one fetch per {@code cooldown}; in between it is simply
 *       "no matching key" → 401, with no network call.</li>
 *   <li>Every refresh attempt is cooled down while a cache exists, so a down auth-service isn't
 *       retried per request. A failed fetch serves the stale set for up to {@code maxStale}
 *       (stale-if-error: known kids keep working through an auth blip).</li>
 *   <li>No usable set → {@link KeySourceException} → 503 auth-unavailable, never 401 (an auth
 *       outage must not look like bad tokens and log users out).</li>
 * </ul>
 */
public final class CooldownJwkSource implements JWKSource<SecurityContext> {

    @FunctionalInterface
    public interface Fetcher {
        JWKSet fetch() throws Exception;
    }

    static final int MAX_JWKS_BYTES = 50 * 1024;

    private final Fetcher fetcher;
    private final Clock clock;
    private final Duration ttl;
    private final Duration cooldown;
    private final Duration maxStale;

    private volatile JWKSet cached;
    private volatile Instant fetchedAt = Instant.MIN;
    private volatile Instant lastAttempt = Instant.MIN;

    public CooldownJwkSource(Fetcher fetcher, Clock clock, Duration ttl, Duration cooldown, Duration maxStale) {
        this.fetcher = fetcher;
        this.clock = clock;
        this.ttl = ttl;
        this.cooldown = cooldown;
        this.maxStale = maxStale;
    }

    /** HTTP JWKS with bounded connect/read time and size (I14). */
    public static CooldownJwkSource remote(String jwksUri, Duration connectTimeout, Duration readTimeout,
            Duration ttl, Duration cooldown, Duration maxStale) {
        DefaultResourceRetriever retriever =
                new DefaultResourceRetriever((int) connectTimeout.toMillis(), (int) readTimeout.toMillis(), MAX_JWKS_BYTES);
        URL url;
        try {
            url = URI.create(jwksUri).toURL();
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("invalid JWKS URI " + jwksUri, e);
        }
        return new CooldownJwkSource(() -> JWKSet.parse(retriever.retrieveResource(url).getContent()),
                Clock.systemUTC(), ttl, cooldown, maxStale);
    }

    @Override
    public List<JWK> get(JWKSelector selector, SecurityContext context) throws KeySourceException {
        JWKSet set = cached;
        if (set == null || clock.instant().isAfter(fetchedAt.plus(ttl))) {
            set = refresh(false);
        }
        List<JWK> keys = selector.select(set);
        if (keys.isEmpty()) {
            keys = selector.select(refresh(true)); // returns the cached set while cooling down
        }
        return keys;
    }

    private synchronized JWKSet refresh(boolean unknownKid) throws KeySourceException {
        Instant now = clock.instant();
        if (cached != null && now.isBefore(lastAttempt.plus(cooldown))) {
            return cached; // at most one attempt per cooldown while we have something to serve
        }
        if (!unknownKid && cached != null && !now.isAfter(fetchedAt.plus(ttl))) {
            return cached; // another thread refreshed meanwhile
        }
        lastAttempt = now;
        try {
            JWKSet fresh = fetcher.fetch();
            cached = fresh;
            fetchedAt = now;
            return fresh;
        } catch (Exception e) {
            if (cached != null && !now.isAfter(fetchedAt.plus(maxStale))) {
                return cached; // stale-if-error
            }
            throw new KeySourceException("JWKS unavailable", e);
        }
    }
}
