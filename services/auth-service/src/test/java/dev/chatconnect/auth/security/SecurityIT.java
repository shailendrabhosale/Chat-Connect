package dev.chatconnect.auth.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.chatconnect.auth.TestcontainersConfiguration;
import dev.chatconnect.auth.token.SigningKey;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import java.util.Base64;
import java.util.UUID;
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

/** P2.C5 AT (auth-service): no token 401, USER 403, ADMIN 200; roles come from the DB. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class SecurityIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PASSWORD = "correct horse battery";
    private static final String ADMIN_STATS = "/api/auth/v1/admin/stats";
    private static final AtomicInteger NEXT_IP = new AtomicInteger(1);

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JwtEncoder encoder;

    @Autowired
    SigningKey signingKey;

    private final String clientIp = "198.51.100." + NEXT_IP.getAndIncrement();

    @Test
    void noToken401WithBearerChallengeAndProblemBody() throws Exception {
        ResponseEntity<String> r = get(ADMIN_STATS, null);

        assertThat(r.getStatusCode().value()).isEqualTo(401);
        assertThat(r.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertProblem(r, "unauthorized");
    }

    @Test
    void userToken403() throws Exception {
        ResponseEntity<String> r = get(ADMIN_STATS, tokenFor(newUser()));

        assertThat(r.getStatusCode().value()).isEqualTo(403);
        assertProblem(r, "forbidden");
    }

    @Test
    void adminToken200() throws Exception {
        String email = newUser();
        jdbc.sql("UPDATE users SET roles = '{USER,ADMIN}' WHERE email = :e").param("e", email).update();

        String token = tokenFor(email);
        ResponseEntity<String> r = get(ADMIN_STATS, token);

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(r.getBody()).path("users").asLong()).isPositive();
        assertThat(claims(token).path("roles").toString()).as("roles read from the DB at login").isEqualTo("[\"USER\",\"ADMIN\"]");
    }

    @Test
    void roleChangesApplyOnlyToNewTokens() throws Exception {
        String email = newUser();
        String before = tokenFor(email);
        jdbc.sql("UPDATE users SET roles = '{USER,ADMIN}' WHERE email = :e").param("e", email).update();

        assertThat(get(ADMIN_STATS, before).getStatusCode().value()).as("old token still says USER").isEqualTo(403);
        assertThat(get(ADMIN_STATS, tokenFor(email)).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void invalidToken401WithInvalidTokenChallenge() throws Exception {
        String token = tokenFor(newUser());
        String tampered = token.substring(0, token.length() - 4) + (token.endsWith("AAAA") ? "BBBB" : "AAAA");

        ResponseEntity<String> r = get(ADMIN_STATS, tampered);

        assertThat(r.getStatusCode().value()).isEqualTo(401);
        assertThat(r.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer error=\"invalid_token\"");
        assertProblem(r, "unauthorized");
    }

    @Test
    void publicEndpointsNeedNoToken() {
        assertThat(get("/api/auth/v1/ping", null).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/api/auth/v1/jwks.json", null).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/actuator/health/readiness", null).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/no-such-page", null).getStatusCode().value()).as("non-API paths fall through to 404").isEqualTo(404);
    }

    @Test
    void publicEndpointsIgnoreAStaleAuthorizationHeader() {
        // P5's Axios interceptor attaches its (expired) access token to every call, /refresh included.
        String email = newUser();
        ResponseEntity<String> login = withStaleBearer(HttpMethod.POST, "/api/auth/v1/login",
                JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString(), null);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String cookie = login.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";")[0];

        assertThat(withStaleBearer(HttpMethod.POST, "/api/auth/v1/refresh", null, cookie).getStatusCode().value()).isEqualTo(200);
        assertThat(withStaleBearer(HttpMethod.POST, "/api/auth/v1/register",
                JSON.createObjectNode().put("email", "stale-" + UUID.randomUUID() + "@example.com").put("password", PASSWORD).toString(),
                null).getStatusCode().value()).isEqualTo(201);
        assertThat(withStaleBearer(HttpMethod.GET, "/api/auth/v1/ping", null, null).getStatusCode().value()).isEqualTo(200);
        assertThat(get(ADMIN_STATS, "stale.or.garbage").getStatusCode().value()).as("protected still checks it").isEqualTo(401);
    }

    @Test
    void signedTokenWithoutExpIsRejected() {
        JwtClaimsSet noExp = JwtClaimsSet.builder()
                .issuer("chatconnect-auth").audience(java.util.List.of("chatconnect"))
                .subject(UUID.randomUUID().toString()).claim("roles", java.util.List.of("USER", "ADMIN"))
                .issuedAt(java.time.Instant.now()).build();
        String forever = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).keyId(signingKey.keyId()).build(), noExp)).getTokenValue();

        assertThat(get(ADMIN_STATS, forever).getStatusCode().value()).isEqualTo(401);
    }

    private ResponseEntity<String> withStaleBearer(HttpMethod method, String path, String json, String cookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("stale.or.garbage");
        headers.set("X-Forwarded-For", clientIp);
        if (json != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (cookie != null) {
            headers.add(HttpHeaders.COOKIE, cookie);
        }
        return http.exchange(path, method, new HttpEntity<>(json, headers), String.class);
    }

    private String newUser() {
        String email = "sec-" + UUID.randomUUID() + "@example.com";
        assertThat(post("/api/auth/v1/register", email).getStatusCode().value()).isEqualTo(201);
        return email;
    }

    private String tokenFor(String email) throws Exception {
        ResponseEntity<String> r = post("/api/auth/v1/login", email);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return JSON.readTree(r.getBody()).path("accessToken").asText();
    }

    private ResponseEntity<String> post(String path, String email) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Forwarded-For", clientIp);
        String body = JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString();
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private static void assertProblem(ResponseEntity<String> r, String slug) throws Exception {
        assertThat(r.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        JsonNode body = JSON.readTree(r.getBody());
        assertThat(body.path("type").asText()).isEqualTo("urn:chatconnect:problem:" + slug);
        assertThat(body.path("status").asInt()).isEqualTo(r.getStatusCode().value());
        assertThat(body.path("instance").asText()).isEqualTo(ADMIN_STATS);
    }

    private static JsonNode claims(String token) throws Exception {
        return JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    }
}
