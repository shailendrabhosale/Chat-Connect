package dev.chatconnect.auth.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import org.junit.jupiter.api.Test;

/** Junk never reaches the DB: only a 43-char base64url encoding of exactly 32 bytes hashes. */
class RefreshTokensTest {

    @Test
    void wellFormedTokenHashesTo32Bytes() {
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

        assertThat(token).hasSize(43);
        assertThat(RefreshTokens.hash(token)).hasValueSatisfying(h -> assertThat(h).hasSize(32));
    }

    @Test
    void malformedTokensAreRejectedWithoutALookup() {
        assertThat(RefreshTokens.hash(null)).isEmpty();
        assertThat(RefreshTokens.hash("")).isEmpty();
        assertThat(RefreshTokens.hash("x".repeat(42))).isEmpty();
        assertThat(RefreshTokens.hash("!".repeat(43))).isEmpty(); // not base64url
        assertThat(RefreshTokens.hash("+".repeat(43))).isEmpty(); // base64, not base64url
    }
}
