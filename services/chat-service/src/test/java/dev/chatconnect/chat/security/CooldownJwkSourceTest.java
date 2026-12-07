package dev.chatconnect.chat.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CooldownJwkSourceTest {

    static final class ManualClock extends Clock {
        Instant now = Instant.parse("2026-12-07T12:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final RSAKey KEY_A = TestJwks.generate("kid-a");
    private static final RSAKey KEY_B = TestJwks.generate("kid-b");

    private final ManualClock clock = new ManualClock();
    private final AtomicInteger fetches = new AtomicInteger();
    private final AtomicReference<JWKSet> published = new AtomicReference<>(new JWKSet(KEY_A.toPublicJWK()));
    private final AtomicReference<Boolean> authDown = new AtomicReference<>(false);
    private final CooldownJwkSource source = new CooldownJwkSource(() -> {
        fetches.incrementAndGet();
        if (authDown.get()) {
            throw new IOException("connection refused");
        }
        return published.get();
    }, clock, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofHours(1));

    private List<JWK> lookup(String kid) throws KeySourceException {
        return source.get(new JWKSelector(new JWKMatcher.Builder().keyID(kid).build()), null);
    }

    @Test
    void knownKidIsServedFromCache() throws Exception {
        assertThat(lookup("kid-a")).hasSize(1);
        assertThat(lookup("kid-a")).hasSize(1);

        assertThat(fetches).hasValue(1);
    }

    @Test
    void unknownKidFloodCostsAtMostOneFetchPerCooldown() throws Exception {
        lookup("kid-a");
        clock.advance(Duration.ofSeconds(31));

        for (int i = 0; i < 100; i++) {
            assertThat(lookup("random-" + i)).isEmpty(); // → 401, not 503
        }

        assertThat(fetches).as("1 warm-up + 1 for the whole flood").hasValue(2);
    }

    @Test
    void rotatedKeyIsPickedUpOnceTheCooldownAllows() throws Exception {
        lookup("kid-a");
        published.set(new JWKSet(List.of(KEY_A.toPublicJWK(), KEY_B.toPublicJWK())));

        assertThat(lookup("kid-b")).as("within cooldown of the warm-up fetch").isEmpty();
        clock.advance(Duration.ofSeconds(30));
        assertThat(lookup("kid-b")).hasSize(1);
    }

    @Test
    void cacheRefreshesAfterTtl() throws Exception {
        lookup("kid-a");
        clock.advance(Duration.ofMinutes(6));

        lookup("kid-a");

        assertThat(fetches).hasValue(2);
    }

    @Test
    void authOutageServesTheStaleSetAndIsNotRetriedPerRequest() throws Exception {
        lookup("kid-a");
        authDown.set(true);
        clock.advance(Duration.ofMinutes(10)); // past TTL

        for (int i = 0; i < 20; i++) {
            assertThat(lookup("kid-a")).as("known kid keeps working").hasSize(1);
        }

        assertThat(fetches).as("1 warm-up + 1 failed attempt").hasValue(2);
    }

    @Test
    void staleSetExpiresAfterMaxStale() throws Exception {
        lookup("kid-a");
        authDown.set(true);
        clock.advance(Duration.ofHours(2));

        assertThatThrownBy(() -> lookup("kid-a")).isInstanceOf(KeySourceException.class);
    }

    @Test
    void outageWithNoCacheIsAnErrorNotAMissingKey() {
        authDown.set(true);

        assertThatThrownBy(() -> lookup("kid-a")).as("→ 503, never a 401 that logs users out")
                .isInstanceOf(KeySourceException.class);
    }
}
