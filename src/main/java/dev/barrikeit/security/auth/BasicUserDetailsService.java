package dev.barrikeit.security.auth;

import dev.barrikeit.core.exception.BadRequestException;
import dev.barrikeit.core.exception.NotFoundException;
import dev.barrikeit.core.exception.UnauthorizedException;
import dev.barrikeit.model.domain.Module;
import dev.barrikeit.model.domain.Role;
import dev.barrikeit.model.domain.User;
import dev.barrikeit.model.domain.UserSecurity;
import dev.barrikeit.model.repository.UserRepository;
import dev.barrikeit.core.security.data.entity.BasicUserDetails;
import dev.barrikeit.service.UserCrudService;
import dev.barrikeit.service.dto.UserDto;
import dev.barrikeit.core.util.TimeUtil;
import dev.barrikeit.util.constants.ExceptionConstants;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application {@link dev.barrikeit.core.security.service.BasicUserDetailsService} — loads users from the application database and maps
 * them to security {@link BasicUserDetails}.
 *
 * <p>Implements the core contract ({@code loadDetails}/{@code loadDetailsByCode}) and overrides
 * {@code authenticate} to add brute-force lockout. Also carries the application-specific account
 * lifecycle (registration with email + verification token, email verification).
 */
@Slf4j
@Service
public class BasicUserDetailsService extends dev.barrikeit.core.security.service.BasicUserDetailsService {

  private final UserRepository repository;
  private final UserCrudService userCrudService;
  private final TransactionTemplate transaction;

  public BasicUserDetailsService(
      UserRepository repository, UserCrudService userCrudService, TransactionTemplate transaction) {
    super(PasswordEncoderFactories.createDelegatingPasswordEncoder());
    this.repository = repository;
    this.userCrudService = userCrudService;
    this.transaction = transaction;
  }

  // -------------------------------------------------------------------------
  // Core contract
  // -------------------------------------------------------------------------

  @Override
  protected BasicUserDetails loadDetails(String username) {
    return toDetails(findByUsername(username));
  }

  /** For refreshing a session. Leaves the account locked, so it needs a transaction. */
  @Override
  protected BasicUserDetails loadDetailsByCode(UUID userId) {
    return toDetails(
        repository
            .findLocked(userId)
            .orElseThrow(() -> new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, userId)));
  }

  /** Adds brute-force lockout on top of the standard credential check. */
  @Override
  public BasicUserDetails authenticate(String username, String rawPassword) {
    return authenticate(username, rawPassword, details -> details);
  }

  /**
   * Like {@link #authenticate(String, String)}, and opens the session while the account is still
   * locked: a ban either comes before, and there is no session, or after, and ends it.
   */
  public <T> T authenticate(
      String username, String rawPassword, Function<BasicUserDetails, T> openSession) {
    User user;
    try {
      user = findByUsername(username);
    } catch (NotFoundException e) {
      if (!UserCrudService.isPasswordTooLong(rawPassword)) {
        checkUnknownUser(rawPassword); // as slow as a wrong password
      }
      throw badCredentials();
    }
    // Slow, so before locking the account. BCrypt would ignore what comes after byte 72 and accept it
    String password = user.getPassword();
    boolean matches =
        !UserCrudService.isPasswordTooLong(rawPassword)
            && passwordEncoder.matches(rawPassword, password);
    // The error of a wrong password is thrown outside the transaction, which has to save the count
    Supplier<T> answer =
        transaction.execute(
            status -> {
              User locked =
                  repository
                      .findLocked(user.getId())
                      .orElseThrow(BasicUserDetailsService::badCredentials);
              if (!password.equals(locked.getPassword())) { // changed meanwhile: check the new one
                return () -> authenticate(username, rawPassword, openSession);
              }
              UserSecurity security = locked.getSecurity();
              if (!matches) {
                countFailedLogin(security);
                return () -> {
                  throw badCredentials();
                };
              }
              if (!security.isEnabled()) {
                throw new UnauthorizedException("exception.auth.account-disabled");
              }
              if (security.isBanned()) {
                throw new UnauthorizedException("exception.auth.account-locked");
              }
              security.setLoginDate(TimeUtil.offsetDateTimeNow());
              security.setLoginAttempts(0);
              T session = openSession.apply(toDetails(locked));
              return () -> session;
            });
    return answer.get();
  }

  private static UnauthorizedException badCredentials() {
    return new UnauthorizedException("exception.auth.bad-credentials");
  }

  private BasicUserDetails toDetails(User user) {
    return new BasicUserDetails(
        user.getId(),
        user.getUsername(),
        user.getPassword(),
        user.getSecurity().isEnabled(),
        user.getSecurity().isBanned(),
        getRoles(user),
        getAuthorities(user));
  }

  public User findByUsername(final String username) throws NotFoundException {
    return repository
        .findByUsernameEqualsIgnoreCase(username)
        .orElseThrow(
            () -> {
              log.info("Usuario no encontrado");
              return new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, username);
            });
  }

  // -------------------------------------------------------------------------
  // Application-specific account lifecycle
  // -------------------------------------------------------------------------

  /** Creates a disabled user and returns their verification token, URL-encoded. */
  public String register(final UserDto dto) {
    UserDto registeredUserDto = userCrudService.save(dto);
    return URLEncoder.encode(
        registeredUserDto.getSecurity().getVerificationToken(), StandardCharsets.UTF_8);
  }

  @Transactional
  public void verify(final String verificationToken) {
    UserSecurity security =
        repository
            .findIdByVerificationToken(verificationToken)
            .flatMap(repository::lockSecurity)
            // Used meanwhile, or cancelled by an administrator
            .filter(locked -> verificationToken.equals(locked.getVerificationToken()))
            .orElseThrow(
                () -> new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, verificationToken));
    if (security.isEnabled()) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_ALREADY_ENABLED);
    }
    security.setVerificationToken(null);
    security.setEnabled(true);
  }

  /**
   * Does nothing to an account that is already banned, to keep when and why it was. The lockout
   * leaves the sessions open: anyone can cause it with wrong passwords.
   */
  private static void countFailedLogin(UserSecurity security) {
    if (security.isBanned()) {
      return;
    }
    if (security.getLoginAttempts() < 10) {
      security.setLoginAttempts(security.getLoginAttempts() + 1);
    } else {
      security.setBanned(true);
      security.setBanDate(TimeUtil.offsetDateTimeNow());
      security.cancelResetCode();
    }
  }

  private List<? extends GrantedAuthority> getRoles(User user) {
    List<GrantedAuthority> roles = new ArrayList<>();
    if (user.getRoles() != null) {
      for (Role role : user.getRoles().stream().toList()) {
        roles.add(new SimpleGrantedAuthority((role.getCode())));
      }
    } else {
      return Collections.emptyList();
    }
    return roles;
  }

  private List<? extends GrantedAuthority> getAuthorities(User user) {
    List<GrantedAuthority> authorities = new ArrayList<>();
    if (user.getRoles() != null) {
      for (Role role : user.getRoles().stream().toList()) {
        for (Module modulo : role.getModules().stream().toList()) {
          authorities.add(new SimpleGrantedAuthority(role.getCode() + "_" + modulo.getCode()));
        }
      }
    } else {
      return Collections.emptyList();
    }
    return authorities;
  }
}
