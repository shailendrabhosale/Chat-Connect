package dev.chatconnect.auth.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.chatconnect.auth.TestcontainersConfiguration;
import dev.chatconnect.auth.support.UuidV7;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** P2.C1/C2: V1+V2 applied by Flyway; the users invariants hold in the schema itself; DEBT-6 timeout. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(TestcontainersConfiguration.class)
class UsersSchemaIT {

    private static final String HASH = "{bcrypt}$2a$12$not-checked-by-these-tests";

    @Autowired
    JdbcClient jdbc;

    @Autowired
    UserRepository users;

    @Test
    void flywayAppliedV1ToV4() {
        assertThat(jdbc.sql("SELECT version || ':' || success FROM flyway_schema_history WHERE version IN ('1', '2', '3', '4') ORDER BY installed_rank")
                .query(String.class).list()).containsExactly("1:true", "2:true", "3:true", "4:true");
    }

    @Test
    void newUsersAreUserAndUnknownRolesAreRejected() {
        UserRepository.User user = users.create("frank.roles@example.com", HASH);
        assertThat(user.roles()).containsExactly("USER");

        assertThatThrownBy(() -> jdbc.sql("UPDATE users SET roles = '{USER,ROOT}' WHERE id = :id").param("id", user.id()).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_roles_known");
    }

    @Test
    void schemaRejectsPasswordHashWithoutEncoderId() {
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO users (id, email, password_hash) VALUES (:id, :email, :hash)")
                        .param("id", UuidV7.generate()).param("email", "erin.hash@example.com").param("hash", "$2a$12$plain").update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_password_hash_format");
    }

    @Test
    void createStoresUuidV7AndLowercasedEmail() {
        UserRepository.User user = users.create("  Alice.Create@Example.COM ", HASH);

        assertThat(user.id().version()).isEqualTo(7);
        assertThat(user.email()).isEqualTo("alice.create@example.com");
        assertThat(user.createdAt()).isNotNull();
        assertThat(users.findByEmail("ALICE.CREATE@example.com")).contains(user);
    }

    @Test
    void emailIsUniqueIgnoringCase() {
        users.create("bob.unique@example.com", HASH);

        assertThatThrownBy(() -> users.create("BOB.Unique@Example.com", HASH)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void schemaRejectsUppercaseEmailEvenWithoutTheRepository() {
        assertThatThrownBy(() -> insertRaw(UuidV7.generate(), "Carol@Example.com"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_email_lowercase");
    }

    @Test
    void schemaRejectsNonV7Ids() {
        assertThatThrownBy(() -> insertRaw(UUID.randomUUID(), "dave.v4@example.com")) // version 4
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_id_uuidv7");
    }

    @Test
    void statementsAreCutAtThreeSeconds() {
        assertThat(jdbc.sql("SHOW statement_timeout").query(String.class).single()).isEqualTo("3s");

        long start = System.nanoTime();
        assertThatThrownBy(() -> jdbc.sql("SELECT pg_sleep(10)").query(String.class).single())
                .isInstanceOf(QueryTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(2900), Duration.ofMillis(4000));
    }

    private void insertRaw(UUID id, String email) {
        jdbc.sql("INSERT INTO users (id, email, password_hash) VALUES (:id, :email, :hash)")
                .param("id", id).param("email", email).param("hash", HASH).update();
    }
}
