package dev.chatconnect.auth.account;

/** 409. Reveals that an email is registered; accepted for register (MP AT), see ADR-026. */
public class EmailTakenException extends RuntimeException {

    public EmailTakenException() {
        super("email taken", null, false, false);
    }
}
