package dev.chatconnect.auth.account;

import dev.chatconnect.auth.token.AccessTokenIssuer.AccessToken;

/** RFC 6749 §5.1 shape; the token is never logged. */
public record TokenResponse(String accessToken, String tokenType, long expiresIn) {

    public static TokenResponse of(AccessToken token) {
        return new TokenResponse(token.value(), "Bearer", token.expiresInSeconds());
    }
}
