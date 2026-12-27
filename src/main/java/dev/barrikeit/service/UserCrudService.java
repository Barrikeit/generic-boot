package dev.barrikeit.service;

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
import dev.barrikeit.core.util.RandomUtil;
import dev.barrikeit.core.util.TimeUtil;
import dev.barrikeit.util.constants.ExceptionConstants;
import dev.barrikeit.util.enums.EmailType;
import dev.barrikeit.core.exception.BadRequestException;
import dev.barrikeit.core.exception.NotFoundException;
import java.nio.charset.StandardCharsets;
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

@Slf4j
@Service
public class UserCrudService extends GenericCrudService<User, UUID, UserDto> {
  private final UserRepository repository;
  private final UserMapper mapper;

  private final RoleRepository roleRepository;
  private final UserSessionService userSessionService;
  private final PasswordEncoder passwordEncoder =
      PasswordEncoderFactories.createDelegatingPasswordEncoder();

  public UserCrudService(
      UserRepository repository,
      UserMapper mapper,
      RoleRepository roleRepository,
      UserSessionService userSessionService) {
    super(repository, mapper);
    this.repository = repository;
    this.mapper = mapper;
    this.roleRepository = roleRepository;
    this.userSessionService = userSessionService;
  }

  /** Like core's, whose error has a text in English only. */
  @Override
  @Transactional(readOnly = true)
  public UserDto find(UUID id) {
    return mapper.toDto(findUser(id));
  }

  public UserDto findByUsername(final String username) {
    User user = findEntityByUsername(username);
    return mapper.toDto(user);
  }

  private User findEntityByUsername(final String username) {
    return repository
        .findByUsernameEqualsIgnoreCase(username)
        .orElseThrow(() -> new NotFoundException(ExceptionConstants.ERROR_NOT_FOUND, username));
  }

  /** Creates a disabled user. The result carries the verification token, to be sent by email. */
  @Override
  @Transactional
  public UserDto save(UserDto dto) {
    User user = validateUserToCreateUpdate(dto, true);
    if (isPasswordTooLong(dto.getPassword())) {
      throw new BadRequestException(ExceptionConstants.ERROR_USER_PASSWORD_TOO_LONG);
    }
    generateUserForCreateUpdate(dto, user);
    UserSecurity security = new UserSecurity();
    security.setOwner(user); // takes its id from the user
    user.setSecurity(security);
    user.setUsername(dto.getUsername());
    user.setPassword(passwordEncoder.encode(dto.getPassword()));
    mapper.updateEntity(dto, user);
    user.getSecurity().setRegistrationDate(TimeUtil.offsetDateTimeNow());
    user.getSecurity().setVerificationToken(RandomUtil.randomBase64(14));

    user = repository.saveAndFlush(user); // invalid data fails here, as a 400, not in the commit
    UserDto registeredUserDto = mapper.toDto(user);
    EmailUtil.sendEmail(registeredUserDto, EmailType.REGISTER_USER);
    return registeredUserDto;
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
    User user = findUser(id);
    user.getSecurity().setEnabled(false);
    user.getSecurity().setVerificationToken(null); // or the user could enable the account again
    return saveBlocked(user, EmailType.DISABLED_USER);
  }

  @Transactional
  public UserDto enable(UUID id) {
    User user = findUser(id);
    user.getSecurity().setEnabled(true);
    user.getSecurity().setVerificationToken(null);
    return saveSecurity(user, EmailType.ENABLED_USER);
  }

  @Transactional
  public UserDto ban(UUID id, String reason) {
    rejectOwnAccount(id);
    User user = findUser(id);
    user.getSecurity().setBanned(true);
    user.getSecurity().setBanDate(TimeUtil.offsetDateTimeNow());
    user.getSecurity().setBanReason(reason);
    user.getSecurity().setVerificationToken(null);
    return saveBlocked(user, EmailType.BANNED_USER);
  }

  /** Also ends the lockout after failed logins. */
  @Transactional
  public UserDto unban(UUID id) {
    User user = findUser(id);
    user.getSecurity().setBanned(false);
    user.getSecurity().setBanDate(null);
    user.getSecurity().setBanReason(null);
    user.getSecurity().setLoginAttempts(0);
    return saveSecurity(user, EmailType.UNBANNED_USER);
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

  /**
   * Tokens already issued, and open sockets, work until their session is gone. For changes made by an
   * administrator only: the lockout after failed logins must not log the real user out.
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
