package com.plass.admin;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import com.plass.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every route under /api/admin: no token is 401, a plain USER is 403, and the answer never depends on the
 * request body. The route list is read from the running application, so a new admin endpoint is covered
 * automatically (and a route that is accidentally public fails here).
 */
class AdminRolesApiTest extends IntegrationTest {

    private record Route(HttpMethod method, String path) {
        @Override
        public String toString() {
            return method + " " + path;
        }
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    void theApplicationExposesTheKnownAdminRoutes() {
        // Guards this test against going vacuous if the discovery below ever stops finding routes.
        assertThat(adminRoutes().stream().map(Route::toString)).contains(
                "GET /api/admin/dashboard", "GET /api/admin/events", "POST /api/admin/events",
                "POST /api/admin/events/0/cancel", "GET /api/admin/venues", "POST /api/admin/venues");
    }

    @Test
    void everyAdminRouteAnswers401WithoutAToken() throws Exception {
        List<String> failures = new ArrayList<>();
        for (Route route : adminRoutes()) {
            int status = mvc.perform(request(route)).andReturn().getResponse().getStatus();
            if (status != 401) {
                failures.add(route + " -> " + status);
            }
        }
        assertThat(failures).as("admin routes that did not answer 401 without a token").isEmpty();
    }

    @Test
    void everyAdminRouteAnswers403ForAPlainUser() throws Exception {
        String user = data.bearerToken(data.user());
        List<String> failures = new ArrayList<>();
        for (Route route : adminRoutes()) {
            int status = mvc.perform(request(route).header(HttpHeaders.AUTHORIZATION, user))
                    .andReturn().getResponse().getStatus();
            if (status != 403) {
                failures.add(route + " -> " + status);
            }
        }
        assertThat(failures).as("admin routes that did not answer 403 for a USER").isEmpty();
    }

    @Test
    void theRefusalsOnEveryAdminRouteAreProblemJsonWithAStableCode() throws Exception {
        String user = data.bearerToken(data.user());
        List<String> failures = new ArrayList<>();
        for (Route route : adminRoutes()) {
            var anonymous = mvc.perform(request(route)).andReturn().getResponse();
            if (!anonymous.getContentAsString().contains("\"code\":\"UNAUTHORIZED\"")
                    || !String.valueOf(anonymous.getContentType()).startsWith("application/problem+json")
                    || !String.valueOf(anonymous.getHeader(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer")) {
                failures.add(route + " (401) -> " + anonymous.getContentType() + " " + anonymous.getContentAsString());
            }
            var forbidden = mvc.perform(request(route).header(HttpHeaders.AUTHORIZATION, user)).andReturn().getResponse();
            if (!forbidden.getContentAsString().contains("\"code\":\"FORBIDDEN\"")
                    || !String.valueOf(forbidden.getContentType()).startsWith("application/problem+json")) {
                failures.add(route + " (403) -> " + forbidden.getContentType() + " " + forbidden.getContentAsString());
            }
        }
        assertThat(failures).as("admin routes whose refusal is not a coded problem+json").isEmpty();
    }

    @Test
    void anAdminPassesTheRoleCheckOnEveryAdminRoute() throws Exception {
        String admin = data.bearerToken(data.admin());
        List<String> failures = new ArrayList<>();
        for (Route route : adminRoutes()) {
            int status = mvc.perform(request(route).header(HttpHeaders.AUTHORIZATION, admin))
                    .andReturn().getResponse().getStatus();
            // Whatever the handler then says (400 for an empty body, 404 for event 0 ...), it is not a security answer.
            if (status == 401 || status == 403) {
                failures.add(route + " -> " + status);
            }
        }
        assertThat(failures).as("admin routes that refused an ADMIN").isEmpty();
    }

    @Test
    void anAdminCanReadTheDashboardTheEventListAndTheVenueList() throws Exception {
        String admin = data.bearerToken(data.admin());
        for (String path : List.of("/api/admin/dashboard", "/api/admin/events", "/api/admin/venues")) {
            assertThat(mvc.perform(MockMvcRequestBuilders.get(path).header(HttpHeaders.AUTHORIZATION, admin))
                    .andReturn().getResponse().getStatus()).as(path).isEqualTo(200);
        }
    }

    private MockHttpServletRequestBuilder request(Route route) {
        return MockMvcRequestBuilders.request(route.method(), route.path())
                .contentType(MediaType.APPLICATION_JSON).content("{}");
    }

    /** Method + path of every handler mapped under /api/admin; {id}-style variables become 0, an id that never exists, so an ADMIN can never change real data. */
    private List<Route> adminRoutes() {
        Set<String> seen = new TreeSet<>();
        List<Route> routes = new ArrayList<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            if (info.getPathPatternsCondition() == null) {
                continue;
            }
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                if (!pattern.startsWith("/api/admin")) {
                    continue;
                }
                // A mapping without a declared method answers every method: check it as GET.
                List<String> methods = info.getMethodsCondition().getMethods().isEmpty()
                        ? List.of("GET")
                        : info.getMethodsCondition().getMethods().stream().map(Enum::name).toList();
                for (String method : methods) {
                    Route route = new Route(HttpMethod.valueOf(method), pattern.replaceAll("\\{[^/]+}", "0"));
                    if (seen.add(route.toString())) {
                        routes.add(route);
                    }
                }
            }
        }
        return routes;
    }
}
