package dev.chatconnect.auth.session;

import dev.chatconnect.auth.account.TokenResponse;
import dev.chatconnect.auth.token.AccessTokenIssuer;
import dev.chatconnect.auth.user.UserRepository;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** POST rotates the refresh cookie and returns a new access token; DELETE is logout (ADR-006). */
@RestController
class RefreshController {

    private final RefreshTokens refreshTokens;
    private final RefreshCookie cookie;
    private final AccessTokenIssuer accessTokens;
    private final UserRepository users;

    RefreshController(RefreshTokens refreshTokens, RefreshCookie cookie, AccessTokenIssuer accessTokens, UserRepository users) {
        this.refreshTokens = refreshTokens;
        this.cookie = cookie;
        this.accessTokens = accessTokens;
        this.users = users;
    }

    @PostMapping(RefreshCookie.PATH)
    ResponseEntity<TokenResponse> refresh(@CookieValue(name = RefreshCookie.NAME, required = false) String token) {
        RefreshTokens.Rotation rotation = refreshTokens.rotate(token);
        var user = users.findById(rotation.userId()).orElseThrow(InvalidRefreshTokenException::new);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie.of(rotation.token()).toString())
                .body(TokenResponse.of(accessTokens.issue(user)));
    }

    @DeleteMapping(RefreshCookie.PATH)
    ResponseEntity<Void> logout(@CookieValue(name = RefreshCookie.NAME, required = false) String token) {
        refreshTokens.revokeFamily(token);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie.cleared().toString()).build();
    }
}
