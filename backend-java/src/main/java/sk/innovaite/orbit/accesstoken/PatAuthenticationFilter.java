package sk.innovaite.orbit.accesstoken;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Authenticates requests carrying {@code Authorization: Bearer orbpat_...}. Anything else (a JWT,
 * no header) is passed on untouched to the standard JWT resource-server filter.
 *
 * <p>Tokens are accepted from the Authorization header only, never from query parameters, because
 * URLs end up in logs.
 */
@Slf4j
public class PatAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";
    private static final String MDC_USER = "userId";
    private static final String MDC_TOKEN = "tokenId";

    private final AccessTokenService service;
    private final AccessTokenUsageService usage;

    public PatAuthenticationFilter(AccessTokenService service) {
        this(service, AccessTokenUsageService.disabled());
    }

    public PatAuthenticationFilter(AccessTokenService service, AccessTokenUsageService usage) {
        this.service = service;
        this.usage = usage;
    }

    /** Display prefix of a presented token: what the used_denied log line and the journal show. */
    static String displayPrefix(String token) {
        return token.substring(0, Math.min(AccessTokenService.TOKEN_PREFIX.length() + 4, token.length()));
    }

    /** Extract the bearer value if it is one of our tokens, otherwise null. */
    public static String extractToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || header.length() <= BEARER.length()
                || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return null;
        }
        String value = header.substring(BEARER.length()).trim();
        return AccessTokenService.isToken(value) ? value : null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = extractToken(request);
        if (token == null) {
            chain.doFilter(request, response);
            return;
        }
        Optional<AccessTokenRecord> record;
        try {
            record = service.authenticate(token);
        } catch (AccessTokenException e) {
            // The store is down: tell the client to retry later instead of rejecting a possibly good token.
            log.error("access_token.store_unavailable path={}", request.getRequestURI());
            writeUnavailable(response);
            return;
        }
        if (record.isEmpty()) {
            // Log the display prefix only, so a log reader cannot reconstruct a token.
            String prefix = displayPrefix(token);
            log.warn("access_token.used_denied prefix={} path={}", prefix, request.getRequestURI());
            usage.recordDenied(prefix, request.getMethod(), request.getRequestURI());
            writeUnauthorized(response);
            return;
        }
        AccessTokenRecord r = record.get();
        PatAuthenticationToken authentication = new PatAuthenticationToken(
                new PatAuthenticationToken.PatPrincipal(r.getId(), r.getOwnerSub(), r.getOwnerUsername()),
                AccessTokenService.parseScopes(r.getScopes()));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        MDC.put(MDC_USER, r.getOwnerSub());
        MDC.put(MDC_TOKEN, r.getId());
        int status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            // Journal the final outcome (an exception escaping the chain counts as 500). Fail-open.
            usage.recordAuthenticated(r, request.getMethod(), request.getRequestURI(), status);
            MDC.remove(MDC_USER);
            MDC.remove(MDC_TOKEN);
            SecurityContextHolder.clearContext();
        }
    }

    private static void writeUnavailable(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader(HttpHeaders.RETRY_AFTER, "30");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"unavailable\",\"message\":\"Access token store is unavailable, try again later\"}");
    }

    private static void writeUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"Invalid or expired access token\"}");
    }
}
