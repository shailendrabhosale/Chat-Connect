package dev.chatconnect.auth.account;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.chatconnect.auth.TestcontainersConfiguration;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * P2.C2 AT: 201 / 400 / 401 / 409 / 429. Every test is its own client (a distinct right-most
 * X-Forwarded-For from TEST-NET-3), so the IP throttle never couples tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "auth.login-throttle.max-requests-per-ip=8")
@AutoConfigureObservability(metrics = false)
@Import(TestcontainersConfiguration.class)
class AuthApiIT {

    private static final AtomicInteger NEXT_IP = new AtomicInteger(1);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PASSWORD = "correct horse battery";

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcClient jdbc;

    private String clientIp;

    record Response(int status, HttpHeaders headers, JsonNode body, String raw, long millis) {
    }

    @BeforeEach
    void newClient() {
        clientIp = "203.0.113." + NEXT_IP.getAndIncrement();
    }

    @Test
    void register201WithLocationAndBcrypt12Hash() {
        Response r = register("New.User+" + UUID.randomUUID() + "@Example.COM", PASSWORD);

        assertThat(r.status()).isEqualTo(201);
        String id = r.body().path("id").asText();
        assertThat(UUID.fromString(id).version()).isEqualTo(7);
        assertThat(r.body().path("email").asText()).startsWith("new.user+").endsWith("@example.com");
        assertThat(r.headers().getLocation()).hasToString("/api/auth/v1/users/" + id);
        assertThat(r.raw()).doesNotContain(PASSWORD).doesNotContain("password");
        assertThat(jdbc.sql("SELECT password_hash FROM users WHERE id = :id").param("id", UUID.fromString(id))
                .query(String.class).single()).startsWith("{bcrypt}$2a$12$");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "invalid email      | not-an-email           | correct horse battery                    | email",
        "blank email        | ' '                    | correct horse battery                    | email",
        "short password     | valid@example.com      | short                                    | password",
        "74 UTF-8 bytes     | valid@example.com      | éééééééééééééééééééééééééééééééééééééé | password"})
    void registerValidation400NamesTheFieldNeverTheValue(String name, String email, String password, String field) {
        Response r = register(email, password);

        assertThat(r.status()).isEqualTo(400);
        assertProblem(r, "validation-failed");
        assertThat(r.body().path("errors").findValuesAsText("field")).contains(field);
        assertThat(r.raw()).doesNotContain(password.strip());
    }

    @Test
    void malformedJson400() {
        Response r = post("/api/auth/v1/register", "{\"email\": ");

        assertThat(r.status()).isEqualTo(400);
        assertProblem(r, "bad-request");
    }

    @Test
    void duplicateEmailIgnoringCase409() {
        String email = "dup-" + UUID.randomUUID() + "@example.com";
        assertThat(register(email, PASSWORD).status()).isEqualTo(201);

        Response r = register(email.toUpperCase(), PASSWORD);

        assertThat(r.status()).isEqualTo(409);
        assertProblem(r, "email-taken");
    }

    @Test
    void login200() {
        String email = "login-" + UUID.randomUUID() + "@example.com";
        register(email, PASSWORD);

        Response r = login(email.toUpperCase(), PASSWORD);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("tokenType").asText()).isEqualTo("Bearer");
        assertThat(r.body().path("expiresIn").asLong()).isEqualTo(900);
        assertThat(r.body().path("accessToken").asText()).matches("[\\w-]+\\.[\\w-]+\\.[\\w-]+");
        assertThat(r.headers().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void unknownEmailAndWrongPasswordAreIndistinguishable401s() {
        String email = "same-" + UUID.randomUUID() + "@example.com";
        register(email, PASSWORD);

        Response wrongPassword = login(email, "not the right password");
        Response unknownEmail = login("ghost-" + UUID.randomUUID() + "@example.com", "not the right password");

        for (Response r : new Response[] {wrongPassword, unknownEmail}) {
            assertThat(r.status()).isEqualTo(401);
            assertProblem(r, "invalid-credentials");
        }
        assertThat(withoutTraceId(unknownEmail.body())).isEqualTo(withoutTraceId(wrongPassword.body()));
        // Both paths run one BCrypt(12) check, so timing doesn't reveal which emails exist.
        assertThat(unknownEmail.millis()).isGreaterThan(wrongPassword.millis() / 2);
    }

    @Test
    void fiveFailuresLockTheEmailFor15MinutesEvenWithTheRightPasswordAndFromOtherIps() {
        String email = "locked-" + UUID.randomUUID() + "@example.com";
        register(email, PASSWORD);
        for (int i = 0; i < 5; i++) {
            assertThat(login(email, "wrong password " + i).status()).isEqualTo(401);
        }

        Response r = login(email, PASSWORD);

        assertThat(r.status()).isEqualTo(429);
        assertProblem(r, "too-many-requests");
        assertThat(Long.parseLong(r.headers().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1L, 900L);
        newClient();
        assertThat(login(email, PASSWORD).status()).as("per email, not per IP").isEqualTo(429);
    }

    @Test
    void ipIsThrottledAfterItsLimitAndSpoofedLeftEntriesDoNotHelp() {
        String email = "ip-" + UUID.randomUUID() + "@example.com";
        for (int i = 0; i < 8; i++) {
            assertThat(login(email + i, PASSWORD).status()).isEqualTo(401);
        }
        String throttledIp = clientIp;

        assertThat(login(email, PASSWORD).status()).isEqualTo(429);
        // DEBT-5: a client-chosen left-most entry is ignored; the right-most (gateway-added) counts.
        clientIp = "198.51.100.99, " + throttledIp;
        assertThat(login(email, PASSWORD).status()).isEqualTo(429);
        newClient();
        assertThat(login(email, PASSWORD).status()).as("another client").isEqualTo(401);
    }

    @Test
    void problemTraceIdMatchesTheResponseHeader() {
        Response r = login("trace-" + UUID.randomUUID() + "@example.com", PASSWORD);

        assertThat(r.body().path("traceId").asText()).matches("[0-9a-f]{32}").isEqualTo(r.headers().getFirst("X-Trace-Id"));
    }

    private static JsonNode withoutTraceId(JsonNode body) {
        ObjectNode copy = body.deepCopy();
        copy.remove("traceId");
        return copy;
    }

    private void assertProblem(Response r, String slug) {
        assertThat(r.headers().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(r.body().path("type").asText()).isEqualTo("urn:chatconnect:problem:" + slug);
        assertThat(r.body().path("status").asInt()).isEqualTo(r.status());
        assertThat(r.body().path("title").asText()).isNotBlank();
        assertThat(r.body().path("instance").asText()).startsWith("/api/auth/v1/");
    }

    private Response register(String email, String password) {
        return post("/api/auth/v1/register", json(email, password));
    }

    private Response login(String email, String password) {
        return post("/api/auth/v1/login", json(email, password));
    }

    private static String json(String email, String password) {
        return JSON.createObjectNode().put("email", email).put("password", password).toString();
    }

    private Response post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Forwarded-For", clientIp);
        long start = System.nanoTime();
        ResponseEntity<String> response = http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
        try {
            String raw = response.getBody() == null ? "{}" : response.getBody();
            return new Response(response.getStatusCode().value(), response.getHeaders(), JSON.readTree(raw), raw, millis);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
