package dev.chatconnect.auth.session;

import dev.chatconnect.auth.support.UuidV7;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opaque, single-use, rotating refresh tokens (ADR-006). The token is 256 random bits (43 chars
 * base64url); the DB stores only SHA-256 of it, so a DB leak yields no usable tokens. Single use
 * is enforced by one atomic UPDATE (the row lock serialises concurrent refreshes of the same token,
 * and the loser re-checks {@code used_at IS NULL} and matches nothing). Expiry uses the DB clock.
 */
@Service
public class RefreshTokens {

    public record Rotation(UUID userId, String token) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_BYTES = 32;

    private final JdbcClient jdbc;
    private final RefreshProperties properties;

    public RefreshTokens(JdbcClient jdbc, RefreshProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** A new family (= login session) with its first token. */
    @Transactional
    public String issue(UUID userId) {
        return insert(userId, UuidV7.generate());
    }

    /** Consumes the token and returns its successor in the same family, or 401. */
    @Transactional
    public Rotation rotate(String token) {
        byte[] hash = hash(token).orElseThrow(InvalidRefreshTokenException::new);
        record Consumed(UUID userId, UUID familyId) {
        }
        Consumed consumed = jdbc.sql("""
                        UPDATE refresh_tokens SET used_at = now()
                         WHERE token_hash = :hash AND used_at IS NULL AND revoked_at IS NULL AND expires_at > now()
                        RETURNING user_id, family_id""")
                .param("hash", hash)
                .query(Consumed.class)
                .optional()
                .orElseThrow(InvalidRefreshTokenException::new);
        return new Rotation(consumed.userId(), insert(consumed.userId(), consumed.familyId()));
    }

    /** Logout: revokes the token's whole family. Idempotent; unknown tokens are a no-op. */
    @Transactional
    public void revokeFamily(String token) {
        hash(token).ifPresent(hash -> jdbc.sql("""
                        UPDATE refresh_tokens SET revoked_at = now()
                         WHERE revoked_at IS NULL
                           AND family_id = (SELECT family_id FROM refresh_tokens WHERE token_hash = :hash)""")
                .param("hash", hash)
                .update());
    }

    private String insert(UUID userId, UUID familyId) {
        byte[] raw = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(raw);
        jdbc.sql("""
                        INSERT INTO refresh_tokens (id, user_id, family_id, token_hash, expires_at)
                        VALUES (:id, :user, :family, :hash, now() + :ttlSeconds * interval '1 second')""")
                .param("id", UuidV7.generate())
                .param("user", userId)
                .param("family", familyId)
                .param("hash", sha256(raw))
                .param("ttlSeconds", properties.ttl().toSeconds())
                .update();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /** Empty for anything that isn't a well-formed 256-bit token (no DB round trip for junk). */
    static Optional<byte[]> hash(String token) {
        if (token == null || token.length() != 43) {
            return Optional.empty();
        }
        try {
            byte[] raw = Base64.getUrlDecoder().decode(token.getBytes(StandardCharsets.US_ASCII));
            return raw.length == TOKEN_BYTES ? Optional.of(sha256(raw)) : Optional.empty();
        } catch (IllegalArgumentException notBase64Url) {
            return Optional.empty();
        }
    }

    private static byte[] sha256(byte[] raw) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(raw);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
