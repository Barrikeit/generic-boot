package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.barrikeit.core.exception.NotFoundException;
import dev.barrikeit.model.repository.UserRepository;
import dev.barrikeit.security.auth.BasicUserDetailsService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** PostgreSQL fails with a null character, which H2 accepts, so the other tests cannot notice. */
class VerificationTokenTest {

  private final UserRepository users = mock(UserRepository.class);
  private final BasicUserDetailsService logins =
      new BasicUserDetailsService(users, null, null, null);

  @ParameterizedTest
  @ValueSource(strings = {"\u0000", "abc\u0000def", "", " ", "a b", "%", "123456789012345678901"})
  void aTextThatCannotBeATokenNeverReachesTheDatabase(String token) {
    assertThatThrownBy(() -> logins.verify(token)).isInstanceOf(NotFoundException.class);
    verifyNoInteractions(users);
  }
}
