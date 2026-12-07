package dev.chatconnect.chat.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import dev.chatconnect.chat.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** P2.C5 (I13): chat-service verifies tokens itself, via JWKS, with the shared recipe. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ChatSecurityIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ME = "/api/chat/v1/me";

    @Autowired
    TestRestTemplate http;

    @DynamicPropertySource
    static void jwks(DynamicPropertyRegistry registry) {
        registry.add("AUTH_JWKS_URI", TestJwks::uri);
    }

    @Test
    void noToken401WithBearerChallenge() throws Exception {
        ResponseEntity<String> r = get(ME, null);

        assertThat(r.getStatusCode().value()).isEqualTo(401);
        assertThat(r.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertProblem(r, "unauthorized");
    }

    @Test
    void validTokenReachesTheEndpointWithItsIdentity() throws Exception {
        String user = UUID.randomUUID().toString();

        ResponseEntity<String> r = get(ME, TestJwks.token(user, List.of("USER", "ADMIN")));

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.getBody());
        assertThat(body.path("userId").asText()).isEqualTo(user);
        assertThat(body.path("roles").toString()).isEqualTo("[\"USER\",\"ADMIN\"]");
    }

    @Test
    void tokensBrokenInAnyWayAre401InvalidToken() throws Exception {
        Map<String, String> broken = Map.of(
                "wrong audience", TestJwks.token(TestJwks.KEY, c -> c.audience("some-other-api")),
                "wrong issuer", TestJwks.token(TestJwks.KEY, c -> c.issuer("evil-issuer")),
                "expired", TestJwks.token(TestJwks.KEY, c -> c.expirationTime(Date.from(Instant.now().minusSeconds(300)))),
                "foreign key reusing our kid", TestJwks.token(TestJwks.generate(TestJwks.KEY.getKeyID()), c -> { }),
                "garbage", "not.a.jwt");
        for (Map.Entry<String, String> e : broken.entrySet()) {
            ResponseEntity<String> r = get(ME, e.getValue());
            assertThat(r.getStatusCode().value()).as(e.getKey()).isEqualTo(401);
            assertThat(r.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).as(e.getKey()).isEqualTo("Bearer error=\"invalid_token\"");
        }
    }

    @Test
    void pingStaysPublicAndNonApiPathsStill404() {
        assertThat(get("/api/chat/v1/ping", null).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/no-such-page", null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void jwksIsNotFetchedPerRequest() {
        get(ME, TestJwks.token("warm-up", List.of("USER")));
        int before = TestJwks.fetches();

        for (int i = 0; i < 5; i++) {
            assertThat(get(ME, TestJwks.token("u" + i, List.of("USER"))).getStatusCode().value()).isEqualTo(200);
        }

        assertThat(TestJwks.fetches() - before).as("JWKS fetches for 5 requests").isZero();
    }

    @Test
    void tokenWithoutExpIsRejected() {
        String forever = TestJwks.token(TestJwks.KEY, c -> c.expirationTime(null));

        assertThat(get(ME, forever).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void publicEndpointIgnoresAStaleAuthorizationHeader() {
        assertThat(get("/api/chat/v1/ping", "stale.or.garbage").getStatusCode().value()).isEqualTo(200);
        assertThat(get(ME, "stale.or.garbage").getStatusCode().value()).as("protected still checks it").isEqualTo(401);
    }

    @Test
    void randomKidFloodCostsAtMostOneJwksFetch() {
        get(ME, TestJwks.token("warm-up", List.of("USER")));
        int before = TestJwks.fetches();
        String payload = TestJwks.token("x", List.of("USER")).split("\\.")[1];

        for (int i = 0; i < 20; i++) {
            String header = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(("{\"alg\":\"RS256\",\"kid\":\"random-" + i + "\"}").getBytes());
            assertThat(get(ME, header + "." + payload + ".c2ln").getStatusCode().value()).isEqualTo(401);
        }

        assertThat(TestJwks.fetches() - before).as("JWKS fetches for 20 unknown kids").isLessThanOrEqualTo(1);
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
        assertThat(body.path("traceId").asText()).isEqualTo(r.getHeaders().getFirst("X-Trace-Id"));
    }
}
