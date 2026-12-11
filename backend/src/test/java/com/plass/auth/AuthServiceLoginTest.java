package com.plass.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import com.plass.common.ApiException;
import com.plass.common.RateLimitedException;
import com.plass.user.Role;
import com.plass.user.User;
import com.plass.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How login uses the throttle and the password encoder. The service is built by Mockito from whatever
 * constructor it has, so these tests do not depend on the exact wiring.
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceLoginTest {

    @Mock
    private UserRepository users;
    @Mock
    private PasswordEncoder encoder;
    @Mock
    private TokenService tokens;
    @Mock
    private Clock clock;
    /** A mock answers Optional.empty() (= allowed) unless a test says otherwise. */
    @Mock
    private LoginThrottle throttle;

    @InjectMocks
    private AuthService service;

    private User ada;

    @BeforeEach
    void setUp() {
        ada = new User("a@x.no", "stored-hash", "Ada", Role.USER, Instant.parse("2026-01-01T00:00:00Z"));
    }

    @Test
    void aThrottledLoginIsRefusedWithoutCheckingThePassword() {
        when(throttle.tryAcquire("a@x.no")).thenReturn(Optional.of(Duration.ofSeconds(42)));

        assertThatThrownBy(() -> service.login(new LoginRequest("a@x.no", "Password1")))
                .isInstanceOfSatisfying(RateLimitedException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("LOGIN_THROTTLED");
                    assertThat(ex.getRetryAfterSeconds()).isEqualTo(42);
                });

        verify(encoder, never()).matches(any(), any());
    }

    @Test
    void anUnknownEmailStillCostsExactlyOnePasswordCheckAgainstADummyHash() {
        when(users.findByEmail("nobody@x.no")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.login(new LoginRequest("nobody@x.no", "Password1")))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("BAD_CREDENTIALS"));

        verify(throttle).tryAcquire("nobody@x.no");
        verify(encoder, times(1)).matches(eq("Password1"), any());
    }

    @Test
    void aWrongPasswordIsCheckedOnceAgainstTheStoredHash() {
        when(users.findByEmail("a@x.no")).thenReturn(Optional.of(ada));
        when(encoder.matches("wrong", "stored-hash")).thenReturn(false);

        assertThatThrownBy(() -> service.login(new LoginRequest("a@x.no", "wrong")))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("BAD_CREDENTIALS"));

        verify(throttle).tryAcquire("a@x.no");
        verify(encoder, times(1)).matches(anyString(), any());
        verify(throttle, never()).reset(any());
    }

    @Test
    void aSuccessfulLoginResetsTheFailuresOfThatEmail() {
        when(users.findByEmail("a@x.no")).thenReturn(Optional.of(ada));
        when(encoder.matches("Password1", "stored-hash")).thenReturn(true);
        when(tokens.issue(ada)).thenReturn(new TokenService.IssuedToken("jwt", Instant.parse("2026-01-01T08:00:00Z")));

        assertThat(service.login(new LoginRequest("a@x.no", "Password1")).token()).isEqualTo("jwt");

        verify(throttle).reset("a@x.no");
    }

    @Test
    void emailsDifferingOnlyInCaseAndSurroundingSpacesShareOneThrottleKey() {
        when(users.findByEmail(anyString())).thenReturn(Optional.empty());

        for (String email : new String[] {" A@x.no ", "a@x.no", "A@X.NO"}) {
            assertThatThrownBy(() -> service.login(new LoginRequest(email, "Password1")))
                    .isInstanceOf(ApiException.class);
        }

        verify(throttle, times(3)).tryAcquire("a@x.no");
        verify(throttle, never()).tryAcquire(" A@x.no ");
    }
}
