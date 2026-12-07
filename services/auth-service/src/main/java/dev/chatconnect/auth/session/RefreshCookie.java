package dev.chatconnect.auth.session;

import java.time.Duration;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * The refresh cookie (ADR-006): HttpOnly (no JS access, so XSS can't read it), Secure, SameSite=Strict
 * (not sent on cross-site requests: the CSRF baseline; token-based CSRF on cookie endpoints: P21),
 * and Path=/api/auth/v1/refresh, so it travels only to the two endpoints that use it.
 */
@Component
public class RefreshCookie {

    public static final String NAME = "refresh_token";
    public static final String PATH = "/api/auth/v1/refresh";

    private final RefreshProperties properties;

    public RefreshCookie(RefreshProperties properties) {
        this.properties = properties;
    }

    public ResponseCookie of(String token) {
        return build(token, properties.ttl());
    }

    public ResponseCookie cleared() {
        return build("", Duration.ZERO);
    }

    private static ResponseCookie build(String value, Duration maxAge) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Strict")
                .path(PATH)
                .maxAge(maxAge)
                .build();
    }
}
