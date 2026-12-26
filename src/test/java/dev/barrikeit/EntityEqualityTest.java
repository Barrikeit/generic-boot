package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.barrikeit.core.springframework.data.entity.BaseEntity;
import dev.barrikeit.model.domain.Direction;
import dev.barrikeit.model.domain.Location;
import dev.barrikeit.model.domain.Module;
import dev.barrikeit.model.domain.Role;
import dev.barrikeit.model.domain.User;
import dev.barrikeit.model.domain.UserSecurity;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The entities use core's equality: same type and same id, with a hash that saving does not change. */
class EntityEqualityTest {

  @Test
  void unsavedEntitiesAreOnlyEqualToThemselves() {
    List<BaseEntity> first = entities();
    List<BaseEntity> second = entities();
    for (int i = 0; i < first.size(); i++) {
      assertThat(first.get(i)).isEqualTo(first.get(i)).isNotEqualTo(second.get(i));
    }
  }

  @Test
  void savingAnEntityDoesNotLoseItInASet() {
    User user = new User();
    UserSecurity security = new UserSecurity();
    Role role = new Role();
    Set<BaseEntity> set = new HashSet<>(List.of(user, security, role));

    UUID id = UUID.randomUUID();
    user.setId(id);
    security.setId(id);
    role.setId(1L);

    // Not assertThat(set).contains(...): it compares one by one, without the hash
    assertThat(set.contains(user)).isTrue();
    assertThat(set.contains(security)).isTrue();
    assertThat(set.contains(role)).isTrue();
    assertThat(user).isNotEqualTo(security);
  }

  @Test
  void setsOfRolesAndModulesKeepOneOfEachRow() {
    assertThat(new HashSet<>(List.of(role(1L, "ADM"), role(2L, "USR"), role(3L, "ADM")))).hasSize(3);
    Set<Role> roles = new HashSet<>(List.of(role(1L, "ADM")));
    assertThat(roles.add(role(1L, "ADM"))).isFalse();

    Module module = new Module();
    module.setId(1L);
    assertThat(module).isNotEqualTo(role(1L, "ADM"));
  }

  private static Role role(Long id, String code) {
    Role role = new Role();
    role.setId(id);
    role.setCode(code);
    return role;
  }

  private static List<BaseEntity> entities() {
    return List.of(
        new User(), new UserSecurity(), new Role(), new Module(), new Location(), new Direction());
  }
}
