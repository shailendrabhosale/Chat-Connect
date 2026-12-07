package dev.chatconnect.auth.token;

import dev.chatconnect.auth.support.UuidV7;
import dev.chatconnect.auth.user.UserRepository.User;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

/**
 * RS256 access tokens (ADR-005): {@code iss, aud, sub (user id), roles, jti (UUIDv7), iat, exp}
 * and header {@code kid}. No email or other PII: the token is readable by anyone who holds it.
 */
@Component
public class AccessTokenIssuer {

    /** Until P2.C5 persists roles, every account is a USER. */
    static final List<String> DEFAULT_ROLES = List.of("USER");

    public record AccessToken(String value, Instant expiresAt, long expiresInSeconds) {
    }

    private final JwtEncoder encoder;
    private final JwtProperties properties;
    private final SigningKey signingKey;
    private final Clock clock;

    public AccessTokenIssuer(JwtEncoder encoder, JwtProperties properties, SigningKey signingKey, Clock clock) {
        this.encoder = encoder;
        this.properties = properties;
        this.signingKey = signingKey;
        this.clock = clock;
    }

    public AccessToken issue(User user) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.accessTokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .audience(List.of(properties.audience()))
                .subject(user.id().toString())
                .claim("roles", DEFAULT_ROLES)
                .id(UuidV7.generate().toString())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(signingKey.keyId()).build();
        String value = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new AccessToken(value, expiresAt, properties.accessTokenTtl().toSeconds());
    }
}
