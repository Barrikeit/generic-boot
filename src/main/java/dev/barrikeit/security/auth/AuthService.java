package dev.barrikeit.security.auth;

import dev.barrikeit.core.security.config.SecurityProperties;
import dev.barrikeit.core.security.data.entity.BasicUserDetails;
import dev.barrikeit.core.security.rest.dto.JwtDto;
import dev.barrikeit.core.security.rest.dto.LoginDto;
import dev.barrikeit.core.security.rest.dto.RegisterDto;
import dev.barrikeit.core.security.service.UserSessionService;
import dev.barrikeit.core.security.util.JwtUtil;
import dev.barrikeit.service.dto.RoleDto;
import dev.barrikeit.service.dto.UserDto;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.web.authentication.session.SessionAuthenticationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application authentication service.
 *
 * <p>Extends the core {@link dev.barrikeit.core.security.service.AuthService} — {@code logout} is
 * inherited unchanged, and {@code login} and {@code refresh} do the same as core's, but with the
 * account locked until the session is saved (the brute-force lockout lives in {@link
 * BasicUserDetailsService#authenticate}). The application-specific behaviour is added here:
 * registration with email + verification token, email verification, and session check.
 *
 * <p>Bean name {@code authService} suppresses core's auto-configured default via {@code
 * @ConditionalOnMissingBean(name="authService")}.
 */
@Service
public class AuthService extends dev.barrikeit.core.security.service.AuthService {

  private final SecurityProperties securityProperties;
  private final BasicUserDetailsService basicUserDetailsService;
  private final UserSessionService sessionService;
  private final JwtUtil jwtUtil;

  public AuthService(
      SecurityProperties securityProperties,
      BasicUserDetailsService basicUserDetailsService,
      UserSessionService sessionService,
      JwtUtil jwtUtil) {
    super(securityProperties, basicUserDetailsService, sessionService, jwtUtil);
    this.securityProperties = securityProperties;
    this.basicUserDetailsService = basicUserDetailsService;
    this.sessionService = sessionService;
    this.jwtUtil = jwtUtil;
  }

  @Override
  public JwtDto login(LoginDto loginDto) {
    return basicUserDetailsService.authenticate(
        loginDto.getUsername(), loginDto.getPassword(), this::openSession);
  }

  /** Core's method for this is private, so it is reached with a login that is already checked. */
  private JwtDto openSession(BasicUserDetails user) {
    var authenticated =
        new dev.barrikeit.core.security.service.BasicUserDetailsService(null) {
          @Override
          public BasicUserDetails authenticate(String username, String rawPassword) {
            return user;
          }

          @Override
          protected BasicUserDetails loadDetails(String username) {
            return user;
          }

          @Override
          protected BasicUserDetails loadDetailsByCode(UUID userId) {
            return user;
          }
        };
    return new dev.barrikeit.core.security.service.AuthService(
            securityProperties, authenticated, sessionService, jwtUtil)
        .login(new LoginDto());
  }

  /** One transaction: core loads the user, which locks the account, and then saves the session. */
  @Override
  @Transactional
  public JwtDto refresh(String accessToken, String refreshToken) {
    return super.refresh(accessToken, refreshToken);
  }

  /** Registers a new user with the default role, returning a URL-safe verification token. */
  @Override
  public String register(RegisterDto registerDto) {
    UserDto userDto =
        UserDto.builder()
            .username(registerDto.getUsername())
            .email(registerDto.getEmail())
            .password(registerDto.getPassword())
            .roles(Set.of(RoleDto.builder().code("USR").build()))
            .build();
    return basicUserDetailsService.register(userDto);
  }

  /** Verifies and activates a user account using a verification token. */
  public void verify(String verificationToken) {
    basicUserDetailsService.verify(verificationToken);
  }

  /** Validates that a token is an access token and its session is still active (not revoked). */
  public JwtDto checkSession(String accessToken) {
    if (jwtUtil.isRefreshableToken(accessToken)) {
      throw new SessionAuthenticationException("Sesión no válida");
    }
    UUID userId = jwtUtil.extractUserId(accessToken);
    String jti = jwtUtil.extractJti(accessToken);
    if (!sessionService.validateToken(userId, jti)) {
      throw new SessionAuthenticationException("Sesión no válida");
    }
    return JwtDto.builder()
        .token(accessToken)
        .expireAt(jwtUtil.extractExpirationDate(accessToken))
        .build();
  }
}
