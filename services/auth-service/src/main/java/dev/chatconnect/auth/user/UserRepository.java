package dev.chatconnect.auth.user;

import dev.chatconnect.auth.support.UuidV7;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** users table access (ADR-025): explicit SQL via JdbcClient. The schema enforces the invariants. */
@Repository
public class UserRepository {

    public record User(UUID id, String email, List<String> roles, OffsetDateTime createdAt) {
    }

    /** Only for credential checks; never serialized. */
    public record Credentials(User user, String passwordHash) {
    }

    private static final String COLUMNS = "id, email, roles, created_at";

    private static final RowMapper<User> USER = (rs, row) -> new User(
            rs.getObject("id", UUID.class),
            rs.getString("email"),
            roles(rs.getArray("roles")),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Throws {@link org.springframework.dao.DuplicateKeyException} if the email is taken (any case). */
    public User create(String email, String passwordHash) {
        return jdbc.sql("INSERT INTO users (id, email, password_hash) VALUES (:id, :email, :hash) RETURNING " + COLUMNS)
                .param("id", UuidV7.generate())
                .param("email", normalize(email))
                .param("hash", passwordHash)
                .query(USER)
                .single();
    }

    public Optional<User> findByEmail(String email) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM users WHERE email = :email")
                .param("email", normalize(email)).query(USER).optional();
    }

    public Optional<User> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM users WHERE id = :id").param("id", id).query(USER).optional();
    }

    public Optional<Credentials> findCredentials(String email) {
        return jdbc.sql("SELECT " + COLUMNS + ", password_hash FROM users WHERE email = :email")
                .param("email", normalize(email))
                .query((rs, row) -> new Credentials(USER.mapRow(rs, row), rs.getString("password_hash")))
                .optional();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM users").query(Long.class).single();
    }

    public static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private static List<String> roles(Array array) throws SQLException {
        return List.of((String[]) array.getArray());
    }
}
