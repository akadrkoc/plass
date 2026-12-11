package com.plass.auth;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import com.plass.user.User;
import com.plass.user.UserRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.exception.ConstraintViolationException.ConstraintKind;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthServiceTest {

    private static DataIntegrityViolationException violation(String constraintName) {
        return new DataIntegrityViolationException("duplicate",
                new ConstraintViolationException("duplicate", new SQLException("x"), "insert", ConstraintKind.UNIQUE,
                        constraintName));
    }

    @Test
    void theEmailConstraintIsRecognisedWhateverTheCaseOrQualification() {
        assertThat(AuthService.isEmailUniqueViolation(violation("uk_users_email"))).isTrue();
        assertThat(AuthService.isEmailUniqueViolation(violation("UK_USERS_EMAIL"))).isTrue();
        assertThat(AuthService.isEmailUniqueViolation(violation("public.uk_users_email"))).isTrue();
    }

    @Test
    void anotherConstraintIsNotAnEmailViolation() {
        assertThat(AuthService.isEmailUniqueViolation(violation("uk_something_else"))).isFalse();
    }

    @Test
    void aViolationWithoutAConstraintNameIsNotAnEmailViolation() {
        assertThat(AuthService.isEmailUniqueViolation(violation(null))).isFalse();
    }

    @Test
    void aCauseChainWithoutAConstraintViolationIsNotAnEmailViolation() {
        DataIntegrityViolationException plain = new DataIntegrityViolationException("boom",
                new RuntimeException("uk_users_email", new SQLException("uk_users_email")));

        assertThat(AuthService.isEmailUniqueViolation(plain)).isFalse();
    }

    @Test
    void registerRethrowsAnIntegrityViolationThatIsNotTheEmailConstraint() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(anyString())).thenReturn("hash");
        when(users.existsByEmail(anyString())).thenReturn(false);
        DataIntegrityViolationException other = violation("fk_something");
        when(users.saveAndFlush(any(User.class))).thenThrow(other);
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        AuthService service = new AuthService(users, encoder, mock(TokenService.class), clock,
                new LoginThrottle(new LoginThrottleProperties(5, java.time.Duration.ofMinutes(15), 100_000), clock));

        assertThatThrownBy(() -> service.register(new RegisterRequest("Ada Lovelace", "ada@test.dev", "Secret123")))
                .isSameAs(other);
    }
}
