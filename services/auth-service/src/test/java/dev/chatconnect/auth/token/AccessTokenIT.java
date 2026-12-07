package dev.chatconnect.auth.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import dev.chatconnect.auth.TestSigningKeys;
import dev.chatconnect.auth.TestcontainersConfiguration;
import dev.chatconnect.auth.user.UserRepository;
import dev.chatconnect.auth.user.UserRepository.User;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * P2.C3 AT: tokens verify the way every resource server will (P2.C5: JWKS fetch, RS256 only,
 * iss + aud + exp), and tampered, expired, mis-addressed or foreign-signed tokens are rejected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AccessTokenIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate http;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    JwtEncoder encoder;

    @Autowired
    JwtProperties properties;

    @Autowired
    SigningKey signingKey;

    @Autowired
    UserRepository users;

    private NimbusJwtDecoder decoder;
    private User user;

    @BeforeEach
    void verifierLikeAResourceServer() {
        decoder = NimbusJwtDecoder.withJwkSetUri("http://localhost:" + port + "/api/auth/v1/jwks.json")
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer("chatconnect-auth"),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD, aud -> aud != null && aud.contains("chatconnect"))));
        user = users.create("token-" + UUID.randomUUID() + "@example.com", "{bcrypt}$2a$12$not-used-here");
    }

    @Test
    void validTokenCarriesTheContractedClaimsAndVerifies() {
        Jwt jwt = decoder.decode(issuer.issue(user).value());

        assertThat(jwt.getHeaders()).containsEntry("alg", "RS256").containsEntry("kid", signingKey.keyId());
        assertThat(jwt.getSubject()).isEqualTo(user.id().toString());
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("USER");
        assertThat(UUID.fromString(jwt.getId()).version()).isEqualTo(7);
        // Jwt#getIssuer() converts to URL; "chatconnect-auth" is a plain StringOrURI (ADR-005).
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("chatconnect-auth");
        assertThat(jwt.getAudience()).containsExactly("chatconnect");
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofMinutes(15));
        assertThat(jwt.getClaims()).doesNotContainKey("email");
    }

    @Test
    void jtiIsUniquePerToken() {
        assertThat(decoder.decode(issuer.issue(user).value()).getId())
                .isNotEqualTo(decoder.decode(issuer.issue(user).value()).getId());
    }

    @Test
    void jwksServesOnlyThePublicKeyWithCaching() throws Exception {
        ResponseEntity<String> response = http.getForEntity("/api/auth/v1/jwks.json", String.class);
        JsonNode key = JSON.readTree(response.getBody()).path("keys").get(0);

        assertThat(response.getHeaders().getContentType()).hasToString("application/jwk-set+json");
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("max-age=300, public");
        assertThat(key.path("kid").asText()).isEqualTo(signingKey.keyId());
        for (String secret : List.of("d", "p", "q", "dp", "dq", "qi")) {
            assertThat(key.has(secret)).as("private member " + secret).isFalse();
        }
    }

    @Test
    void tamperedPayloadIsRejected() {
        String[] parts = issuer.issue(user).value().split("\\.");
        ObjectNode claims = (ObjectNode) readSegment(parts[1]);
        claims.putArray("roles").add("ADMIN"); // privilege escalation attempt

        assertThatThrownBy(() -> decoder.decode(parts[0] + "." + segment(claims) + "." + parts[2]))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void tamperedSignatureIsRejected() {
        String token = issuer.issue(user).value();
        char last = token.charAt(token.length() - 2);
        String flipped = token.substring(0, token.length() - 2) + (last == 'A' ? 'B' : 'A') + token.charAt(token.length() - 1);

        assertThatThrownBy(() -> decoder.decode(flipped)).isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTokenIsRejected() {
        Clock twentyMinutesAgo = Clock.fixed(Instant.now().minus(Duration.ofMinutes(20)), ZoneOffset.UTC);
        String expired = new AccessTokenIssuer(encoder, properties, signingKey, twentyMinutesAgo).issue(user).value();

        assertThatThrownBy(() -> decoder.decode(expired)).isInstanceOf(JwtException.class).hasMessageContaining("expired");
    }

    @Test
    void wrongAudienceAndWrongIssuerAreRejected() {
        JwtProperties otherAudience = new JwtProperties(properties.issuer(), "some-other-api",
                properties.accessTokenTtl(), properties.privateKeyFile());
        JwtProperties otherIssuer = new JwtProperties("evil-issuer", properties.audience(),
                properties.accessTokenTtl(), properties.privateKeyFile());

        for (JwtProperties p : List.of(otherAudience, otherIssuer)) {
            String token = new AccessTokenIssuer(encoder, p, signingKey, Clock.systemUTC()).issue(user).value();
            assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class);
        }
    }

    @Test
    void foreignKeyReusingOurKidIsRejected() {
        KeyPair foreign = TestSigningKeys.generate("RSA", 2048);
        RSAKey impostor = new RSAKey.Builder((RSAPublicKey) foreign.getPublic())
                .privateKey((RSAPrivateKey) foreign.getPrivate())
                .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256)
                .keyID(signingKey.keyId())
                .build();
        JwtEncoder impostorEncoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(impostor)));
        String forged = new AccessTokenIssuer(impostorEncoder, properties, signingKey, Clock.systemUTC()).issue(user).value();

        assertThatThrownBy(() -> decoder.decode(forged)).isInstanceOf(JwtException.class);
    }

    @Test
    void unsignedAlgNoneTokenIsRejected() {
        String payload = issuer.issue(user).value().split("\\.")[1];
        String header = segment(JSON.createObjectNode().put("alg", "none").put("kid", signingKey.keyId()));

        assertThatThrownBy(() -> decoder.decode(header + "." + payload + ".")).isInstanceOf(JwtException.class);
    }

    @Test
    void hs256SignedWithThePublicKeyIsRejected() throws Exception {
        // Classic algorithm confusion: HMAC keyed with the (public) JWKS document.
        String payload = issuer.issue(user).value().split("\\.")[1];
        String header = segment(JSON.createObjectNode().put("alg", "HS256").put("kid", signingKey.keyId()));
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(signingKey.publicJwkSet().toString().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(hmac.doFinal((header + "." + payload).getBytes(StandardCharsets.US_ASCII)));

        assertThatThrownBy(() -> decoder.decode(header + "." + payload + "." + signature)).isInstanceOf(JwtException.class);
    }

    private static JsonNode readSegment(String segment) {
        try {
            return JSON.readTree(Base64.getUrlDecoder().decode(segment));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String segment(JsonNode json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.toString().getBytes(StandardCharsets.UTF_8));
    }
}
