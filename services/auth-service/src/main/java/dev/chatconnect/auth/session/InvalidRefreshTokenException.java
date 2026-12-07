package dev.chatconnect.auth.session;

/** 401 for every unusable refresh token (missing, unknown, used, revoked, expired): one answer. */
public class InvalidRefreshTokenException extends RuntimeException {

    public InvalidRefreshTokenException() {
        super("invalid refresh token", null, false, false);
    }
}
