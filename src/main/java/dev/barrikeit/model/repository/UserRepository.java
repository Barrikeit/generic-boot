package dev.barrikeit.model.repository;

import dev.barrikeit.model.domain.User;
import dev.barrikeit.model.domain.UserSecurity;
import jakarta.persistence.LockModeType;
import dev.barrikeit.core.springframework.data.repository.FilterBaseRepository;
import dev.barrikeit.core.springframework.data.repository.GenericRepository;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface UserRepository extends GenericRepository<User, UUID>, FilterBaseRepository<User> {

  // With lower, like the unique indexes: IgnoreCase uses upper, which makes equal some letters that
  // lower doesn't, such as i and the Turkish ı, so that two users could be found where one is expected

  @Query("select u from User u where lower(u.username) = lower(:username)")
  Optional<User> findByUsernameEqualsIgnoreCase(@Param("username") String username);

  @Query("select u from User u where lower(u.email) = lower(:email)")
  Optional<User> findByEmailEqualsIgnoreCase(@Param("email") String email);

  Optional<User> findByUsernameEqualsIgnoreCaseAndEmailEqualsIgnoreCase(String user, String email);

  @Query("select count(u) > 0 from User u where u.id = :id and lower(u.username) = lower(:username)")
  boolean isUsernameOf(@Param("id") UUID id, @Param("username") String username);

  // Only the id: what the account has must be read once it is locked

  @Query("select s.id from UserSecurity s where s.verificationToken = :token")
  Optional<UUID> findIdByVerificationToken(@Param("token") String token);

  @Query("select s.id from UserSecurity s where s.resetCode = :resetCode")
  Optional<UUID> findIdByResetCode(@Param("resetCode") String resetCode);

  /**
   * Makes any other transaction that calls it for the same user wait until this one ends. It has to
   * be the first thing that the transaction reads of the user: Hibernate doesn't refresh what it has
   * already loaded.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from UserSecurity s where s.id = :id")
  Optional<UserSecurity> lockSecurity(@Param("id") UUID id);

  /**
   * The user, with its security data locked. Whoever changes that data, the password or the sessions
   * starts here and decides on what it reads then: otherwise a simultaneous ban could be undone, or
   * leave a session open.
   */
  default Optional<User> findLocked(UUID id) {
    // Two queries: after waiting for the lock, a join would still read the old password
    return lockSecurity(id).flatMap(security -> findById(id));
  }
}
