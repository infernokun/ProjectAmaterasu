package com.infernokun.amaterasu.services.metrics;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When each signed-in account last sent an API request, kept in memory only. The web app calls the API while a player
 * works (questions, answers, copy status, token refresh), so a request in the last few minutes means someone is there;
 * an idle open tab is not counted. Runs after Spring Security, which has read the access token by then.
 */
@Component
public class PlayerActivity extends OncePerRequestFilter {
    public static final Duration WINDOW = Duration.ofMinutes(5);

    private record Seen(Instant at, String role) {
    }

    private final Map<String, Seen> lastSeen = new ConcurrentHashMap<>();
    private final Clock clock;

    public PlayerActivity() {
        this(Clock.systemUTC());
    }

    PlayerActivity(Clock clock) {
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken token && token.isAuthenticated()) {
            Object roles = token.getToken().getClaims().get("roles");
            seen(token.getName(), roles != null ? roles.toString() : "");
        }
        chain.doFilter(request, response);
    }

    void seen(String userId, String role) {
        lastSeen.put(userId, new Seen(clock.instant(), role));
    }

    /** Accounts seen within the window, by role; older entries are dropped on the way. */
    public Map<String, Long> activeByRole() {
        Instant since = clock.instant().minus(WINDOW);
        lastSeen.values().removeIf(seen -> seen.at().isBefore(since));
        Map<String, Long> byRole = new TreeMap<>();
        lastSeen.values().forEach(seen -> byRole.merge(seen.role(), 1L, Long::sum));
        return byRole;
    }
}
