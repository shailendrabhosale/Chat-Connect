package dev.chatconnect.gateway.error;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.PortUnreachableException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.ErrorResponse;

/**
 * Maps a failure inside the gateway to the status and RFC 7807 problem type the client sees
 * (ADR-023). The error handler and the access log both use it, so whenever the gateway renders
 * the error, the logged status equals the returned one. (Once the response is committed, the
 * client already has the downstream's status, and the access log records that instead.)
 *
 * @param upstream true when the cause is a downstream service, not the gateway itself
 */
public record GatewayProblem(HttpStatusCode status, String slug, String title, boolean upstream) {

    public static final String TYPE_PREFIX = "urn:chatconnect:problem:";
    private static final int MAX_CAUSE_DEPTH = 10;

    static final GatewayProblem UPSTREAM_UNAVAILABLE = new GatewayProblem(
            HttpStatus.SERVICE_UNAVAILABLE, "upstream-unavailable", "Upstream service unavailable", true);
    static final GatewayProblem UPSTREAM_TIMEOUT = new GatewayProblem(
            HttpStatus.GATEWAY_TIMEOUT, "upstream-timeout", "Upstream service timed out", true);
    static final GatewayProblem UPSTREAM_BAD_RESPONSE = new GatewayProblem(
            HttpStatus.BAD_GATEWAY, "upstream-bad-response", "Upstream service closed the connection", true);
    static final GatewayProblem INTERNAL = new GatewayProblem(
            HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "Internal error", false);

    /**
     * Precedence: an unreachable upstream anywhere in the cause chain, then a status the framework
     * chose on purpose (response timeout, no route), then any other I/O failure, then a gateway bug.
     */
    public static GatewayProblem of(Throwable error) {
        // Never got a connection: refused, connect timeout (Netty's ConnectTimeoutException is a
        // ConnectException), no route / port unreachable (e.g. the WSL IP changed), or the name no
        // longer resolves (Docker DNS drops a stopped container's hostname).
        if (anyCause(error, c -> c instanceof ConnectException || c instanceof NoRouteToHostException
                || c instanceof PortUnreachableException || c instanceof UnknownHostException)) {
            return UPSTREAM_UNAVAILABLE;
        }
        if (error instanceof ErrorResponse response) {
            HttpStatusCode status = response.getStatusCode();
            if (status.value() == HttpStatus.GATEWAY_TIMEOUT.value()) {
                return UPSTREAM_TIMEOUT; // gateway response-timeout elapsed
            }
            return generic(status);
        }
        // Connected, but the exchange broke: premature close, connection reset by peer, broken pipe.
        // An inbound client's I/O failure only happens after commit, when nothing is rendered.
        if (anyCause(error, IOException.class::isInstance)) {
            return UPSTREAM_BAD_RESPONSE;
        }
        return INTERNAL;
    }

    private static boolean anyCause(Throwable error, Predicate<Throwable> match) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++, cause = cause.getCause()) {
            if (match.test(cause)) {
                return true;
            }
        }
        return false;
    }

    private static GatewayProblem generic(HttpStatusCode status) {
        HttpStatus known = HttpStatus.resolve(status.value());
        String slug = known == null ? "http-" + status.value() : known.name().toLowerCase(Locale.ROOT).replace('_', '-');
        String title = known == null ? "HTTP " + status.value() : known.getReasonPhrase();
        return new GatewayProblem(status, slug, title, false);
    }

    public String type() {
        return TYPE_PREFIX + slug;
    }
}
