package dev.chatconnect.auth.account;

/** 401, identical for an unknown email and a wrong password (ADR-026). */
public class InvalidCredentialsException extends RuntimeException {

    public InvalidCredentialsException() {
        super("invalid credentials", null, false, false);
    }
}
