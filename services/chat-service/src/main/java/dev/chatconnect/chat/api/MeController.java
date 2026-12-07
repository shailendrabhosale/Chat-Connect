package dev.chatconnect.chat.api;

import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Who chat-service thinks the caller is, straight from the token it verified itself (I13). */
@RestController
class MeController {

    record Me(String userId, List<String> roles) {
    }

    @GetMapping("/api/chat/v1/me")
    Me me(@AuthenticationPrincipal Jwt jwt) {
        return new Me(jwt.getSubject(), jwt.getClaimAsStringList("roles"));
    }
}
