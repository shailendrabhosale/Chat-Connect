package dev.chatconnect.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

/** auth's JWKS unreachable at the edge: a fast 503 auth-unavailable, not 401 or 500. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayAuthUnavailableTest {

    @Autowired
    WebTestClient web;

    @DynamicPropertySource
    static void deadJwks(DynamicPropertyRegistry registry) throws IOException {
        int dead;
        try (ServerSocket probe = new ServerSocket(0)) {
            dead = probe.getLocalPort();
        }
        registry.add("AUTH_JWKS_URI", () -> "http://127.0.0.1:" + dead + "/jwks.json");
    }

    @Test
    void unreachableJwksIs503Fast() throws Exception {
        long start = System.nanoTime();
        EntityExchangeResult<String> r = web.get().uri("/api/chat/v1/me")
                .headers(h -> h.setBearerAuth(TestJwks.token("someone", List.of("USER"))))
                .exchange().expectBody(String.class).returnResult();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(r.getStatus().value()).isEqualTo(503);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(new ObjectMapper().readTree(r.getResponseBody()).path("type").asText())
                .isEqualTo("urn:chatconnect:problem:auth-unavailable");
        assertThat(elapsed).isLessThan(Duration.ofSeconds(2));
    }
}
