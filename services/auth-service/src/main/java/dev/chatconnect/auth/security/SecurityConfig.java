package dev.chatconnect.auth.security;

import dev.chatconnect.auth.token.JwtProperties;
import dev.chatconnect.auth.token.SigningKey;
import com.nimbusds.jose.JOSEException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * auth-service as a resource server (ADR-027, I13). Public: register, login, refresh (cookie-
 * authenticated, ADR-006), JWKS, ping. Every other /api/** needs a valid JWT; roles are checked at
 * the endpoint (@PreAuthorize). Non-API paths fall through (only health is exposed; the rest 404).
 * Verifies with its own public key: no HTTP call to itself. Stateless; CSRF off (bearer tokens;
 * the refresh cookie relies on SameSite=Strict until P21).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET) // non-web test contexts have no HttpSecurity
@EnableMethodSecurity
class SecurityConfig {

    private static final PathPatternRequestMatcher.Builder PATHS = PathPatternRequestMatcher.withDefaults();

    /** One definition, used for both permitAll and the bearer resolver, so the two can't drift. */
    static final RequestMatcher PUBLIC = new OrRequestMatcher(
            PATHS.matcher(HttpMethod.POST, "/api/auth/v1/register"),
            PATHS.matcher(HttpMethod.POST, "/api/auth/v1/login"),
            PATHS.matcher("/api/auth/v1/refresh"), // POST rotate, DELETE logout: cookie-authenticated (ADR-006)
            PATHS.matcher(HttpMethod.GET, "/api/auth/v1/jwks.json"),
            PATHS.matcher(HttpMethod.GET, "/api/auth/v1/ping"));

    @Bean
    SecurityFilterChain api(HttpSecurity http, SecurityProblems problems) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(PUBLIC).permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .oauth2ResourceServer(o -> o
                        .bearerTokenResolver(ignoringPublicEndpoints())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(JwtVerification.rolesConverter()))
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems));
        return http.build();
    }

    /**
     * permitAll only skips authorization: the bearer filter would still decode any Authorization
     * header and reject a stale token before the endpoint runs (REVIEW P2). The SPA attaching its
     * expired access token to /refresh or /login must not block them.
     */
    static BearerTokenResolver ignoringPublicEndpoints() {
        DefaultBearerTokenResolver standard = new DefaultBearerTokenResolver();
        return request -> PUBLIC.matches(request) ? null : standard.resolve(request);
    }

    @Bean
    JwtDecoder jwtDecoder(SigningKey signingKey, JwtProperties properties) throws JOSEException {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(signingKey.rsaKey().toRSAPublicKey())
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(JwtVerification.validator(properties.issuer(), properties.audience()));
        return decoder;
    }
}
