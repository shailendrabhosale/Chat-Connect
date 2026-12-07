package dev.chatconnect.auth.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** DEBT-5: only the entry appended by the trusted proxies counts; client-supplied entries never do. */
class ClientIpResolverTest {

    private static MockHttpServletRequest request(String xff) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("172.19.0.5"); // the gateway container
        if (xff != null) {
            request.addHeader("X-Forwarded-For", xff);
        }
        return request;
    }

    @Test
    void oneTrustedHopUsesTheRightmostEntry() {
        assertThat(new ClientIpResolver(1).resolve(request("6.6.6.6, 203.0.113.7"))).isEqualTo("203.0.113.7");
    }

    @Test
    void twoTrustedHopsSkipTheProxyAddedByTheSecondHop() {
        // Caddy appended the client, then the gateway appended Caddy (P6).
        assertThat(new ClientIpResolver(2).resolve(request("6.6.6.6, 203.0.113.7, 10.0.0.2"))).isEqualTo("203.0.113.7");
    }

    @Test
    void withoutTheHeaderTheSocketAddressIsUsed() {
        assertThat(new ClientIpResolver(1).resolve(request(null))).isEqualTo("172.19.0.5");
    }

    @Test
    void fewerEntriesThanTrustedHopsFallsBackToTheSocket() {
        assertThat(new ClientIpResolver(2).resolve(request("203.0.113.7"))).isEqualTo("172.19.0.5");
    }
}
