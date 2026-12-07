package dev.chatconnect.auth.account;

import dev.chatconnect.auth.support.MaxUtf8Bytes;
import dev.chatconnect.auth.throttle.LoginThrottle;
import dev.chatconnect.auth.token.AccessTokenIssuer;
import dev.chatconnect.auth.token.AccessTokenIssuer.AccessToken;
import dev.chatconnect.auth.user.UserRepository.User;
import dev.chatconnect.auth.web.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** P2.C2 register, P2.C3 login → access token (refresh cookie: P2.C4). */
@RestController
@RequestMapping("/api/auth/v1")
class AccountController {

    record RegisterRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 12, message = "must be at least 12 characters")
            @MaxUtf8Bytes(AccountService.BCRYPT_MAX_BYTES) String password) {
    }

    /** No policy checks on login: a policy change must not lock out existing passwords. */
    record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 1024) String password) {
    }

    /** RFC 6749 §5.1 shape; the token is never logged. */
    record TokenResponse(String accessToken, String tokenType, long expiresIn) {

        static TokenResponse of(AccessToken token) {
            return new TokenResponse(token.value(), "Bearer", token.expiresInSeconds());
        }
    }

    record AccountView(UUID id, String email) {

        static AccountView of(User user) {
            return new AccountView(user.id(), user.email());
        }
    }

    private final AccountService accounts;
    private final LoginThrottle throttle;
    private final ClientIpResolver clientIp;
    private final AccessTokenIssuer tokens;

    AccountController(AccountService accounts, LoginThrottle throttle, ClientIpResolver clientIp, AccessTokenIssuer tokens) {
        this.accounts = accounts;
        this.throttle = throttle;
        this.clientIp = clientIp;
        this.tokens = tokens;
    }

    @PostMapping("/register")
    ResponseEntity<AccountView> register(@Valid @RequestBody RegisterRequest body, HttpServletRequest request) {
        throttle.checkIp(clientIp.resolve(request));
        User user = accounts.register(body.email(), body.password());
        return ResponseEntity.created(URI.create("/api/auth/v1/users/" + user.id())).body(AccountView.of(user));
    }

    @PostMapping("/login")
    ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        throttle.checkIp(clientIp.resolve(request));
        AccessToken token = tokens.issue(accounts.login(body.email(), body.password()));
        // RFC 6749 §5.1: token responses must not be cached.
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TokenResponse.of(token));
    }
}
