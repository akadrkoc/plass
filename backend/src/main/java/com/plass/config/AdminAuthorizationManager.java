package com.plass.config;

import java.util.Optional;
import java.util.function.Supplier;

import com.plass.user.Role;
import com.plass.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authorization.AuthorityAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/**
 * Guards /api/admin/**. The token TTL stays 8h and the "roles" claim is trusted on normal routes, but here
 * the role is re-read from the database on every request, so a demoted or deleted admin loses access at
 * once instead of at token expiry. The token check runs first, so USER and anonymous requests never hit
 * the DB. A token that says USER is never upgraded by the DB (a promotion takes effect at next login).
 * Any failure (bad subject, missing user, DB error) denies with the same 403, and nothing is thrown.
 * The tiny gap between this check and the controller is accepted. Any future admin endpoint must live
 * under /api/admin/** and must not read the roles claim directly.
 */
@Component
public class AdminAuthorizationManager implements AuthorizationManager<RequestAuthorizationContext> {

    private static final Logger log = LoggerFactory.getLogger(AdminAuthorizationManager.class);

    private final UserRepository users;
    private final AuthorityAuthorizationManager<RequestAuthorizationContext> tokenHasAdminRole =
            AuthorityAuthorizationManager.hasRole("ADMIN");

    public AdminAuthorizationManager(UserRepository users) {
        this.users = users;
    }

    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
                                         RequestAuthorizationContext context) {
        AuthorizationResult tokenCheck = tokenHasAdminRole.authorize(authentication, context);
        if (tokenCheck == null || !tokenCheck.isGranted()) {
            return new AuthorizationDecision(false);
        }
        if (!(authentication.get() instanceof JwtAuthenticationToken jwtAuth)) {
            return new AuthorizationDecision(false);
        }
        String subject = jwtAuth.getToken().getSubject();
        long userId;
        try {
            userId = Long.parseLong(subject);
        } catch (NumberFormatException e) {
            return new AuthorizationDecision(false);
        }
        try {
            return new AuthorizationDecision(users.findRoleById(userId).equals(Optional.of(Role.ADMIN)));
        } catch (RuntimeException e) {
            // Fail closed; log the id and exception type only, never the token.
            log.warn("Admin role lookup failed for user {}: {}", userId, e.getClass().getSimpleName());
            return new AuthorizationDecision(false);
        }
    }
}
