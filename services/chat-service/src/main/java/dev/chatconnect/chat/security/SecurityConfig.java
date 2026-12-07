package dev.chatconnect.chat.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * chat-service re-validates every JWT itself (I13: the gateway is the first filter, not the only
 * one). Public: ping. Every other /api/** needs a valid token; conversation-level authz arrives
 * with conversations (P3). Non-API paths fall through (health only; the rest 404).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableMethodSecurity
class SecurityConfig {

    /** One definition, used for both permitAll and the bearer resolver, so the two can't drift. */
    static final RequestMatcher PUBLIC = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/api/chat/v1/ping");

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
                        .accessDeniedHandler(problems)
                        .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                            @Override
                            public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                                filter.setAuthenticationFailureHandler(problems::onAuthenticationFailure);
                                return filter;
                            }
                        }))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems));
        return http.build();
    }

    /**
     * permitAll only skips authorization: the bearer filter would still decode any Authorization
     * header and reject a stale token before the endpoint runs (REVIEW P2). Public endpoints ignore it.
     */
    static BearerTokenResolver ignoringPublicEndpoints() {
        DefaultBearerTokenResolver standard = new DefaultBearerTokenResolver();
        return request -> PUBLIC.matches(request) ? null : standard.resolve(request);
    }

    @Bean
    JwtDecoder jwtDecoder(ChatSecurityProperties properties) {
        CooldownJwkSource jwks = CooldownJwkSource.remote(properties.jwksUri(), properties.jwksConnectTimeout(),
                properties.jwksReadTimeout(), properties.jwksCacheTtl(), properties.jwksRefetchCooldown(),
                properties.jwksMaxStale());
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, jwks)); // RS256 only
        processor.setJWTClaimsSetVerifier((claims, context) -> { }); // claims: Spring's validators below
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(processor);
        decoder.setJwtValidator(JwtVerification.validator(properties.issuer(), properties.audience()));
        return decoder;
    }
}
