package dev.chatconnect.gateway.security;

import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.OrServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The edge's JWT check (ADR-027, I13: the first filter, not the only one). Public: register,
 * login, refresh, JWKS, the pings. Every other /api/** needs a valid token, and the gateway only
 * authenticates: roles are checked by the service that owns the resource. Non-API paths fall
 * through (health only; the rest 404). Stateless: no session, no saved request, no CSRF.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebFluxSecurity
class GatewaySecurityConfig {

    /** One definition, used for both permitAll and the bearer converter, so the two can't drift. */
    static final ServerWebExchangeMatcher PUBLIC = new OrServerWebExchangeMatcher(
            ServerWebExchangeMatchers.pathMatchers(HttpMethod.POST, "/api/auth/v1/register", "/api/auth/v1/login"),
            ServerWebExchangeMatchers.pathMatchers("/api/auth/v1/refresh"),
            ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/api/auth/v1/jwks.json", "/api/auth/v1/ping",
                    "/api/chat/v1/ping"));

    @Bean
    SecurityWebFilterChain edge(ServerHttpSecurity http, ReactiveJwtDecoder decoder, GatewaySecurityProblems problems) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .authorizeExchange(a -> a
                        .matchers(PUBLIC).permitAll()
                        .pathMatchers("/api/**").authenticated()
                        .anyExchange().permitAll())
                .oauth2ResourceServer(o -> o
                        .bearerTokenConverter(ignoringPublicEndpoints())
                        .jwt(jwt -> jwt.jwtDecoder(decoder))
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems)
                        .authenticationFailureHandler(problems))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems))
                .build();
    }

    /**
     * permitAll only skips authorization: the bearer filter would still decode any Authorization
     * header and reject a stale token before routing (REVIEW P2). Public endpoints ignore it; the
     * SPA's interceptor attaching an expired token to /refresh must not block the refresh.
     */
    static ServerAuthenticationConverter ignoringPublicEndpoints() {
        ServerBearerTokenAuthenticationConverter standard = new ServerBearerTokenAuthenticationConverter();
        return exchange -> PUBLIC.matches(exchange)
                .flatMap(match -> match.isMatch() ? Mono.empty() : standard.convert(exchange));
    }

    @Bean
    ReactiveJwtDecoder jwtDecoder(GatewaySecurityProperties properties) {
        // Refetch budget + bounded HTTP (I14); the Nimbus retriever blocks, so run it off the event loop.
        CooldownJwkSource jwks = CooldownJwkSource.remote(properties.jwksUri(), properties.jwksConnectTimeout(),
                properties.jwksReadTimeout(), properties.jwksCacheTtl(), properties.jwksRefetchCooldown(),
                properties.jwksMaxStale());
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder
                .withJwkSource(jwt -> Mono.fromCallable(() -> jwks.get(new JWKSelector(JWKMatcher.forJWSHeader(jwt.getHeader())), null))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMapMany(Flux::fromIterable))
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(properties.issuer()),
                // exp required: the timestamp validator only checks it when present (REVIEW P2)
                new JwtClaimValidator<Instant>(JwtClaimNames.EXP, Objects::nonNull),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.contains(properties.audience()))));
        // A failed JWKS fetch surfaces as a non-JWT exception, which would bypass the security
        // failure handler; as a JwtException it becomes 503 auth-unavailable (same as the services).
        return token -> decoder.decode(token).onErrorMap(e -> !(e instanceof JwtException),
                e -> new JwtException("JWKS unavailable", e));
    }
}
