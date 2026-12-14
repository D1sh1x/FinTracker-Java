package app.fintracker;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DemoAccessTest {
    private static final String KEY = "c1".repeat(32);
    private final DemoAccess gate = new DemoAccess(new MockEnvironment().withProperty("FINTRACK_DEMO_ACCESS_KEY", KEY));

    @Test
    void protectedApiRequiresSession() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/profiles");
        var response = new MockHttpServletResponse();
        var downstream = new MockFilterChain();
        gate.doFilter(request, response, downstream);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(downstream.getRequest()).isNull();
    }

    @Test
    void invitationCreatesSecureCookieAndGrantsApiAccess() throws Exception {
        var login = new MockHttpServletRequest("POST", "/demo/session");
        login.setContentType("text/plain");
        login.setContent(KEY.getBytes(StandardCharsets.US_ASCII));
        var response = new MockHttpServletResponse();
        gate.doFilter(login, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(204);
        String header = response.getHeader("Set-Cookie");
        assertThat(header).contains("__Host-fintracker-demo=", "Secure", "HttpOnly", "SameSite=Strict").doesNotContain(KEY);
        String[] parts = header.split(";", 2)[0].split("=", 2);
        var request = new MockHttpServletRequest("GET", "/api/v1/profiles");
        request.setCookies(new Cookie(parts[0], parts[1]));
        var downstream = new MockFilterChain();
        gate.doFilter(request, new MockHttpServletResponse(), downstream);
        assertThat(downstream.getRequest()).isSameAs(request);
    }
}
