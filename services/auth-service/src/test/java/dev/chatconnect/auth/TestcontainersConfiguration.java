package dev.chatconnect.auth;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Testcontainers base (P2.C1): the same image as compose. The container is a bean, so it lives as
 * long as the (cached) context, and contexts that share this config share one container.
 * {@code @ServiceConnection} replaces URL/user/password; the Hikari settings (timeouts) still apply.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>("postgres:16-alpine");
    }
}
