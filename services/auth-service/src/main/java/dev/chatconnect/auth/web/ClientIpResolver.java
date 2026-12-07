package dev.chatconnect.auth.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The client IP for IP-keyed logic (DEBT-5, ADR-026). Every trusted proxy appends the address it
 * saw to X-Forwarded-For, so the client is the entry {@code trustedHops} positions from the right.
 * Anything to the left was supplied by the client and is ignored. Without the header (direct
 * call, e.g. from the IDE), the socket address is used.
 */
@Component
public class ClientIpResolver {

    private final int trustedHops;

    public ClientIpResolver(@Value("${auth.trusted-proxy-hops:1}") int trustedHops) {
        this.trustedHops = trustedHops;
    }

    public String resolve(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (trustedHops <= 0 || forwarded == null || forwarded.isBlank()) {
            return request.getRemoteAddr();
        }
        String[] hops = forwarded.split(",");
        int index = hops.length - trustedHops;
        return index >= 0 ? hops[index].trim() : request.getRemoteAddr();
    }
}
