package dev.chatconnect.auth.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LoginThrottleTest {

    /** A clock the test moves by hand. */
    static final class ManualClock extends Clock {
        private Instant now = Instant.parse("2026-12-07T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final ManualClock clock = new ManualClock();
    private final LoginThrottle throttle = new LoginThrottle(
            new LoginThrottleProperties(3, Duration.ofMinutes(1), 2, Duration.ofMinutes(15)), clock);

    @Test
    void ipIsThrottledAfterItsLimitUntilTheWindowEnds() {
        for (int i = 0; i < 3; i++) {
            throttle.checkIp("203.0.113.1");
        }
        clock.advance(Duration.ofSeconds(20));

        assertThatThrownBy(() -> throttle.checkIp("203.0.113.1"))
                .isInstanceOfSatisfying(ThrottledException.class, e -> assertThat(e.retryAfterSeconds()).isEqualTo(40));
        assertThatCode(() -> throttle.checkIp("203.0.113.2")).as("other IPs unaffected").doesNotThrowAnyException();

        clock.advance(Duration.ofSeconds(40));
        assertThatCode(() -> throttle.checkIp("203.0.113.1")).as("new window").doesNotThrowAnyException();
    }

    @Test
    void emailIsThrottledAfterMaxFailuresAndResetOnSuccess() {
        throttle.recordFailure("a@example.com");
        assertThatCode(() -> throttle.checkEmail("a@example.com")).doesNotThrowAnyException();
        throttle.recordFailure("a@example.com");

        assertThatThrownBy(() -> throttle.checkEmail("a@example.com"))
                .isInstanceOfSatisfying(ThrottledException.class, e -> assertThat(e.retryAfterSeconds()).isEqualTo(900));

        throttle.reset("a@example.com");
        assertThatCode(() -> throttle.checkEmail("a@example.com")).doesNotThrowAnyException();
    }

    @Test
    void emailLockExpiresWithItsWindow() {
        throttle.recordFailure("b@example.com");
        throttle.recordFailure("b@example.com");
        clock.advance(Duration.ofMinutes(15));

        assertThatCode(() -> throttle.checkEmail("b@example.com")).doesNotThrowAnyException();
    }

    @Test
    void expiredWindowsAreSweptSoMemoryStaysBounded() {
        for (int i = 0; i < 500; i++) {
            throttle.checkIp("198.51.100." + i);
        }
        clock.advance(Duration.ofMinutes(16));
        for (int i = 0; i < 2048; i++) {
            throttle.checkEmail("nobody@example.com"); // operations only; triggers sweeps
        }

        assertThat(throttle.trackedKeys()).isZero();
    }
}
