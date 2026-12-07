package dev.chatconnect.auth.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.chatconnect.auth.TestSigningKeys;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Fail-fast rules for the mounted key (ADR-005). */
class SigningKeyTest {

    @Test
    void loadsAnRsaKeyWithAStableThumbprintKid() {
        Path file = TestSigningKeys.write(TestSigningKeys.generate("RSA", 2048));

        SigningKey first = SigningKey.load(file);
        SigningKey second = SigningKey.load(file);

        assertThat(first.keyId()).isNotBlank().isEqualTo(second.keyId());
        assertThat(first.rsaKey().isPrivate()).isTrue();
    }

    @Test
    void publicJwkSetHasNoPrivateMembers() {
        SigningKey key = SigningKey.load(TestSigningKeys.shared());

        @SuppressWarnings("unchecked")
        Map<String, Object> jwk = ((java.util.List<Map<String, Object>>) key.publicJwkSet().toJSONObject().get("keys")).get(0);
        assertThat(jwk).containsKeys("kty", "n", "e", "kid", "use", "alg").doesNotContainKeys("d", "p", "q", "dp", "dq", "qi");
        assertThat(jwk).containsEntry("kty", "RSA").containsEntry("use", "sig").containsEntry("alg", "RS256");
    }

    @Test
    void missingFileFailsStartup() {
        assertThatThrownBy(() -> SigningKey.load(Path.of("/nonexistent/jwt.pem")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("cannot read");
    }

    @Test
    void pkcs1PemIsRejectedWithAHint() {
        Path file = TestSigningKeys.writeRaw("-----BEGIN RSA PRIVATE KEY-----\nMIIB\n-----END RSA PRIVATE KEY-----\n");

        assertThatThrownBy(() -> SigningKey.load(file)).isInstanceOf(IllegalStateException.class).hasMessageContaining("PKCS#8");
    }

    @Test
    void keysUnder2048BitsAreRejected() {
        Path file = TestSigningKeys.write(TestSigningKeys.generate("RSA", 1024));

        assertThatThrownBy(() -> SigningKey.load(file)).isInstanceOf(IllegalStateException.class).hasMessageContaining("2048");
    }

    @Test
    void nonRsaKeysAreRejected() {
        Path file = TestSigningKeys.write(TestSigningKeys.generate("EC", 256));

        assertThatThrownBy(() -> SigningKey.load(file)).isInstanceOf(IllegalStateException.class);
    }
}
