package com.plass.config;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.plass.user.Role;
import com.plass.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The admin guard without Spring: every non-ADMIN path denies, and the DB is only asked after the token check. */
class AdminAuthorizationManagerTest {

    private final UserRepository users = mock(UserRepository.class);
    private final AdminAuthorizationManager manager = new AdminAuthorizationManager(users);

    private static JwtAuthenticationToken jwt(String subject, String role) {
        Jwt token = Jwt.withTokenValue("t").header("alg", "HS256").subject(subject)
                .issuedAt(Instant.parse("2030-01-01T00:00:00Z")).expiresAt(Instant.parse("2030-01-01T08:00:00Z"))
                .claim("roles", List.of(role)).build();
        return new JwtAuthenticationToken(token, AuthorityUtils.createAuthorityList("ROLE_" + role), subject);
    }

    private boolean granted(Authentication authentication) {
        Supplier<Authentication> supplier = () -> authentication;
        return manager.authorize(supplier, null).isGranted();
    }

    @Test
    void grantsAnAdminTokenWhenTheDatabaseStillSaysAdmin() {
        when(users.findRoleById(7L)).thenReturn(Optional.of(Role.ADMIN));

        assertThat(granted(jwt("7", "ADMIN"))).isTrue();
    }

    @Test
    void deniesAnAdminTokenWhenTheDatabaseSaysUser() {
        when(users.findRoleById(7L)).thenReturn(Optional.of(Role.USER));

        assertThat(granted(jwt("7", "ADMIN"))).isFalse();
    }

    @Test
    void deniesAnAdminTokenWhenTheUserNoLongerExists() {
        when(users.findRoleById(7L)).thenReturn(Optional.empty());

        assertThat(granted(jwt("7", "ADMIN"))).isFalse();
    }

    @Test
    void deniesAndDoesNotThrowWhenTheDatabaseFails() {
        when(users.findRoleById(7L)).thenThrow(new DataAccessResourceFailureException("db down"));

        assertThat(granted(jwt("7", "ADMIN"))).isFalse();
    }

    @Test
    void aUserTokenIsDeniedWithoutAskingTheDatabase() {
        assertThat(granted(jwt("7", "USER"))).isFalse();

        verifyNoInteractions(users);
    }

    @Test
    void anAnonymousRequestIsDeniedWithoutAskingTheDatabase() {
        Authentication anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));

        assertThat(granted(anonymous)).isFalse();
        verifyNoInteractions(users);
    }

    @Test
    void anUnauthenticatedTokenIsDeniedWithoutAskingTheDatabase() {
        assertThat(granted(new UsernamePasswordAuthenticationToken("u", "p"))).isFalse();

        verifyNoInteractions(users);
    }

    @Test
    void aNonNumericSubjectIsDeniedEvenWithTheAdminRole() {
        assertThat(granted(jwt("not-a-number", "ADMIN"))).isFalse();

        verifyNoInteractions(users);
    }

    @Test
    void aNonJwtAuthenticationWithTheAdminRoleIsDenied() {
        Authentication other = UsernamePasswordAuthenticationToken.authenticated("7", "p",
                AuthorityUtils.createAuthorityList("ROLE_ADMIN"));

        assertThat(granted(other)).isFalse();
        verifyNoInteractions(users);
    }

    @Test
    void looksTheRoleUpByTheNumericSubject() {
        when(users.findRoleById(42L)).thenReturn(Optional.of(Role.ADMIN));

        granted(jwt("42", "ADMIN"));

        verify(users).findRoleById(42L);
    }
}
