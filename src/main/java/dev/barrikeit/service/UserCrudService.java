package dev.barrikeit.service;

import dev.barrikeit.config.ApplicationProperties;
import dev.barrikeit.model.domain.Role;
import dev.barrikeit.model.domain.User;
import dev.barrikeit.model.domain.UserSecurity;
import dev.barrikeit.model.repository.RoleRepository;
import dev.barrikeit.model.repository.UserRepository;
import dev.barrikeit.core.security.service.UserSessionService;
import dev.barrikeit.core.service.base.GenericCrudService;
import dev.barrikeit.service.dto.UserDto;
import dev.barrikeit.service.mapper.UserMapper;
import dev.barrikeit.util.EmailUtil;
import dev.barrikeit.core.util.VerificationCode;
import dev.barrikeit.core.util.RandomUtil;
import dev.barrikeit.core.util.TimeUtil;
import dev.barrikeit.util.constants.ExceptionConstants;
import dev.barrikeit.util.enums.EmailType;
import dev.barrikeit.core.exception.BadRequestException;
import dev.barrikeit.core.exception.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class UserCrudService extends GenericCrudService<User, UUID, UserDto> {
  private final UserRepository repository;
  private final UserMapper mapper;

  private final RoleRepository roleRepository;
  private final UserSessionService userSessionService;
  private final PasswordEncoder passwordEncoder =
      PasswordEncoderFactories.createDelegatingPasswordEncoder();
  private final TransactionTemplate transaction;
  private final UnverifiedAccountService unverifiedAccounts;
  private final Duration verificationCodeValidity;
  private final Duration resetCodeValidity;

  public UserCrudService(
      UserRepository repository,
      UserMapper mapper,
      RoleRepository roleRepository,
      UserSessionService userSessionService,
      TransactionTemplate transaction,
      UnverifiedAccountService unverifiedAccounts,
      ApplicationProperties.AccountProperties accountProperties) {
    super(repository, mapper);
    this.repository = repository;
    this.mapper = mapper;
    this.roleRepository = roleRepository;
    this.userSessionService = userSessionService;
    this.transaction = transaction;
    this.unverifiedAccounts = unverifiedAccounts;
    this.verificationCodeValidity = accountProperties.getVerificationCodeValidity();
    this.resetCodeValidity = accountProperties.getResetCodeValidity();
  }

  /** Like core's, whose error has a text in English only. */
  @Override
  @Transactional(readOnly = true)
  public UserDto find(UUID id) {
    return mapper.toDto(findUser(id));
  }

  @Transactional(readOnly = true)
  public UserDto findByUsername(final String username) {
    User user = findEntityByUsername(username);
    return mapper.toDto(user);
  }

  private User findEntityByUsername(final String username) {
    return repository
        .findByUsernameEqualsIgnoreCase(username)
        .orElseThrow(() -> new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, username));
  }

  /**
   * Creates a disabled user. The result carries the verification token, to be sent by email. An
   * account with the same email that nobody verified in time is deleted, and stays if this fails.
   */
  @Override
  @Transactional
  public UserDto save(UserDto dto) {
    Optional<UUID> replaced = unverifiedAccounts.deleteIfCodeExpired(dto.getEmail());
    User user = validateUserToCreateUpdate(dto, true);
    rejectTooLong(dto.getPassword());
    generateUserForCreateUpdate(dto, user);
    UserSecurity security = new UserSecurity();
    security.setOwner(user); // takes its id from the user
    user.setSecurity(security);
    user.setUsername(dto.getUsername());
    user.setPassword(passwordEncoder.encode(dto.getPassword()));
    mapper.updateEntity(dto, user);
    OffsetDateTime now = TimeUtil.offsetDateTimeNow();
    user.getSecurity().setRegistrationDate(now);
    user.getSecurity().setVerificationToken(RandomUtil.randomBase64(14));
    user.getSecurity().setVerificationExpiresAt(now.plus(verificationCodeValidity));

    user = repository.saveAndFlush(user); // invalid data fails here, as a 400, not in the commit
    UserDto registeredUserDto = mapper.toDto(user);
    replaced.ifPresent(
        old ->
            log.info(
                "User {} replaces the unverified account {}", registeredUserDto.getId(), old));
    EmailUtil.sendEmail(registeredUserDto, EmailType.REGISTER_USER);
    return registeredUserDto;
  }

  /** Whether another account has the username or the email is an error, as in {@link #save}. */
  @Transactional(readOnly = true)
  public void rejectTaken(UserDto dto) {
    validateUserToCreateUpdate(dto, true);
  }

  /** Doesn't change the security data: see {@link #disable}, {@link #enable} and {@link #ban}. */
  @Override
  @Transactional
  public UserDto update(UUID code, UserDto dto) {
    User user = validateUserToCreateUpdate(dto, false);
    generateUserForCreateUpdate(dto, user);
    mapper.updateEntity(dto, user);

    repository.save(user);
    UserDto modifiedUserDto = mapper.toDto(user);
    EmailUtil.sendEmail(modifiedUserDto, EmailType.UPDATED_USER);
    return modifiedUserDto;
  }

  @Transactional
  public UserDto disable(UUID id) {
    rejectOwnAccount(id);
    User user = lockUser(id);
    user.getSecurity().setEnabled(false);
    user.getSecurity().cancelVerificationCode(); // or the user could enable the account again
    user.getSecurity().cancelResetCode();
    return saveBlocked(user, EmailType.DISABLED_USER);
  }

  @Transactional
  public UserDto enable(UUID id) {
    User user = lockUser(id);
    user.getSecurity().setEnabled(true);
    user.getSecurity().cancelVerificationCode();
    return saveSecurity(user, EmailType.ENABLED_USER);
  }

  @Transactional
  public UserDto ban(UUID id, String reason) {
    rejectOwnAccount(id);
    User user = lockUser(id);
    user.getSecurity().setBanned(true);
    user.getSecurity().setBanDate(TimeUtil.offsetDateTimeNow());
    user.getSecurity().setBanReason(reason);
    user.getSecurity().cancelVerificationCode();
    user.getSecurity().cancelResetCode();
    return saveBlocked(user, EmailType.BANNED_USER);
  }

  /** Lifts a ban by an administrator, and the lock of too many failed logins. */
  @Transactional
  public UserDto unban(UUID id) {
    User user = lockUser(id);
    user.getSecurity().setBanned(false);
    user.getSecurity().setBanDate(null);
    user.getSecurity().setBanReason(null);
    user.getSecurity().unlock();
    return saveSecurity(user, EmailType.UNBANNED_USER);
  }

  /** Ends all the sessions of the user. The new password must already meet {@code @Password}. */
  public void changePassword(UUID id, String currentPassword, String newPassword) {
    rejectTooLong(newPassword);
    String currentHash = findUser(id).getPassword();
    if (isPasswordTooLong(currentPassword)
        || !passwordEncoder.matches(currentPassword, currentHash)) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_WRONG_PASSWORD);
    }
    if (newPassword.equals(currentPassword)) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_SAME_PASSWORD);
    }
    String newHash = passwordEncoder.encode(newPassword); // slow, so before locking the user
    boolean changed =
        Boolean.TRUE.equals(
            transaction.execute(
                status -> {
                  User user = lockUser(id);
                  if (!currentHash.equals(user.getPassword())) {
                    return false;
                  }
                  setPassword(user, newHash);
                  return true;
                }));
    if (!changed) { // it was changed or reset meanwhile
      changePassword(id, currentPassword, newPassword);
    }
  }

  /**
   * Replaces the previous code, if there was one. The result is for an administrator to give to the
   * user: whoever has it can set the password, which also ends the lock of too many failed logins.
   */
  @Transactional
  public String createResetCode(UUID id) {
    UserSecurity security = lockUser(id).getSecurity();
    if (!security.isEnabled() || security.isBanned()) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_BLOCKED);
    }
    String code;
    do {
      code = VerificationCode.random();
    } while (repository.findIdByResetCode(VerificationCode.hash(code)).isPresent());
    security.setResetCode(VerificationCode.hash(code));
    security.setResetCodeExpiresAt(TimeUtil.offsetDateTimeNow().plus(resetCodeValidity));
    return code;
  }

  /** Ends all the sessions of the user. The new password must already meet {@code @Password}. */
  public void resetPassword(String code, String newPassword) {
    rejectTooLong(newPassword);
    String resetCode =
        Optional.ofNullable(code)
            .flatMap(VerificationCode::parse)
            .map(VerificationCode::hash)
            .orElseThrow(UserCrudService::invalidCode);
    UUID id = repository.findIdByResetCode(resetCode).orElseThrow(UserCrudService::invalidCode);
    String newHash = passwordEncoder.encode(newPassword); // slow, so before locking the user
    transaction.executeWithoutResult(
        status -> {
          User user = repository.findLocked(id).orElseThrow(UserCrudService::invalidCode);
          UserSecurity security = user.getSecurity();
          if (!resetCode.equals(security.getResetCode()) // used, replaced or cancelled meanwhile
              || !security.getResetCodeExpiresAt().isAfter(TimeUtil.offsetDateTimeNow())) {
            throw invalidCode();
          }
          security.unlock();
          setPassword(user, newHash);
        });
  }

  private void setPassword(User user, String hash) {
    user.setPassword(hash);
    user.getSecurity().cancelResetCode();
    repository.save(user);
    userSessionService.revokeAll(user.getId());
  }

  private static NotFoundException invalidCode() {
    return new NotFoundException(ExceptionConstants.ERROR_USER_INVALID_CODE);
  }

  private static void rejectTooLong(String password) {
    if (isPasswordTooLong(password)) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_PASSWORD_TOO_LONG);
    }
  }

  /** BCrypt only reads the first 72 bytes of a password, which are not the same as characters. */
  public static boolean isPasswordTooLong(String password) {
    return password != null && password.getBytes(StandardCharsets.UTF_8).length > 72;
  }

  private User findUser(UUID id) {
    return repository
        .findById(id)
        .orElseThrow(() -> new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, id));
  }

  private User lockUser(UUID id) {
    return repository
        .findLocked(id)
        .orElseThrow(() -> new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, id));
  }

  /**
   * Tokens already issued, and open sockets, work until their session is gone. For changes made by an
   * administrator only: the lock of the failed logins must not log the real user out.
   */
  private UserDto saveBlocked(User user, EmailType emailType) {
    UserDto dto = saveSecurity(user, emailType);
    userSessionService.revokeAll(user.getId());
    return dto;
  }

  private UserDto saveSecurity(User user, EmailType emailType) {
    UserDto dto = mapper.toDto(repository.save(user));
    EmailUtil.sendEmail(dto, emailType);
    return dto;
  }

  private User validateUserToCreateUpdate(UserDto dto, boolean isCreate) {
    User user = validateUsername(dto, isCreate);
    validateEmail(dto, user);
    return user;
  }

  private User validateUsername(UserDto dto, boolean isCreate) {
    User user = repository.findByUsernameEqualsIgnoreCase(dto.getUsername()).orElse(new User());
    if (isCreate && !user.isNew()) {
      throw new BadRequestException(
          ExceptionConstants.ERROR_USER_NAME_ALREADY_EXISTS, dto.getUsername());
    } else if (!isCreate && user.isNew()) {
      throw new BadRequestException(ExceptionConstants.ERROR_NOT_FOUND, dto.getUsername());
    }
    return user;
  }

  /** The user can keep their own email. */
  private void validateEmail(UserDto dto, User user) {
    if (repository
        .findByEmailEqualsIgnoreCase(dto.getEmail())
        .filter(found -> !found.equals(user))
        .isPresent()) {
      throw new BadRequestException(
          ExceptionConstants.ERROR_USER_EMAIL_ALREADY_EXISTS, dto.getEmail());
    }
  }

  private void generateUserForCreateUpdate(UserDto dto, User user) {
    validateRoles(dto, user);
    // añadir otras validaciones si fuera necesario
  }

  private void validateRoles(UserDto dto, User user) {
    if (!dto.getRoles().isEmpty()) {
      Set<Role> roles =
          dto.getRoles().stream()
              .map(
                  role ->
                      roleRepository
                          .findByCode(role.getCode())
                          .orElseThrow(
                              () ->
                                  new NotFoundException(
                                      ExceptionConstants.ERROR_NOT_FOUND, role.getCode())))
              .collect(Collectors.toSet());
      user.getRoles().clear();
      user.getRoles().addAll(roles);
    }
  }

  /**
   * Un user no puede desactivarse ni bloquearse a si mismo, se lanza BadRequestException en tal caso.
   * Con JWT, el nombre de la autenticación es el id del user, no su username.
   */
  private void rejectOwnAccount(UUID id) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null && id.toString().equals(authentication.getName())) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_DEACTIVATE_HIMSELF);
    }
  }
}
