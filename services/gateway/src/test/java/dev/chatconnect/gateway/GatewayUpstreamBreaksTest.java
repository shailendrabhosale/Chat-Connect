package dev.chatconnect.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.chatconnect.gateway.observability.RequestTraceFilter;
import dev.chatconnect.gateway.security.TestJwks;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Upstreams that break at the TCP level, which an HTTP-server stub can't do: a raw-socket upstream
 * with scripted failures, and a raw-socket client, so the test sees exactly the bytes the gateway
 * sends (an HTTP client library would normalise conflicting headers away).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(metrics = false)
@ExtendWith(OutputCaptureExtension.class)
class GatewayUpstreamBreaksTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static ServerSocket upstream;
    private static Thread acceptor;

    @LocalServerPort
    int port;

    @BeforeAll
    static void startScriptedUpstream() throws IOException {
        upstream = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        acceptor = new Thread(GatewayUpstreamBreaksTest::serve, "scripted-upstream");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    @AfterAll
    static void stop() throws IOException {
        upstream.close();
    }

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        registry.add("CHAT_SERVICE_URI", () -> "http://127.0.0.1:" + upstream.getLocalPort());
        registry.add("AUTH_JWKS_URI", TestJwks::uri);
    }

    @Test
    void chunkedUpstreamDyingBeforeItsBodyGets502WithAValidMessage() throws IOException {
        RawResponse response = get("/api/chat/v1/chunked-dies");

        assertThat(response.status()).isEqualTo(502);
        assertThat(response.headers()).as("RFC 9112 §6.3: never both").satisfiesAnyOf(
                h -> assertThat(h).doesNotContainKey("transfer-encoding"),
                h -> assertThat(h).doesNotContainKey("content-length"));
        assertThat(JSON.readTree(response.body()).path("type").asText())
                .isEqualTo("urn:chatconnect:problem:upstream-bad-response");
    }

    @Test
    void connectionResetBeforeAnyResponseIs502NotInternalError() throws IOException {
        RawResponse response = get("/api/chat/v1/reset");

        assertThat(response.status()).isEqualTo(502);
        assertThat(JSON.readTree(response.body()).path("type").asText())
                .isEqualTo("urn:chatconnect:problem:upstream-bad-response");
    }

    @Test
    void upstreamDyingAfterCommitIsLoggedWithTheStatusTheClientGot(CapturedOutput output) throws IOException {
        int mark = output.getOut().length();
        RawResponse response = get("/api/chat/v1/body-dies");
        String traceId = response.headers().get("x-trace-id");

        assertThat(response.status()).as("headers + part of the body already reached the client").isEqualTo(200);
        assertThat(traceId).matches("[0-9a-f]{32}");
        JsonNode line = awaitRequestLine(output, mark, traceId);
        assertThat(line.at("/http/response/status_code").asInt()).isEqualTo(200);
    }

    // ---- scripted upstream ------------------------------------------------------------------

    private static void serve() {
        while (!upstream.isClosed()) {
            try (Socket socket = upstream.accept()) {
                String path = readRequestPath(socket);
                OutputStream out = socket.getOutputStream();
                switch (path) {
                    case "/api/chat/v1/chunked-dies" -> {
                        // Headers of a chunked response, then the connection dies before any chunk.
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                    case "/api/chat/v1/body-dies" -> {
                        // Headers + 10 of the promised 100 bytes, then the connection dies.
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\n\r\n"
                                + "0123456789").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        sleep(Duration.ofMillis(300)); // let the gateway forward (commit) the first part
                    }
                    case "/api/chat/v1/reset" -> socket.setSoLinger(true, 0); // close() now sends RST
                    default -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                }
            } catch (IOException ignored) {
                // a closed server socket ends the loop; a broken client connection is part of the script
            }
        }
    }

    private static String readRequestPath(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String requestLine = in.readLine();
        for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
            // drain the request headers
        }
        return requestLine == null ? "" : requestLine.split(" ")[1];
    }

    // ---- raw client --------------------------------------------------------------------------

    record RawResponse(int status, Map<String, String> headers, String body) {
    }

    private RawResponse get(String path) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(5000);
            String token = TestJwks.token("upstream-test-user", java.util.List.of("USER"));
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + token
                    + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            int status = Integer.parseInt(in.readLine().split(" ")[1]);
            Map<String, String> headers = new LinkedHashMap<>();
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                int colon = line.indexOf(':');
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
            }
            StringBuilder body = new StringBuilder();
            try {
                for (int c = in.read(); c != -1; c = in.read()) {
                    body.append((char) c);
                }
            } catch (IOException truncated) {
                // body-dies: the gateway aborts the connection mid-body
            }
            return new RawResponse(status, headers, dechunk(headers, body.toString()));
        }
    }

    /** Problem bodies may arrive chunked; keep only the JSON. */
    private static String dechunk(Map<String, String> headers, String raw) {
        if (!"chunked".equalsIgnoreCase(headers.getOrDefault("transfer-encoding", ""))) {
            return raw;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        return start >= 0 && end > start ? raw.substring(start, end + 1) : raw;
    }

    private static JsonNode awaitRequestLine(CapturedOutput output, int mark, String traceId) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            Optional<JsonNode> found = output.getOut().substring(mark).lines()
                    .filter(l -> l.startsWith("{"))
                    .map(GatewayUpstreamBreaksTest::parse)
                    .filter(l -> "request completed".equals(l.path("message").asText())
                            && traceId.equals(l.path("traceId").asText()))
                    .findFirst();
            if (found.isPresent()) {
                return found.get();
            }
            sleep(Duration.ofMillis(25));
        }
        throw new AssertionError("no request line for traceId " + traceId);
    }

    private static JsonNode parse(String line) {
        try {
            return JSON.readTree(line);
        } catch (IOException e) {
            throw new AssertionError("not JSON: " + line, e);
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
