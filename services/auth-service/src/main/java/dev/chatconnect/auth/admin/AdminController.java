package dev.chatconnect.auth.admin;

import dev.chatconnect.auth.user.UserRepository;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Admin-only endpoints (ADR-027): authorization at the owning service, per endpoint. */
@RestController
class AdminController {

    record Stats(long users) {
    }

    private final UserRepository users;

    AdminController(UserRepository users) {
        this.users = users;
    }

    @GetMapping("/api/auth/v1/admin/stats")
    @PreAuthorize("hasRole('ADMIN')")
    Stats stats() {
        return new Stats(users.count());
    }
}
