package dev.chatconnect.auth.account;

import dev.chatconnect.auth.throttle.LoginThrottle;
import dev.chatconnect.auth.user.UserRepository;
import dev.chatconnect.auth.user.UserRepository.Credentials;
import dev.chatconnect.auth.user.UserRepository.User;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AccountService {

    static final int BCRYPT_MAX_BYTES = 72;

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final LoginThrottle throttle;
    /** Compared against for unknown emails, so both 401 paths cost one BCrypt check. */
    private final String dummyHash;

    public AccountService(UserRepository users, PasswordEncoder encoder, LoginThrottle throttle) {
        this.users = users;
        this.encoder = encoder;
        this.throttle = throttle;
        this.dummyHash = encoder.encode("timing-equaliser-not-a-real-password");
    }

    public User register(String email, String password) {
        try {
            return users.create(email, encoder.encode(password));
        } catch (DuplicateKeyException taken) {
            throw new EmailTakenException();
        }
    }

    /** Caller has already counted the request against the client IP. */
    public User login(String email, String password) {
        String key = UserRepository.normalize(email);
        throttle.checkEmail(key);
        Optional<Credentials> credentials = users.findCredentials(key);
        boolean matches = password.getBytes(StandardCharsets.UTF_8).length <= BCRYPT_MAX_BYTES
                && encoder.matches(password, credentials.map(Credentials::passwordHash).orElse(dummyHash));
        if (!matches || credentials.isEmpty()) {
            throttle.recordFailure(key);
            throw new InvalidCredentialsException();
        }
        throttle.reset(key);
        return credentials.get().user();
    }
}
