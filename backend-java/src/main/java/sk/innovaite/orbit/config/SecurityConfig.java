package sk.innovaite.orbit.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import sk.innovaite.orbit.accesstoken.AccessTokenService;
import sk.innovaite.orbit.accesstoken.ManagementAccess;
import sk.innovaite.orbit.accesstoken.AccessTokenUsageService;
import sk.innovaite.orbit.accesstoken.PatAuthenticationFilter;
import sk.innovaite.orbit.accesstoken.ViewAccess;
import org.springframework.util.StringUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Spring Security configuration.
 *
 * <p>Two modes:</p>
 * <ul>
 *   <li><b>Keycloak active</b> (KEYCLOAK_JWK_SET_URI env var is non-empty): our own
 *       {@link JwtDecoder} bean is registered via {@link #jwtDecoder()}, and the JWT
 *       resource server is wired in the filter chain. Management endpoints require the
 *       {@code orbitManagement} realm role; interactive LLM, search and app-log endpoints
 *       require view access. All other endpoints remain public.</li>
 *   <li><b>Local dev / Docker without Keycloak</b> (KEYCLOAK_JWK_SET_URI is empty or
 *       absent): the {@link JwtDecoder} bean is NOT registered (the
 *       {@code @ConditionalOnProperty} on {@link #jwtDecoder()} is not satisfied), and
 *       the Spring Boot {@code OAuth2ResourceServerJwtConfiguration} auto-configuration
 *       is suppressed via {@code spring.autoconfigure.exclude} in
 *       {@code application.yml}. The security filter chain falls through to open mode.</li>
 * </ul>
 *
 * <p>Protected endpoints (require {@code ROLE_orbitManagement}):</p>
 * <ul>
 *   <li>ALL {@code /api/agents/manage/**} — add/edit/delete flows, groups, YAML editor</li>
 *   <li>ALL {@code /api/agents/config/**} — read/write/import/export full agents.yml</li>
 *   <li>ALL {@code /api/monitoring/config/**} — read/write poll intervals</li>
 * </ul>
 * <p>Protected endpoints (require view access: any ORBIT role, or a PAT with {@code view:read};
 * {@code manage:read}/{@code manage:write} imply it):</p>
 * <ul>
 *   <li>{@code POST /api/llm/prompt}, {@code POST /api/llm/prompt/sync} — interactive LLM</li>
 *   <li>{@code /api/incident-search/**} — incident search (SSE, ends in LLM analysis)</li>
 *   <li>{@code /api/orbit-output-search/**} — orbit output search and analyze (SSE)</li>
 *   <li>{@code GET /api/monitoring/loki/logs-for-app} — finite Loki log lines for an app</li>
 *   <li>{@code /api/query/**} — finite JSON query APIs (orbit_llm_logs)</li>
 * </ul>
 * <p>In open mode none of these matchers are registered.</p>
 * <p>The management endpoints also accept a personal access token with a matching scope. The
 * {@code /api/access-tokens/**} endpoints accept a Keycloak login only.</p>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true)
public class SecurityConfig {

    /**
     * Injected from KEYCLOAK_JWK_SET_URI env var (set by Helm when keycloak.enabled=true).
     * Empty string in local dev — disables JWT validation entirely.
     */
    @Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri:}")
    private String jwkSetUri;

    /** Connect/read timeouts (ms) for fetching the Keycloak JWK set. */
    @Value("${orbit.security.jwk-connect-timeout-ms:3000}")
    private int jwkConnectTimeoutMs;

    @Value("${orbit.security.jwk-read-timeout-ms:5000}")
    private int jwkReadTimeoutMs;

    /** Extra CORS origin patterns (comma-separated), from ORBIT_SECURITY_CORS_ALLOWED_ORIGINS. No default. */
    @Value("${orbit.security.cors-allowed-origins:}")
    private String extraCorsOrigins;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           ObjectProvider<AccessTokenService> accessTokenService,
                                           ObjectProvider<AccessTokenUsageService> usageService) throws Exception {
        ManagementAccess managementAccess = new ManagementAccess();
        ViewAccess viewAccess = new ViewAccess();
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session ->
                session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> {
                // ── Always public ─────────────────────────────────────────────────────
                // Swagger UI and OpenAPI spec
                auth.requestMatchers(
                    "/swagger-ui/**",
                    "/swagger-ui.html",
                    "/v3/api-docs/**",
                    "/v3/api-docs"
                ).permitAll();
                // Application health / status
                auth.requestMatchers("/api/status").permitAll();
                // Read-only agent views — home screen data
                auth.requestMatchers(HttpMethod.GET, "/api/agents/executions/**").permitAll();
                auth.requestMatchers(HttpMethod.GET, "/api/agents/flows").permitAll();
                auth.requestMatchers(HttpMethod.GET, "/api/agents/status").permitAll();
                auth.requestMatchers(HttpMethod.GET, "/api/agents/schedule").permitAll();
                auth.requestMatchers(HttpMethod.GET, "/api/agents/flow-stats").permitAll();
                auth.requestMatchers(HttpMethod.GET, "/api/agents/environment-summary").permitAll();

                if (StringUtils.hasText(jwkSetUri)) {
                    // ── Keycloak active: enforce orbitManagement role ──────────────────
                    // Each of these accepts a Keycloak user with the orbitManagement role OR a
                    // personal access token whose scopes cover the HTTP method (ManagementAccess).
                    // Agent management: add/edit/delete flows, groups, YAML editor, test tools
                    auth.requestMatchers("/api/agents/manage/**").access(managementAccess);
                    // Agent config: read/write/import/export full agents.yml
                    auth.requestMatchers("/api/agents/config/**").access(managementAccess);
                    // Monitoring config: read/write poll intervals
                    auth.requestMatchers("/api/monitoring/config/**").access(managementAccess);
                    // Interactive LLM, search and app-log surfaces: any ORBIT role (viewer or better)
                    // or a PAT with view:read (implied by manage:read / manage:write). Rejection
                    // happens here, before a controller or SseEmitter is reached.
                    auth.requestMatchers("/api/llm/prompt", "/api/llm/prompt/sync").access(viewAccess);
                    auth.requestMatchers("/api/incident-search", "/api/incident-search/**").access(viewAccess);
                    auth.requestMatchers("/api/orbit-output-search", "/api/orbit-output-search/**").access(viewAccess);
                    auth.requestMatchers(HttpMethod.GET, "/api/monitoring/loki/logs-for-app").access(viewAccess);
                    // Finite read-query API (orbit logs now, Loki later): same view access, one matcher
                    // for the whole /api/query/** prefix.
                    auth.requestMatchers("/api/query/**").access(viewAccess);
                    // Personal access tokens: Keycloak login only - a token can never manage tokens
                    auth.requestMatchers("/api/access-tokens/**").access((authentication, context) ->
                        new AuthorizationDecision(authentication.get() instanceof JwtAuthenticationToken
                            && authentication.get().isAuthenticated()));
                }
                // ── Everything else — public by decision: monitoring streams, label/tag/index
                // discovery GETs, GET /api/llm/models, agent read views, status. The interactive
                // LLM prompt, incident/orbit-output search and logs-for-app endpoints are
                // protected above (Keycloak mode only).
                auth.anyRequest().permitAll();
            });

        // Only wire the JWT resource server when KEYCLOAK_JWK_SET_URI is non-empty.
        // When empty (local dev / Docker without Keycloak), the JwtDecoder bean is also
        // absent (ConditionalOnProperty on jwtDecoder() below), so there is nothing to
        // wire and the app starts clean in fully-open mode.
        if (StringUtils.hasText(jwkSetUri)) {
            http.oauth2ResourceServer(oauth2 -> oauth2
                .jwt(jwt -> jwt.jwtAuthenticationConverter(keycloakJwtConverter()))
                .bearerTokenResolver(patAwareBearerTokenResolver())
            );
            // Personal access tokens (orbpat_...) are authenticated before the JWT filter runs.
            AccessTokenService tokens = accessTokenService.getIfAvailable();
            if (tokens != null) {
                http.addFilterBefore(new PatAuthenticationFilter(tokens,
                        usageService.getIfAvailable(AccessTokenUsageService::disabled)), BearerTokenAuthenticationFilter.class);
            }
        }

        return http.build();
    }

    /**
     * Default bearer resolution, except that personal access tokens are skipped: they are handled
     * by {@link PatAuthenticationFilter}, and the JWT filter must not try to parse them.
     */
    private BearerTokenResolver patAwareBearerTokenResolver() {
        DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
        return request -> {
            String token = delegate.resolve(request);
            return AccessTokenService.isToken(token) ? null : token;
        };
    }

    /**
     * Registers a {@link JwtDecoder} only when {@code KEYCLOAK_JWK_SET_URI} is set to a
     * non-empty value. This prevents Spring Boot's
     * {@code OAuth2ResourceServerJwtConfiguration} from failing at startup with
     * "jwkSetUri cannot be empty" when the env var is absent (local dev / Docker).
     *
     * <p>The Spring Boot auto-configuration is suppressed via
     * {@code spring.autoconfigure.exclude} in {@code application.yml} so that only this
     * bean is in play.</p>
     */
    /**
     * Only created when KEYCLOAK_JWK_SET_URI resolves to a non-blank string.
     * The SpEL expression evaluates the property at context startup; an empty
     * string (local dev default) makes it falsy so the bean is skipped entirely,
     * preventing the Spring Boot auto-config from failing with
     * "jwkSetUri cannot be empty".
     */
    @Bean
    @ConditionalOnExpression("!'${spring.security.oauth2.resourceserver.jwt.jwk-set-uri:}'.isEmpty()")
    public JwtDecoder jwtDecoder() {
        // Default RestOperations has no timeouts: when Keycloak is unreachable (e.g. blocked by
        // network policy) every authenticated request hangs until the proxy returns a 504.
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(jwkConnectTimeoutMs);
        factory.setReadTimeout(jwkReadTimeoutMs);
        return NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
            .restOperations(new RestTemplate(factory))
            .build();
    }

    /**
     * Converts Keycloak JWT {@code realm_access.roles} into Spring Security
     * {@code GrantedAuthority} objects prefixed with {@code ROLE_}.
     *
     * <p>{@code JwtGrantedAuthoritiesConverter.setAuthoritiesClaimName()} only does
     * flat top-level claim lookup, so "realm_access.roles" (with a dot) would look for
     * a claim literally named that — which does not exist. Instead we extract the nested
     * {@code realm_access} map manually and read its {@code roles} list.</p>
     *
     * <p>This makes {@code hasRole("orbitManagement")} match the Keycloak realm role
     * {@code orbitManagement} embedded in the access token.</p>
     */
    @Bean
    public JwtAuthenticationConverter keycloakJwtConverter() {
        JwtAuthenticationConverter jwtConverter = new JwtAuthenticationConverter();
        jwtConverter.setJwtGrantedAuthoritiesConverter(jwt -> {
            Map<String, Object> realmAccess =
                jwt.getClaimAsMap("realm_access");
            if (realmAccess == null) {
                return Collections.emptyList();
            }
            Object rolesObj = realmAccess.get("roles");
            if (!(rolesObj instanceof List<?> roleList)) {
                return Collections.emptyList();
            }
            Collection<GrantedAuthority> authorities = roleList.stream()
                .filter(String.class::isInstance)
                .map(role -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + role))
                .toList();
            return authorities;
        });
        return jwtConverter;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();

        configuration.setAllowedOriginPatterns(Arrays.asList(
            "http://localhost:*",
            "http://127.0.0.1:*",
            "http://192.168.*.*:*",
            "http://10.*.*.*:*",
            "http://172.16.*.*:*",
            "http://172.17.*.*:*",
            "http://172.18.*.*:*",
            "http://172.19.*.*:*",
            "http://172.20.*.*:*",
            "http://172.21.*.*:*",
            "http://172.22.*.*:*",
            "http://172.23.*.*:*",
            "http://172.24.*.*:*",
            "http://172.25.*.*:*",
            "http://172.26.*.*:*",
            "http://172.27.*.*:*",
            "http://172.28.*.*:*",
            "http://172.29.*.*:*",
            "http://172.30.*.*:*",
            "http://172.31.*.*:*"
        ));

        // Deployment-specific origins (comma-separated patterns); empty by default.
        if (StringUtils.hasText(extraCorsOrigins)) {
            List<String> existing = configuration.getAllowedOriginPatterns();
            List<String> patterns = existing != null
                    ? new java.util.ArrayList<>(existing)
                    : new java.util.ArrayList<>();
            Arrays.stream(extraCorsOrigins.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .forEach(patterns::add);
            configuration.setAllowedOriginPatterns(patterns);
        }

        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList("*"));
        configuration.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
