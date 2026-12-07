package dev.chatconnect.auth.user;

import dev.chatconnect.auth.support.UuidV7;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** users table access (ADR-025): explicit SQL via JdbcClient. The schema enforces the invariants. */
@Repository
public class UserRepository {

    public record User(UUID id, String email, OffsetDateTime createdAt) {
    }

    /** Only for credential checks; never serialized. */
    public record Credentials(UUID id, String email, String passwordHash, OffsetDateTime createdAt) {

        public User user() {
            return new User(id, email, createdAt);
        }
    }

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Throws {@link org.springframework.dao.DuplicateKeyException} if the email is taken (any case). */
    public User create(String email, String passwordHash) {
        return jdbc.sql("""
                        INSERT INTO users (id, email, password_hash) VALUES (:id, :email, :hash)
                        RETURNING id, email, created_at""")
                .param("id", UuidV7.generate())
                .param("email", normalize(email))
                .param("hash", passwordHash)
                .query(User.class)
                .single();
    }

    public Optional<User> findByEmail(String email) {
        return jdbc.sql("SELECT id, email, created_at FROM users WHERE email = :email")
                .param("email", normalize(email))
                .query(User.class)
                .optional();
    }

    public Optional<User> findById(UUID id) {
        return jdbc.sql("SELECT id, email, created_at FROM users WHERE id = :id")
                .param("id", id)
                .query(User.class)
                .optional();
    }

    public Optional<Credentials> findCredentials(String email) {
        return jdbc.sql("SELECT id, email, password_hash, created_at FROM users WHERE email = :email")
                .param("email", normalize(email))
                .query(Credentials.class)
                .optional();
    }

    public static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
