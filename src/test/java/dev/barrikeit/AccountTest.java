package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import dev.barrikeit.core.exception.BadRequestException;
import dev.barrikeit.core.security.config.SecurityProperties;
import dev.barrikeit.core.security.data.entity.BasicUserDetails;
import dev.barrikeit.core.security.service.UserSessionService;
import dev.barrikeit.core.security.util.JwtConstants;
import dev.barrikeit.core.security.util.JwtUtil;
import dev.barrikeit.model.domain.Role;
import dev.barrikeit.model.repository.RoleRepository;
import dev.barrikeit.service.UserCrudService;
import dev.barrikeit.service.dto.UserDto;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Runs the whole application, on H2: registration, blocked users, searches and error texts. */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:account;INIT=CREATE SCHEMA IF NOT EXISTS generic",
      "spring.datasource.driverClassName=org.h2.Driver",
      "spring.jpa.database=H2",
      "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.flyway.enabled=false",
      "logging.file.path=target/logs",
      "server.servlet.context-path=/",
      "security.rate-limit.enabled=false"
    })
class AccountTest {

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PASSWORD = "Secret#123";

  /** No endpoint of the application reaches a unique constraint without checking it before. */
  @TestConfiguration
  static class Duplicates {
    @RestController
    static class DuplicateController {
      @Autowired RoleRepository roles;

      @PostMapping("/duplicate")
      void save() {
        roles.saveAndFlush(Role.builder().code("DUP").name("Duplicate").build());
      }
    }
  }

  @LocalServerPort int port;
  @Autowired JdbcTemplate jdbc;
  @Autowired TransactionTemplate transaction; // the pool does not commit by itself
  @Autowired UserCrudService users;
  @Autowired JwtUtil jwtUtil;
  @Autowired SecurityProperties security;
  @MockitoSpyBean UserSessionService sessions;

  @BeforeEach
  void createUsers() {
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("insert into generic.roles (id, code, name) values (901, 'ADM', 'Admin')");
          jdbc.update("insert into generic.roles (id, code, name) values (902, 'USR', 'User')");
          createUser("keit", true, false);
          createUser("KEITH", true, false);
          createUser("banned", true, true);
          createUser("disabled", false, false);
          jdbc.update( // only an administrator can search
              "insert into generic.user_roles (id_user, id_role) values (?, 901)", id("keit"));
        });
  }

  @AfterEach
  void deleteUsers() {
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("delete from generic.user_sessions");
          jdbc.update("delete from generic.user_security");
          jdbc.update("delete from generic.user_roles");
          jdbc.update("delete from generic.roles where id in (901, 902)");
          jdbc.update("delete from generic.users");
        });
  }

  @Test
  void aNewUserCanLogInOnlyOnceVerified() throws Exception {
    HttpResponse<String> registered = register("newuser", "new@example.com", PASSWORD, "en");
    assertThat(registered.statusCode()).as(registered.body()).isEqualTo(200);
    String token = JSON.readTree(registered.body()).path("content").asText();
    assertThat(
            jdbc.queryForList(
                "select r.code from generic.roles r"
                    + " join generic.user_roles ur on ur.id_role = r.id"
                    + " join generic.users u on u.id = ur.id_user where u.username = 'newuser'",
                String.class))
        .containsExactly("USR");
    assertThat(tryLogin("newuser", PASSWORD, "en").statusCode()).isEqualTo(401);
    assertThat(send("GET", "/users/newuser", null, bearer(login("keit"))).body())
        .contains("newuser")
        .doesNotContain("verificationToken", token);

    assertThat(verify(token).statusCode()).isEqualTo(200);

    login("newuser");
    assertThat(verify(token).statusCode()).isEqualTo(404);
  }

  @Test
  void registrationErrorsAreReadableInBothLanguages() throws Exception {
    assertRejected("KEIT", "new@example.com", PASSWORD, "username is already", "nombre de usuario");
    assertRejected("newuser", "Keit@Example.com", PASSWORD, "email is already", "correo");
    assertRejected("new@user", "new@example.com", PASSWORD, "only letters", "solo puede");
    assertRejected("n".repeat(51), "new@example.com", PASSWORD, "between 0 and 50", "entre 0 y 50");
    assertRejected("newuser", "new@example.com", "weak", "one of @#$%^&+=,", "uno de @#$%^&+=,");
  }

  @Test
  void registrationIgnoresFieldsThatGiveRights() throws Exception {
    String body =
        "{\"username\":\"newuser\",\"email\":\"new@example.com\",\"password\":\"" + PASSWORD + "\","
            + "\"roles\":[{\"code\":\"ADM\"}],\"enabled\":true,\"security\":{\"enabled\":true},"
            + "\"id\":\"" + id("keit") + "\"}";
    assertThat(send("POST", "/auth/register", body, null).statusCode()).isEqualTo(200);
    assertThat(flags("newuser")).containsEntry("ENABLED", false);
    assertThat(id("newuser")).isNotEqualTo(id("keit"));
    assertThat(
            jdbc.queryForList(
                "select r.code from generic.roles r"
                    + " join generic.user_roles ur on ur.id_role = r.id where ur.id_user = ?",
                String.class, id("newuser")))
        .containsExactly("USR");
  }

  @Test
  void simultaneousRegistrationsCreateOneUserAndNoServerError() throws Exception {
    List<java.util.concurrent.CompletableFuture<Integer>> requests =
        java.util.stream.IntStream.range(0, 6)
            .mapToObj(
                i ->
                    java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> {
                          try {
                            return register("same", "same" + i + "@example.com", PASSWORD, "en")
                                .statusCode();
                          } catch (Exception e) {
                            throw new IllegalStateException(e);
                          }
                        }))
            .toList();
    List<Integer> statuses =
        requests.stream().map(java.util.concurrent.CompletableFuture::join).sorted().toList();
    assertThat(statuses.get(0)).isEqualTo(200);
    assertThat(statuses.subList(1, 6)).allMatch(status -> status == 400 || status == 409);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from generic.users where username = 'same'", Integer.class))
        .isEqualTo(1);
  }

  /** The lookups compare with lower, like the unique indexes of V1_4, which H2 doesn't have. */
  @Test
  void theDuplicateCheckComparesLikeTheUniqueIndexes() throws Exception {
    // Equal in upper case, different in lower case
    HttpResponse<String> first = register("ız", "ız@example.com", PASSWORD, "en");
    assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
    HttpResponse<String> second = register("iz", "iz@example.com", PASSWORD, "en");
    assertThat(second.statusCode()).as(second.body()).isEqualTo(200);

    assertRejected("IZ", "new@example.com", PASSWORD, "username is already", "nombre de usuario");
    assertRejected("newuser", "IZ@example.com", PASSWORD, "email is already", "correo");
    verify(JSON.readTree(second.body()).path("content").asText());
    login("IZ");
  }

  @Test
  void aPasswordHasAtMost72Bytes() throws Exception {
    String longest = "Secret#1" + "ñ".repeat(32); // 40 characters, 72 bytes
    assertRejected("newuser", "new@example.com", longest + "a", "too long", "demasiado larga");
    UserDto dto =
        UserDto.builder()
            .username("newuser").email("new@example.com").password(longest + "a").roles(Set.of())
            .build();
    assertThatThrownBy(() -> users.save(dto)).isInstanceOf(BadRequestException.class);

    HttpResponse<String> registered = register("newuser", "new@example.com", longest, "en");
    assertThat(registered.statusCode()).as(registered.body()).isEqualTo(200);
    verify(JSON.readTree(registered.body()).path("content").asText());
    assertThat(tryLogin("newuser", longest, "en").statusCode()).isEqualTo(200);
    for (String tooLong : List.of(longest + "a", "x".repeat(100))) {
      HttpResponse<String> response = tryLogin("newuser", tooLong, "en");
      assertThat(response.statusCode()).as(tooLong).isEqualTo(401);
      assertThat(response.body()).contains("Incorrect username or password");
    }
  }

  @Test
  void disablingAUserEndsTheirSessionsUntilEnabled() throws Exception {
    JsonNode login = login("keit");
    JsonNode other = login("KEITH");
    String admin = admin();

    for (int i = 0; i < 2; i++) { // repeating it is not an error
      HttpResponse<String> response = change("keit", "disable", null, admin);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      JsonNode security = JSON.readTree(response.body()).path("content").path("security");
      assertThat(security.path("enabled").asBoolean(true)).isFalse();
    }

    assertThat(flags("keit")).containsEntry("ENABLED", false).containsEntry("BANNED", false);
    assertThat(users(login).statusCode()).isEqualTo(401);
    assertThat(refresh(login).statusCode()).isEqualTo(401);
    assertThat(users(other).statusCode()).isEqualTo(200);
    assertThat(tryLogin("keit", PASSWORD, "en").statusCode()).isEqualTo(401);

    assertThat(change("keit", "enable", null, admin).statusCode()).isEqualTo(200);
    login("keit");
  }

  @Test
  void banningAUserEndsTheirSessionsUntilUnbanned() throws Exception {
    JsonNode login = login("keit");
    String admin = admin();

    String reason = "r".repeat(255);
    assertThat(change("keit", "ban", "{\"reason\":\"" + reason + "r\"}", admin).statusCode())
        .isEqualTo(400);
    assertThat(users(login).statusCode()).isEqualTo(200);
    assertThat(change("keit", "ban", "{\"reason\":\"" + reason + "\"}", admin).statusCode())
        .isEqualTo(200);

    assertThat(flags("keit"))
        .containsEntry("ENABLED", true) // stays enabled
        .containsEntry("BANNED", true)
        .containsEntry("BAN_REASON", reason)
        .doesNotContainEntry("BAN_DATE", null);
    assertThat(users(login).statusCode()).isEqualTo(401);
    assertThat(refresh(login).statusCode()).isEqualTo(401);
    assertThat(tryLogin("keit", PASSWORD, "en").statusCode()).isEqualTo(401);

    assertThat(change("keit", "ban", null, admin).statusCode()).isEqualTo(200); // no reason
    assertThat(change("keit", "unban", null, admin).statusCode()).isEqualTo(200);
    assertThat(flags("keit"))
        .containsEntry("BANNED", false)
        .containsEntry("BAN_REASON", null)
        .containsEntry("BAN_DATE", null);
    login("keit");
  }

  @Test
  void aUserWhoIsNotBlockedKeepsTheirSessions() throws Exception {
    JsonNode login = login("keit");
    String admin = admin();

    assertThat(change("keit", "enable", null, admin).statusCode()).isEqualTo(200);
    assertThat(change("keit", "unban", null, admin).statusCode()).isEqualTo(200);

    assertThat(users(login).statusCode()).isEqualTo(200);
    assertThat(refresh(login).statusCode()).isEqualTo(200);
  }

  @Test
  void onlyAnAdministratorBlocksUsersAndNeverThemselves() throws Exception {
    String user = bearer(login("KEITH"));
    String admin = admin();
    for (String action : List.of("disable", "enable", "ban", "unban", "disable/", "%64isable")) {
      assertThat(change("keit", action, null, user).statusCode()).as(action).isEqualTo(403);
      assertThat(change("keit", action, null, null).statusCode()).as(action).isEqualTo(401);
    }
    HttpRequest withoutPrefix =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/users/id/" + id("keit") + "/disable"))
            .header("app-called-service", "generic")
            .header("Authorization", user)
            .PUT(HttpRequest.BodyPublishers.noBody())
            .build();
    assertThat(CLIENT.send(withoutPrefix, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(404); // the controllers only exist under /api/v1
    assertThat(flags("keit")).containsEntry("ENABLED", true).containsEntry("BANNED", false);

    for (String action : List.of("disable", "ban")) {
      HttpResponse<String> own = change("admin", action, null, admin);
      assertThat(own.statusCode()).isEqualTo(400);
      assertThat(own.body()).contains("your own account");
    }
    assertThat(flags("admin")).containsEntry("ENABLED", true).containsEntry("BANNED", false);
    assertThat(send("GET", "/users?search=", null, admin).statusCode()).isEqualTo(200);

    String unknown = "/users/id/" + UUID.randomUUID();
    for (String action : List.of("disable", "enable", "ban", "unban")) {
      assertThat(send("PUT", unknown + "/" + action, null, admin).statusCode()).isEqualTo(404);
    }
  }

  @Test
  void anOldVerificationTokenDoesNotUndoAnAdministratorsDecision() throws Exception {
    String admin = admin();
    for (String action : List.of("disable", "ban", "enable")) {
      String name = "new" + action;
      String token =
          JSON.readTree(register(name, name + "@example.com", PASSWORD, "en").body())
              .path("content").asText();
      assertThat(change(name, action, null, admin).statusCode()).isEqualTo(200);
      Map<String, Object> before = flags(name);
      assertThat(verify(token).statusCode()).as(action).isEqualTo(404);
      assertThat(flags(name)).isEqualTo(before);
    }
  }

  @Test
  void anUpdateKeepsTheEmailAndTheSecurityData() throws Exception {
    transaction.executeWithoutResult(status -> createUser("banned2", true, false));
    JsonNode login = login("banned2");
    transaction.executeWithoutResult(
        status ->
            jdbc.update(
                "update generic.user_security set banned = true where id_user = ?", id("banned2")));
    UserDto dto =
        UserDto.builder()
            .username("banned2").email("BANNED2@example.com").name("New").roles(Set.of())
            .build();

    assertThat(users.update(id("banned2"), dto).getName()).isEqualTo("New");

    assertThat(flags("banned2")).containsEntry("ENABLED", true).containsEntry("BANNED", true);
    assertThat(users(login).statusCode()).isEqualTo(200);
    dto.setEmail("KEIT@example.com");
    assertThatThrownBy(() -> users.update(id("banned2"), dto))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void theTenthWrongPasswordInARowLocksTheAccountButNotItsSessions() throws Exception {
    JsonNode login = login("keit");
    fail("keit", 9);
    login("keit"); // they were not in a row
    fail("keit", 9);
    assertThat(lock("keit")).containsEntry("LOCKED_UNTIL", null);
    OffsetDateTime before = OffsetDateTime.now();
    fail("keit", 1);

    OffsetDateTime until = (OffsetDateTime) lock("keit").get("LOCKED_UNTIL");
    assertThat(until).isBetween(before.plusMinutes(29), OffsetDateTime.now().plusMinutes(30));
    assertThat(flags("keit")).containsEntry("BANNED", false).containsEntry("BAN_DATE", null);
    Map<String, Object> locked = lock("keit");
    assertLoginRefusedAsWrong("keit");
    fail("keit", 12);
    assertThat(lock("keit")).as("neither longer nor counted").isEqualTo(locked);

    assertThat(users(login).statusCode()).isEqualTo(200);
    HttpResponse<String> refreshed = refresh(login);
    assertThat(refreshed.statusCode()).as(refreshed.body()).isEqualTo(200);
    JsonNode renewed = JSON.readTree(refreshed.body()).path("content");
    assertThat(change("keit", "ban", null, admin()).statusCode()).isEqualTo(200);
    assertThat(users(renewed).statusCode()).isEqualTo(401);
    assertThat(refresh(renewed).statusCode()).isEqualTo(401);
  }

  @Test
  void theLockEndsByItselfAndTheCountStartsAgain() throws Exception {
    fail("keit", 10);
    endLock("keit");
    fail("keit", 1);
    assertThat(lock("keit")).containsEntry("LOGIN_ATTEMPTS", 1).containsEntry("LOCKED_UNTIL", null);
    fail("keit", 8);
    login("keit");

    fail("keit", 10);
    assertLoginRefusedAsWrong("keit");
    endLock("keit");
    login("keit");
    assertThat(lock("keit")).containsEntry("LOGIN_ATTEMPTS", 0).containsEntry("LOCKED_UNTIL", null);
  }

  @Test
  void unbanningEndsTheLock() throws Exception {
    fail("keit", 10);
    assertThat(change("keit", "unban", null, admin()).statusCode()).isEqualTo(200);
    fail("keit", 1);
    login("keit"); // the counter started again
  }

  /** With the right password, the answer is that of the ban whether there is a lock or not. */
  @Test
  void theLockNeitherHidesNorLiftsABan() throws Exception {
    String admin = admin();
    fail("keit", 10);
    assertThat(change("keit", "enable", null, admin).statusCode()).isEqualTo(200);
    assertLoginRefusedAsWrong("keit"); // enabling is not unbanning
    change("keit", "ban", "{\"reason\":\"spam\"}", admin);
    for (int i = 0; i < 2; i++) {
      assertThat(tryLogin("keit", PASSWORD, "en").body()).contains("The account is locked");
      assertThat(flags("keit")).containsEntry("BANNED", true).containsEntry("BAN_REASON", "spam");
      endLock("keit");
    }
    change("keit", "unban", null, admin);
    login("keit");
  }

  @Test
  void onlyAnAdministratorSeesTheLock() throws Exception {
    String keith = bearer(login("KEITH"));
    String admin = admin();
    String id = "/users/id/" + id("KEITH");
    assertThat(send("GET", "/users/KEITH", null, admin).body()).doesNotContain("lockedUntil");
    fail("KEITH", 10);

    for (String own : List.of("/users/me", "/users/KEITH", id)) {
      HttpResponse<String> response = send("GET", own, null, keith);
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).contains("security").doesNotContain("lockedUntil");
    }
    for (String path : List.of("/users/KEITH", id, "/users?search=username%3DKEITH")) {
      assertThat(send("GET", path, null, admin).body())
          .as(path)
          .containsPattern("\"lockedUntil\":\"\\d\\d/\\d\\d/\\d{4} \\d\\d:\\d\\d:\\d\\d\"");
    }
    endLock("KEITH");
    assertThat(send("GET", id, null, admin).body()).doesNotContain("lockedUntil");
  }

  // Codes and sessions

  @Test
  void aVerificationTokenThatCannotBeOneIsLikeAnUnknownOne(CapturedOutput output) throws Exception {
    int before = output.getAll().length();
    for (String token :
        List.of("unknown", "", "%20", "%00", "abc%00def", "%F0%9F%98%80", "%25", "%3Cb%3Ex%3C%2Fb%3E",
            "'%20or%201=1", "x".repeat(21), "x".repeat(5000))) {
      for (String language : List.of("en", "es")) {
        HttpResponse<String> response =
            send("PUT", "/auth/verify?t=" + token, null, null, "Accept-Language", language);
        assertThat(response.statusCode()).as(token).isEqualTo(404);
        assertThat(JSON.readTree(response.body()).path("title").asText())
            .isEqualTo(
                language.equals("en")
                    ? "The code is not valid, has expired or has already been used"
                    : "El código no es válido, ha caducado o ya se ha usado");
        if (token.length() > 6) assertThat(response.body()).doesNotContain(token);
      }
      if (!token.contains("%")) continue;
      assertThat(
              send("PUT", "/auth/password/reset",
                      JSON.createObjectNode()
                          .put("code", URLDecoder.decode(token, StandardCharsets.UTF_8))
                          .put("newPassword", PASSWORD)
                          .toString(),
                      null)
                  .statusCode())
          .as(token)
          .isEqualTo(404);
    }
    assertThat(output.getAll().substring(before)).doesNotContain("UnhandledException", "SEVERE");
  }

  @Test
  void checkingASession() throws Exception {
    JsonNode login = login("keit");
    HttpResponse<String> valid = check(bearer(login));
    assertThat(valid.statusCode()).isEqualTo(200);
    JsonNode content = JSON.readTree(valid.body()).path("content");
    assertThat(content.path("token")).isEqualTo(login.path("token"));
    assertThat(content.path("expireAt")).isEqualTo(login.path("expireAt"));

    assertNoSession(null, "The session token is missing");
    assertNoSession("Basic a2VpdDp4", "The session token is missing");
    assertNoSession("Bearer nonsense", "The session is not valid");
    assertNoSession("Bearer a.b.c", "The session is not valid");
    assertNoSession(bearer(login) + "x", "The session is not valid");
    assertNoSession("Bearer " + login.path("refreshToken").asText(), "The session is not valid");
    assertNoSession(bearer(login("KEITH"), -1), "The session has expired");
    assertThat(send("POST", "/auth/logout", null, bearer(login)).statusCode()).isEqualTo(200);
    assertNoSession(bearer(login), "The session is not valid");
  }

  private void assertNoSession(String authorization, String detail) throws Exception {
    HttpResponse<String> response = check(authorization);
    assertThat(response.statusCode()).as(authorization).isEqualTo(401);
    JsonNode problem = JSON.readTree(response.body());
    assertThat(problem.path("type").asText()).isEqualTo("urn:error:unauthorized");
    assertThat(problem.path("detail").asText()).isEqualTo(detail);
  }

  @Test
  void aFailureOfTheDatabaseIsNotAnInvalidSession() throws Exception {
    String token = bearer(login("keit"));
    var failure = new DataAccessResourceFailureException("test");
    doThrow(failure).when(sessions).validateToken(any(), any()); // the filter reads it first
    assertThat(check(token).statusCode()).isEqualTo(500);
    doReturn(true).doThrow(failure).when(sessions).validateToken(any(), any());
    assertThat(check(token).statusCode()).isEqualTo(500);
  }

  @Test
  void aSessionThatCannotBeSavedUndoesTheLoginOrTheRefresh() throws Exception {
    JsonNode login = login("keit");
    tryLogin("keit", "wrong", "en");
    doThrow(new IllegalStateException("test"))
        .when(sessions)
        .createSession(any(), any(), any(), any(), any(), eq("REFRESH"));

    assertThat(tryLogin("keit", PASSWORD, "en").statusCode()).isEqualTo(500);
    assertThat(refresh(login).statusCode()).isEqualTo(500);

    assertThat(jdbc.queryForObject("select count(*) from generic.user_sessions", Integer.class))
        .isEqualTo(2); // both tokens of the first login
    assertThat(
            jdbc.queryForObject(
                "select login_attempts from generic.user_security where id_user = ?",
                Integer.class, id("keit")))
        .isEqualTo(1);
    doCallRealMethod()
        .when(sessions)
        .createSession(any(), any(), any(), any(), any(), eq("REFRESH"));
    assertThat(refresh(login).statusCode()).isEqualTo(200);
  }

  @Test
  void searchesByFlagAndByExactText() throws Exception {
    JsonNode login = login("keit");
    assertThat(search(login, "banned:true")).containsExactly("banned");
    assertThat(search(login, "banned=true")).containsExactly("banned");
    assertThat(search(login, "banned!true")).containsExactly("KEITH", "disabled", "keit");
    assertThat(search(login, "enabled:false")).containsExactly("disabled");
    assertThat(search(login, "enabled:true;banned:false")).containsExactly("KEITH", "keit");
    assertThat(search(login, "username:keit")).containsExactly("KEITH", "keit");
    assertThat(search(login, "username=keit")).containsExactly("keit");
    for (String invalid : List.of("banned:maybe", "enabled:maybe", "banned>true")) {
      assertThat(send("GET", "/users?search=" + encode(invalid), null, bearer(login)).statusCode())
          .as(invalid)
          .isEqualTo(400);
    }
  }

  @Test
  void flagsCanBeCombinedWithOtherFiltersSortingAndUnpaged() throws Exception {
    JsonNode login = login("keit");
    assertThat(search(login, "banned:true;username:ban;enabled:true")).containsExactly("banned");
    assertThat(search(login, "banned:true;username=keit")).isEmpty();
    assertThat(search(login, "banned:true;banned:false")).isEmpty();
    assertThat(search(login, "unpaged:true;banned:false"))
        .containsExactly("KEITH", "disabled", "keit");

    String sorted = "/users?sort=username,desc&size=1&page=1&search=" + encode("enabled:true");
    JsonNode page = JSON.readTree(send("GET", sorted, null, bearer(login)).body()).path("content");
    assertThat(page.path("content")).hasSize(1);
    assertThat(page.path("content").path(0).path("username").asText()).isEqualTo("banned");
    assertThat(page.path("totalElements").asInt()).isEqualTo(3);
  }

  @Test
  void aBrokenUniqueConstraintIsAConflictInTheLanguageOfTheRequest() throws Exception {
    String token = bearer(login("keit"));
    assertThat(send("POST", "/duplicate", null, token).statusCode()).isEqualTo(200);

    HttpResponse<String> english = send("POST", "/duplicate", null, token, "Accept-Language", "en");
    HttpResponse<String> spanish = send("POST", "/duplicate", null, token, "Accept-Language", "es");

    assertThat(english.statusCode()).isEqualTo(409);
    assertThat(JSON.readTree(english.body()).path("title").asText())
        .isEqualTo("A record with the same data already exists");
    assertThat(spanish.statusCode()).isEqualTo(409);
    assertThat(JSON.readTree(spanish.body()).path("title").asText())
        .isNotEqualTo(JSON.readTree(english.body()).path("title").asText())
        .doesNotContain("exception.");
  }

  @Test
  void loginErrorsAreTranslated() throws Exception {
    assertThat(tryLogin("keit", "wrong", "en").body()).contains("Incorrect username or password");
    assertThat(tryLogin("keit", "wrong", "es").body())
        .doesNotContain("Incorrect username or password", "exception.")
        .contains("\"detail\"");
  }

  private void createUser(String username, boolean enabled, boolean banned) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into generic.users (id, username, email, password) values (?, ?, ?, ?)",
        id, username, username + "@example.com", "{noop}" + PASSWORD);
    jdbc.update(
        "insert into generic.user_security (id_user, enabled, banned, login_attempts)"
            + " values (?, ?, ?, 0)",
        id, enabled, banned);
  }

  /** Wrong passwords. */
  private void fail(String username, int times) throws Exception {
    for (int i = 0; i < times; i++) {
      assertThat(tryLogin(username, "wrong", "en").statusCode()).isEqualTo(401);
    }
  }

  private void assertLoginRefusedAsWrong(String username) throws Exception {
    HttpResponse<String> right = tryLogin(username, PASSWORD, "en");
    HttpResponse<String> wrong = tryLogin(username, "wrong", "en");
    assertThat(right.statusCode()).isEqualTo(401);
    assertThat(right.body()).contains("Incorrect username or password");
    String id = "\"correlationId\":\"[^\"]*\"";
    assertThat(right.body().replaceAll(id, "")).isEqualTo(wrong.body().replaceAll(id, ""));
  }

  /** As if the time of the lock had passed. */
  private void endLock(String username) {
    transaction.executeWithoutResult(
        status ->
            jdbc.update(
                "update generic.user_security set locked_until = ? where id_user = ?",
                OffsetDateTime.now().minusSeconds(1), id(username)));
  }

  private Map<String, Object> lock(String username) {
    return jdbc.queryForMap(
        "select login_attempts, locked_until from generic.user_security where id_user = ?",
        id(username));
  }

  private HttpResponse<String> check(String authorization) throws Exception {
    return send("POST", "/auth/check", null, authorization, "Accept-Language", "en");
  }

  /** Another access token for the same session. */
  private String bearer(JsonNode login, int seconds) {
    String token = login.path("token").asText();
    BasicUserDetails user =
        new BasicUserDetails(
            jwtUtil.extractUserId(token), "x", "", true, false, List.of(), List.of());
    SecurityProperties settings = new SecurityProperties();
    settings.setJwt(new SecurityProperties.JwtProperties());
    settings.getJwt().setSecret(security.getJwt().getSecret());
    settings.getJwt().setIssuer(security.getJwt().getIssuer());
    settings.getJwt().setExpiration(seconds);
    return "Bearer " + new JwtUtil(settings).generateAccessToken(user, jwtUtil.extractJti(token));
  }

  private Map<String, Object> flags(String username) {
    return jdbc.queryForMap(
        "select s.enabled, s.banned, s.ban_date, s.ban_reason from generic.user_security s"
            + " join generic.users u on u.id = s.id_user where u.username = ?",
        username);
  }

  private UUID id(String username) {
    return jdbc.queryForObject(
        "select id from generic.users where username = ?", UUID.class, username);
  }

  /** Creates an administrator and logs in. */
  private String admin() throws Exception {
    transaction.executeWithoutResult(
        status -> {
          createUser("admin", true, false);
          jdbc.update(
              "insert into generic.user_roles (id_user, id_role) values (?, 901)", id("admin"));
        });
    return bearer(login("admin"));
  }

  private HttpResponse<String> change(
      String username, String action, String body, String authorization) throws Exception {
    return send("PUT", "/users/id/" + id(username) + "/" + action, body, authorization,
        "Accept-Language", "en");
  }

  private HttpResponse<String> register(
      String username, String email, String password, String language) throws Exception {
    String body =
        "{\"username\":\"%s\",\"email\":\"%s\",\"password\":\"%s\"}"
            .formatted(username, email, password);
    return send("POST", "/auth/register", body, null, "Accept-Language", language);
  }

  private void assertRejected(
      String username, String email, String password, String english, String spanish)
      throws Exception {
    for (String language : List.of("en", "es")) {
      HttpResponse<String> response = register(username, email, password, language);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
      assertThat(response.body())
          .contains(language.equals("en") ? english : spanish)
          .doesNotContain("exception.", "{validation");
    }
  }

  private HttpResponse<String> verify(String token) throws Exception {
    return send("PUT", "/auth/verify?t=" + token, null, null);
  }

  private JsonNode login(String username) throws Exception {
    HttpResponse<String> response = tryLogin(username, PASSWORD, "en");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JSON.readTree(response.body()).path("content");
  }

  private HttpResponse<String> tryLogin(String username, String password, String language)
      throws Exception {
    String body = "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password);
    return send("POST", "/auth/login", body, null, "Accept-Language", language);
  }

  private HttpResponse<String> users(JsonNode login) throws Exception {
    return send("GET", "/users/me", null, bearer(login));
  }

  private HttpResponse<String> refresh(JsonNode login) throws Exception {
    return send("POST", "/auth/refresh", null, bearer(login),
        JwtConstants.JWT_REFRESH, login.path("refreshToken").asText());
  }

  private List<String> search(JsonNode login, String search) throws Exception {
    HttpResponse<String> response =
        send("GET", "/users?search=" + encode(search), null, bearer(login));
    assertThat(response.statusCode()).as(search + " " + response.body()).isEqualTo(200);
    List<String> names = new ArrayList<>();
    JSON.readTree(response.body())
        .path("content").path("content")
        .forEach(user -> names.add(user.path("username").asText()));
    names.sort(null);
    return names;
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String bearer(JsonNode login) {
    return "Bearer " + login.path("token").asText();
  }

  private HttpResponse<String> send(
      String method, String path, String body, String authorization, String... headers)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
            .header("app-called-service", "generic")
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
    if (authorization != null) request.header("Authorization", authorization);
    if (headers.length > 0) request.headers(headers);
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
