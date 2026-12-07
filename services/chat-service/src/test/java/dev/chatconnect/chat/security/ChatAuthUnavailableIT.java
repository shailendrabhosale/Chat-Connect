package dev.chatconnect.chat.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import dev.chatconnect.chat.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** auth's JWKS unreachable: a fast 503 (not 401: the token may be fine; not 500: not our bug). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ChatAuthUnavailableIT {

    @Autowired
    TestRestTemplate http;

    @DynamicPropertySource
    static void deadJwks(DynamicPropertyRegistry registry) throws IOException {
        int dead;
        try (ServerSocket probe = new ServerSocket(0)) {
            dead = probe.getLocalPort(); // closed again before the request: connection refused
        }
        registry.add("AUTH_JWKS_URI", () -> "http://127.0.0.1:" + dead + "/jwks.json");
    }

    @Test
    void unreachableJwksIs503AuthUnavailableFast() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TestJwks.token("someone", List.of("USER")));

        long start = System.nanoTime();
        ResponseEntity<String> r = http.exchange("/api/chat/v1/me", HttpMethod.GET, new HttpEntity<>(headers), String.class);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(new ObjectMapper().readTree(r.getBody()).path("type").asText())
                .isEqualTo("urn:chatconnect:problem:auth-unavailable");
        assertThat(elapsed).isLessThan(Duration.ofSeconds(2));
    }
}
