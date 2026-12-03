package com.plass.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;

import com.plass.common.ApiException;
import com.plass.user.Role;
import com.plass.user.User;
import com.plass.user.UserRepository;
import com.plass.user.UserResponse;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokenService;
    private final Clock clock;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder,
            TokenService tokenService, Clock clock) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.clock = clock;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String email = normalizeEmail(request.email());
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists");
        }
        User user;
        try {
            // saveAndFlush keeps a concurrent-duplicate violation inside this try even if the ID strategy
            // stops inserting immediately (IDENTITY does today). The exception passing through the
            // repository proxy marks the tx rollback-only; we throw ApiException (or rethrow), so this
            // transaction rolls back and the client gets 409 (no UnexpectedRollbackException at commit).
            user = userRepository.saveAndFlush(new User(
                    email,
                    passwordEncoder.encode(request.password()),
                    request.fullName().trim(),
                    Role.USER,
                    Instant.now(clock)));
        } catch (DataIntegrityViolationException e) {
            if (isEmailUniqueViolation(e)) {
                throw ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists");
            }
            throw e;
        }
        return toAuthResponse(user);
    }

    /** True only for the unique email constraint (uk_users_email); Postgres may qualify or re-case the name. */
    static boolean isEmailUniqueViolation(DataIntegrityViolationException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException cve && cve.getConstraintName() != null
                    && cve.getConstraintName().toLowerCase(Locale.ROOT).contains("uk_users_email")) {
                return true;
            }
        }
        return false;
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        // Same error for "unknown email" and "wrong password" so attackers can't probe for accounts.
        User user = userRepository.findByEmailIgnoreCase(normalizeEmail(request.email()))
                .filter(candidate -> passwordEncoder.matches(request.password(), candidate.getPasswordHash()))
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS",
                        "Invalid email or password"));
        return toAuthResponse(user);
    }

    @Transactional(readOnly = true)
    public UserResponse currentUser(Long userId) {
        return userRepository.findById(userId)
                .map(UserResponse::from)
                .orElseThrow(() -> ApiException.notFound("User", userId));
    }

    private AuthResponse toAuthResponse(User user) {
        TokenService.IssuedToken token = tokenService.issue(user);
        return new AuthResponse(token.value(), token.expiresAt(), UserResponse.from(user));
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
