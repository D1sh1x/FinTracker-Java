package app.fintracker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class DemoAccess extends OncePerRequestFilter {
    private static final String COOKIE = "__Host-fintracker-demo";
    private static final Set<String> LANDING = Set.of("/demo.html", "/demo-access.js");
    private final String key;
    private final String cookie;

    DemoAccess(Environment environment) {
        this.key = environment.getProperty("FINTRACK_DEMO_ACCESS_KEY", "");
        if (!key.isEmpty() && !key.matches("[0-9a-f]{48,128}")) {
            throw new IllegalArgumentException("FINTRACK_DEMO_ACCESS_KEY must contain at least 48 lowercase hex digits");
        }
        this.cookie = key.isEmpty() ? "" : TransactionApi.sha256("fintracker-demo-session:" + key);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return key.isEmpty();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "frame-ancestors 'none'");
        if ("GET".equals(request.getMethod()) && "/demo".equals(path)) {
            request.getRequestDispatcher("/demo.html").forward(request, response);
        } else if ("POST".equals(request.getMethod()) && "/demo/session".equals(path)) {
            start(request, response);
        } else if (LANDING.contains(path) || path.equals("/health/live") || path.equals("/health/ready")
                || authenticated(request.getCookies())) {
            chain.doFilter(request, response);
        } else if ("GET".equals(request.getMethod()) && "/".equals(path)) {
            response.setStatus(HttpServletResponse.SC_SEE_OTHER);
            response.setHeader(HttpHeaders.LOCATION, "/demo");
        } else {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        }
    }

    private void start(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!"text/plain".equals(request.getContentType())) {
            response.setStatus(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
            return;
        }
        byte[] supplied = request.getInputStream().readNBytes(129);
        if (!MessageDigest.isEqual(key.getBytes(StandardCharsets.US_ASCII), supplied)) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, cookie)
                .httpOnly(true).secure(true).sameSite("Strict").path("/").maxAge(Duration.ofDays(1)).build().toString());
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    private boolean authenticated(Cookie[] cookies) {
        return cookies != null && Arrays.stream(cookies)
                .anyMatch(value -> COOKIE.equals(value.getName())
                        && MessageDigest.isEqual(cookie.getBytes(StandardCharsets.US_ASCII),
                        value.getValue().getBytes(StandardCharsets.US_ASCII)));
    }
}
