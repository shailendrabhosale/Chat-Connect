package dev.chatconnect.chat.security;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("chat.security")
public record ChatSecurityProperties(
        @NotBlank String jwksUri,
        @NotBlank String issuer,
        @NotBlank String audience,
        @NotNull Duration jwksConnectTimeout,
        @NotNull Duration jwksReadTimeout,
        @NotNull Duration jwksCacheTtl,
        @NotNull Duration jwksRefetchCooldown,
        @NotNull Duration jwksMaxStale) {
}
