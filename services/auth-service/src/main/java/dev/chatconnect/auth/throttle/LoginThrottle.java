package dev.chatconnect.auth.throttle;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * Fixed-window throttle (ADR-026), in memory, so per replica: Redis at P15 makes it shared.
 * <ul>
 *   <li>per client IP: every register/login request counts; protects BCrypt CPU and the DB.</li>
 *   <li>per email: failed logins count; caps password guessing against one account. Known
 *       trade-off: an attacker can make a victim wait out the window (a temporary lockout).</li>
 * </ul>
 */
@Component
public class LoginThrottle {

    private record Window(long startMillis, int count) {
    }

    private static final int SWEEP_EVERY = 1024;

    private final LoginThrottleProperties limits;
    private final Clock clock;
    private final ConcurrentHashMap<String, Window> ipHits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Window> emailFailures = new ConcurrentHashMap<>();
    private final AtomicLong operations = new AtomicLong();

    public LoginThrottle(LoginThrottleProperties limits, Clock clock) {
        this.limits = limits;
        this.clock = clock;
    }

    /** Counts this request against the IP; throws once the IP is over its limit. */
    public void checkIp(String ip) {
        long now = tick();
        Window window = ipHits.compute(ip, (key, old) -> increment(old, now, limits.ipWindow()));
        if (window.count() > limits.maxRequestsPerIp()) {
            throw new ThrottledException(retryAfter(window, now, limits.ipWindow()));
        }
    }

    /** Throws while the email has used up its failed attempts in the current window. */
    public void checkEmail(String email) {
        long now = tick();
        Window window = emailFailures.get(email);
        if (window != null && !expired(window, now, limits.emailWindow())
                && window.count() >= limits.maxFailuresPerEmail()) {
            throw new ThrottledException(retryAfter(window, now, limits.emailWindow()));
        }
    }

    public void recordFailure(String email) {
        long now = tick();
        emailFailures.compute(email, (key, old) -> increment(old, now, limits.emailWindow()));
    }

    public void reset(String email) {
        emailFailures.remove(email);
    }

    private static Window increment(Window old, long now, Duration size) {
        return old == null || expired(old, now, size) ? new Window(now, 1) : new Window(old.startMillis(), old.count() + 1);
    }

    private static boolean expired(Window window, long now, Duration size) {
        return now - window.startMillis() >= size.toMillis();
    }

    private static long retryAfter(Window window, long now, Duration size) {
        long remainingMillis = window.startMillis() + size.toMillis() - now;
        return Math.max(1, (remainingMillis + 999) / 1000);
    }

    /** Current time; every SWEEP_EVERY operations, drops expired windows so memory stays bounded. */
    private long tick() {
        long now = clock.millis();
        if (operations.incrementAndGet() % SWEEP_EVERY == 0) {
            ipHits.values().removeIf(w -> expired(w, now, limits.ipWindow()));
            emailFailures.values().removeIf(w -> expired(w, now, limits.emailWindow()));
        }
        return now;
    }

    int trackedKeys() {
        return ipHits.size() + emailFailures.size();
    }
}
