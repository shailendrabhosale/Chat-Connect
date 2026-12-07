package dev.chatconnect.auth.throttle;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("auth.login-throttle")
public record LoginThrottleProperties(
        @Min(1) int maxRequestsPerIp,
        @NotNull Duration ipWindow,
        @Min(1) int maxFailuresPerEmail,
        @NotNull Duration emailWindow) {
}
