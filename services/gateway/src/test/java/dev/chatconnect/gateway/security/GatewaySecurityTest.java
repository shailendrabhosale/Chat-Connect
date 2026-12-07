package dev.chatconnect.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

/** P2.C5 at the edge: no/invalid token never reaches a service; a valid one is forwarded intact. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewaySecurityTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer upstream;
    private static final AtomicInteger hits = new AtomicInteger();
    private static final Map<String, String> lastAuthorization = new ConcurrentHashMap<>();

    @Autowired
    WebTestClient web;

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            hits.incrementAndGet();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            lastAuthorization.put("value", auth == null ? "<none>" : auth);
            byte[] body = "{}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        String uri = "http://127.0.0.1:" + upstream.getAddress().getPort();
        registry.add("CHAT_SERVICE_URI", () -> uri);
        registry.add("AUTH_SERVICE_URI", () -> uri);
        registry.add("AUTH_JWKS_URI", TestJwks::uri);
    }

    @BeforeEach
    void reset() {
        hits.set(0);
        lastAuthorization.clear();
    }

    @Test
    void noTokenIs401AtTheEdgeAndNeverReachesTheService() throws Exception {
        EntityExchangeResult<String> r = get("/api/chat/v1/me", null);

        assertThat(r.getStatus().value()).isEqualTo(401);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertProblem(r, "unauthorized");
        assertThat(hits.get()).as("upstream calls").isZero();
    }

    @Test
    void invalidTokensAre401AndNeverReachTheService() {
        Map<String, String> broken = Map.of(
                "expired", TestJwks.token(TestJwks.KEY, c -> c.expirationTime(Date.from(Instant.now().minusSeconds(300)))),
                "wrong audience", TestJwks.token(TestJwks.KEY, c -> c.audience("other")),
                "foreign key", TestJwks.token(TestJwks.generate(TestJwks.KEY.getKeyID()), c -> { }));
        for (Map.Entry<String, String> e : broken.entrySet()) {
            EntityExchangeResult<String> r = get("/api/chat/v1/me", e.getValue());
            assertThat(r.getStatus().value()).as(e.getKey()).isEqualTo(401);
            assertThat(r.getResponseHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).as(e.getKey())
                    .isEqualTo("Bearer error=\"invalid_token\"");
        }
        assertThat(hits.get()).isZero();
    }

    @Test
    void validTokenIsForwardedUnchangedSoTheServiceCanRevalidate() {
        String token = TestJwks.token("user-1", List.of("USER"));

        EntityExchangeResult<String> r = get("/api/chat/v1/me", token);

        assertThat(r.getStatus().value()).isEqualTo(200);
        assertThat(lastAuthorization.get("value")).isEqualTo("Bearer " + token);
    }

    @Test
    void publicEndpointsPassWithoutAToken() {
        assertThat(get("/api/chat/v1/ping", null).getStatus().value()).isEqualTo(200);
        assertThat(get("/api/auth/v1/ping", null).getStatus().value()).isEqualTo(200);
        assertThat(get("/api/auth/v1/jwks.json", null).getStatus().value()).isEqualTo(200);
        assertThat(web.post().uri("/api/auth/v1/login").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().returnResult(String.class).getStatus().value()).isEqualTo(200);
        assertThat(web.post().uri("/api/auth/v1/refresh").exchange().returnResult(String.class).getStatus().value())
                .isEqualTo(200);
        assertThat(hits.get()).isEqualTo(5);
    }

    @Test
    void methodMattersForPublicMatchers() {
        // GET is public for ping; DELETE on the same path is not.
        assertThat(web.delete().uri("/api/chat/v1/ping").exchange().returnResult(String.class).getStatus().value())
                .isEqualTo(401);
    }

    @Test
    void publicEndpointsIgnoreAStaleAuthorizationHeader() {
        // The SPA's interceptor attaches its expired token to everything, /refresh included.
        String stale = "stale.or.garbage";
        assertThat(web.post().uri("/api/auth/v1/refresh").headers(h -> h.setBearerAuth(stale))
                .exchange().returnResult(String.class).getStatus().value()).isEqualTo(200);
        assertThat(web.post().uri("/api/auth/v1/login").headers(h -> h.setBearerAuth(stale))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().returnResult(String.class).getStatus().value()).isEqualTo(200);
        assertThat(get("/api/chat/v1/ping", stale).getStatus().value()).isEqualTo(200);
        assertThat(hits.get()).as("all three reached the service").isEqualTo(3);
        assertThat(get("/api/chat/v1/me", stale).getStatus().value()).as("protected still checks it").isEqualTo(401);
    }

    @Test
    void tokenWithoutExpIsRejected() {
        assertThat(get("/api/chat/v1/me", TestJwks.token(TestJwks.KEY, c -> c.expirationTime(null))).getStatus().value())
                .isEqualTo(401);
        assertThat(hits.get()).isZero();
    }

    @Test
    void randomKidFloodCostsAtMostOneJwksFetch() {
        get("/api/chat/v1/me", TestJwks.token("warm-up", List.of("USER")));
        int before = TestJwks.fetches();
        String payload = TestJwks.token("x", List.of("USER")).split("\\.")[1];

        for (int i = 0; i < 20; i++) {
            String header = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(("{\"alg\":\"RS256\",\"kid\":\"random-" + i + "\"}").getBytes());
            assertThat(get("/api/chat/v1/me", header + "." + payload + ".c2ln").getStatus().value()).isEqualTo(401);
        }

        assertThat(TestJwks.fetches() - before).as("JWKS fetches for 20 unknown kids").isLessThanOrEqualTo(1);
    }

    private EntityExchangeResult<String> get(String path, String token) {
        return web.get().uri(path)
                .headers(h -> {
                    if (token != null) {
                        h.setBearerAuth(token);
                    }
                })
                .exchange().expectBody(String.class).returnResult();
    }

    private static void assertProblem(EntityExchangeResult<String> r, String slug) throws Exception {
        assertThat(r.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        JsonNode body = JSON.readTree(r.getResponseBody());
        assertThat(body.path("type").asText()).isEqualTo("urn:chatconnect:problem:" + slug);
        assertThat(body.path("traceId").asText()).isEqualTo(r.getResponseHeaders().getFirst("X-Trace-Id"));
    }
}
