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

/** P2.C1 AT: V1 applied by Flyway; the users invariants hold in the schema itself; DEBT-6 timeout. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(TestcontainersConfiguration.class)
class UsersSchemaIT {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    UserRepository users;

    @Test
    void flywayAppliedV1() {
        String result = jdbc.sql("SELECT version || ':' || success FROM flyway_schema_history WHERE version = '1'")
                .query(String.class).single();

        assertThat(result).isEqualTo("1:true");
    }

    @Test
    void createStoresUuidV7AndLowercasedEmail() {
        UserRepository.User user = users.create("  Alice.Create@Example.COM ");

        assertThat(user.id().version()).isEqualTo(7);
        assertThat(user.email()).isEqualTo("alice.create@example.com");
        assertThat(user.createdAt()).isNotNull();
        assertThat(users.findByEmail("ALICE.CREATE@example.com")).contains(user);
    }

    @Test
    void emailIsUniqueIgnoringCase() {
        users.create("bob.unique@example.com");

        assertThatThrownBy(() -> users.create("BOB.Unique@Example.com")).isInstanceOf(DuplicateKeyException.class);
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
        jdbc.sql("INSERT INTO users (id, email) VALUES (:id, :email)").param("id", id).param("email", email).update();
    }
}
