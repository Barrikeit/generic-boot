package dev.barrikeit.security.config;

import dev.barrikeit.core.security.config.SecurityExceptionHandler;
import dev.barrikeit.core.security.config.SecurityProperties;
import dev.barrikeit.config.ApplicationProperties;
import dev.barrikeit.core.security.filter.AppHeaderValidatorFilter;
import dev.barrikeit.core.security.filter.JwtFilter;
import dev.barrikeit.core.security.filter.RateLimitingFilter;
import dev.barrikeit.core.security.service.UserSessionService;
import dev.barrikeit.core.security.util.JwtUtil;
import dev.barrikeit.model.repository.UserRepository;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorityAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationManagers;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.HeaderWriter;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Main security configuration for the application.
 *
 * <p>This configuration is enabled when {@code application.security.enabled=true} or when the
 * property is missing (default secure-by-default behavior).
 *
 * <p>Responsibilities:
 *
 * <ul>
 *   <li>JWT-based stateless authentication
 *   <li>CORS and CSRF configuration
 *   <li>HTTP security headers
 *   <li>Authorization rules per endpoint
 *   <li>Custom exception handling
 * </ul>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@EnableWebSecurity
@ConditionalOnProperty(name = "security.enabled", havingValue = "true", matchIfMissing = true)
@Import(SecurityExceptionHandler.class)
public class SecurityConfiguration {

  private final ApplicationProperties.ServerProperties serverProperties;
  private final SecurityProperties securityProperties;
  private final SecurityExceptionHandler exceptionHandler;
  private final JwtUtil jwtUtil;
  private final UserSessionService userSessionService;
  private final UserRepository userRepository;

  /**
   * Defines the main {@link SecurityFilterChain} for the application.
   *
   * <p>This filter chain:
   *
   * <ul>
   *   <li>Applies CORS and CSRF protections
   *   <li>Uses stateless session management (JWT)
   *   <li>Registers JWT and header validation filters
   *   <li>Defines authorization rules for endpoints
   * </ul>
   *
   * @param http the {@link HttpSecurity} to configure
   * @return the configured security filter chain
   * @throws Exception if configuration fails
   */
  @Bean
  SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    log.warn("Security Configuration active");
    String apiPath = serverProperties.getServlet().getApiPath();
    http.cors(cors -> cors.configurationSource(corsConfigurationSource()))
        .csrf(csrf -> csrf.disable())
        .headers(
            headers ->
                headers
                    .frameOptions(options -> options.sameOrigin())
                    .addHeaderWriter(contentSecurityPolicy(apiPath))
                    .addHeaderWriter(
                        new StaticHeadersWriter("Referrer-Policy", "strict-origin-when-cross-origin"))
                    .addHeaderWriter(
                        new StaticHeadersWriter("Permissions-Policy", "camera=(), microphone=(), geolocation=()"))
                    .addHeaderWriter(
                        new StaticHeadersWriter("Cross-Origin-Opener-Policy", "same-origin")))
        .sessionManagement(
            sessionManagement ->
                sessionManagement.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            exceptions ->
                exceptions
                    .authenticationEntryPoint(exceptionHandler)
                    .accessDeniedHandler(exceptionHandler))
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers(HttpMethod.OPTIONS, "/**")
                    .permitAll()
                    .requestMatchers(
                        apiPath + "/public/**",
                        apiPath + "/error/**",
                        apiPath + "/error",
                        apiPath + "/version/**",
                        apiPath + "/version",
                        apiPath + "/auth/**")
                    .permitAll()
                    // For probes. Only these three: the rest of the actuator needs a token
                    .requestMatchers(
                        "/actuator/health",
                        "/actuator/health/liveness",
                        "/actuator/health/readiness")
                    .permitAll()
                    .requestMatchers(apiPath + "/watchdog/**")
                    .hasAuthority("WTC")
                    // Any change to someone's account. The whole subtree, so that no spelling of the
                    // path is left out
                    .requestMatchers(HttpMethod.PUT, apiPath + "/users/id/**")
                    .hasAuthority("ADM")
                    .requestMatchers(apiPath + "/users/me", apiPath + "/users/me/password")
                    .authenticated()
                    .requestMatchers(apiPath + "/users/id/{user}")
                    .access(administratorOr((id, user) -> id.toString().equalsIgnoreCase(user)))
                    .requestMatchers(apiPath + "/users/{user}")
                    .access(administratorOr(userRepository::isUsernameOf))
                    // The list, the search, and any other spelling of the addresses above
                    .requestMatchers(apiPath + "/users/**")
                    .hasAuthority("ADM")
                    .requestMatchers(apiPath + "/roles/**")
                    .authenticated()
                    .anyRequest()
                    .authenticated());

    http.addFilterBefore(rateLimitingFilter(), UsernamePasswordAuthenticationFilter.class);
    http.addFilterBefore(appHeaderValidatorFilter(), UsernamePasswordAuthenticationFilter.class);
    http.addFilterAfter(jwtFilter(), AppHeaderValidatorFilter.class);

    return http.build();
  }

  /**
   * Administrators, and the user that the address names in {@code {user}}. Decided before looking
   * for that user, so the answer to anyone else doesn't tell whether it exists.
   *
   * @param isSame whether a logged-in user, given by id, is the one of the address
   */
  private static AuthorizationManager<RequestAuthorizationContext> administratorOr(
      BiPredicate<UUID, String> isSame) {
    return AuthorizationManagers.anyOf(
        AuthorityAuthorizationManager.hasAuthority("ADM"),
        (authentication, context) ->
            new AuthorizationDecision(
                authentication.get().getPrincipal() instanceof UUID id
                    && isSame.test(id, context.getVariables().get("user"))));
  }

  /** Swagger UI needs inline styles and images: allowed only in its own pages. */
  private static HeaderWriter contentSecurityPolicy(String apiPath) {
    RequestMatcher docs =
        PathPatternRequestMatcher.withDefaults().matcher(apiPath + "/public/swagger-ui/**");
    HeaderWriter strict = new ContentSecurityPolicyHeaderWriter("default-src 'self'");
    HeaderWriter relaxed =
        new ContentSecurityPolicyHeaderWriter(
            "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:");
    return (request, response) ->
        (docs.matches(request) ? relaxed : strict).writeHeaders(request, response);
  }

  @Bean
  public CorsConfigurationSource corsConfigurationSource() {
    CorsConfiguration configuration = new CorsConfiguration();
    SecurityProperties.CorsProperties cors = securityProperties.getCors();

    if (Boolean.TRUE.equals(cors.getEnabled())) {
      configuration.setAllowedOriginPatterns(splitTrimmed(cors.getAllowed().getOrigins()));
      configuration.setAllowedMethods(splitTrimmed(cors.getAllowed().getMethods()));
      configuration.setAllowedHeaders(splitTrimmed(cors.getAllowed().getHeaders()));
      configuration.setAllowCredentials(true);
    }

    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration(cors.getPath().getPattern(), configuration);
    return source;
  }

  @Bean
  public RateLimitingFilter rateLimitingFilter() {
    SecurityProperties.RateLimitProperties rl = securityProperties.getRateLimit();
    if (rl == null) {
      rl = new SecurityProperties.RateLimitProperties();
    }
    return new RateLimitingFilter(
        rl.isEnabled(),
        rl.getCapacity(),
        rl.getRefillTokens(),
        rl.getRefillPeriodMinutes(),
        List.of(
            "/auth/login",
            "/auth/register",
            "/auth/refresh",
            "/auth/password/reset",
            "/users/me/password"),
        rl.getTrustedProxies());
  }

  @Bean
  public JwtFilter jwtFilter() {
    return new JwtFilter(jwtUtil, userSessionService);
  }

  @Bean
  public AppHeaderValidatorFilter appHeaderValidatorFilter() {
    return new AppHeaderValidatorFilter(
        serverProperties.getServlet().getApiPath(),
        securityProperties.getAppValidatorFilter(),
        List.of("/public", "/error", "/version", "/actuator/health"));
  }

  private static List<String> splitTrimmed(String csv) {
    return Arrays.stream(csv.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .toList();
  }
}
