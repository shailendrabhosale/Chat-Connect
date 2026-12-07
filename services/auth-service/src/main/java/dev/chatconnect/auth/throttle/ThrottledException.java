package dev.chatconnect.auth.throttle;

/** Rendered as 429 + Retry-After (seconds). */
public class ThrottledException extends RuntimeException {

    private final long retryAfterSeconds;

    public ThrottledException(long retryAfterSeconds) {
        super("throttled", null, false, false);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
