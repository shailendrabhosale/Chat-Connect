package dev.chatconnect.auth.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.chatconnect.auth.TestcontainersConfiguration;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/** P2.C4 AT: a replayed (already used) refresh token gets 401; plus rotation, logout, the race. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class RefreshTokenIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PASSWORD = "correct horse battery";
    private static final AtomicInteger NEXT_IP = new AtomicInteger(1);

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcClient jdbc;

    private final String clientIp = "192.0.2." + NEXT_IP.getAndIncrement();

    @Test
    void loginSetsAHardenedCookieAndTheDbHoldsOnlyTheHash() throws Exception {
        ResponseEntity<String> login = registerAndLogin();
        String setCookie = login.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        String token = cookieValue(login);

        assertThat(setCookie).contains("HttpOnly", "Secure", "SameSite=Strict", "Path=/api/auth/v1/refresh", "Max-Age=604800");
        assertThat(token).hasSize(43).matches("[A-Za-z0-9_-]+");
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(Base64.getUrlDecoder().decode(token));
        assertThat(jdbc.sql("SELECT count(*) FROM refresh_tokens WHERE token_hash = :h").param("h", hash)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM refresh_tokens WHERE encode(token_hash, 'escape') LIKE :t")
                .param("t", "%" + token + "%").query(Integer.class).single()).as("raw token never stored").isZero();
    }

    @Test
    void refreshRotatesAndReturnsANewAccessToken() throws Exception {
        String first = cookieValue(registerAndLogin());

        ResponseEntity<String> rotated = refresh(first);

        assertThat(rotated.getStatusCode().value()).isEqualTo(200);
        assertThat(rotated.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(JSON.readTree(rotated.getBody()).path("accessToken").asText()).contains(".");
        String second = cookieValue(rotated);
        assertThat(second).isNotEqualTo(first);
        assertThat(refresh(second).getStatusCode().value()).as("the successor works").isEqualTo(200);
    }

    @Test
    void replayedRefreshTokenIs401() throws Exception {
        String first = cookieValue(registerAndLogin());
        assertThat(refresh(first).getStatusCode().value()).isEqualTo(200);

        ResponseEntity<String> replay = refresh(first);

        assertThat(replay.getStatusCode().value()).isEqualTo(401);
        assertThat(replay.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(JSON.readTree(replay.getBody()).path("type").asText()).isEqualTo("urn:chatconnect:problem:invalid-refresh-token");
    }

    @Test
    void missingGarbageAndExpiredTokensGetTheSame401() throws Exception {
        String token = cookieValue(registerAndLogin());
        jdbc.sql("UPDATE refresh_tokens SET created_at = now() - interval '8 days', expires_at = now() - interval '1 day' "
                + "WHERE token_hash = :h").param("h", MessageDigest.getInstance("SHA-256").digest(Base64.getUrlDecoder().decode(token))).update();

        for (ResponseEntity<String> r : List.of(refresh(null), refresh("garbage"), refresh("A".repeat(43)), refresh(token))) {
            assertThat(r.getStatusCode().value()).isEqualTo(401);
            assertThat(JSON.readTree(r.getBody()).path("type").asText()).isEqualTo("urn:chatconnect:problem:invalid-refresh-token");
        }
    }

    @Test
    void logoutRevokesTheWholeSessionAndClearsTheCookie() {
        String first = cookieValue(registerAndLogin());
        String second = cookieValue(refresh(first));

        ResponseEntity<String> logout = send(HttpMethod.DELETE, second);

        assertThat(logout.getStatusCode().value()).isEqualTo(204);
        assertThat(logout.getHeaders().getFirst(HttpHeaders.SET_COOKIE)).contains("refresh_token=;", "Max-Age=0", "Path=/api/auth/v1/refresh");
        assertThat(refresh(second).getStatusCode().value()).as("revoked").isEqualTo(401);
        assertThat(send(HttpMethod.DELETE, second).getStatusCode().value()).as("idempotent").isEqualTo(204);
        assertThat(send(HttpMethod.DELETE, null).getStatusCode().value()).as("no cookie").isEqualTo(204);
    }

    @Test
    void logoutLeavesOtherSessionsOfTheSameUserAlone() {
        String email = "two-sessions-" + UUID.randomUUID() + "@example.com";
        register(email);
        String laptop = cookieValue(login(email));
        String phone = cookieValue(login(email));

        send(HttpMethod.DELETE, laptop);

        assertThat(refresh(phone).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void concurrentRefreshesOfOneTokenHaveExactlyOneWinner() throws Exception {
        String token = cookieValue(registerAndLogin());
        int racers = 10;
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < racers; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return refresh(token).getStatusCode().value();
            }));
        }
        start.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> r : results) {
            statuses.add(r.get());
        }
        pool.shutdown();

        assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 401).hasSize(racers - 1);
    }

    private ResponseEntity<String> registerAndLogin() {
        String email = "refresh-" + UUID.randomUUID() + "@example.com";
        register(email);
        return login(email);
    }

    private void register(String email) {
        assertThat(postJson("/api/auth/v1/register", email).getStatusCode().value()).isEqualTo(201);
    }

    private ResponseEntity<String> login(String email) {
        ResponseEntity<String> r = postJson("/api/auth/v1/login", email);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r;
    }

    private ResponseEntity<String> postJson(String path, String email) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Forwarded-For", clientIp);
        String body = JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString();
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> refresh(String token) {
        return send(HttpMethod.POST, token);
    }

    private ResponseEntity<String> send(HttpMethod method, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.add(HttpHeaders.COOKIE, "refresh_token=" + token);
        }
        return http.exchange("/api/auth/v1/refresh", method, new HttpEntity<>(headers), String.class);
    }

    private static String cookieValue(ResponseEntity<String> response) {
        String setCookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).startsWith("refresh_token=");
        return setCookie.substring("refresh_token=".length(), setCookie.indexOf(';'));
    }

    @SuppressWarnings("unused")
    private static JsonNode json(String body) throws Exception {
        return JSON.readTree(body);
    }
}
