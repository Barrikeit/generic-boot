package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.barrikeit.core.security.util.JwtConstants;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs the whole application, on H2: who can read users, changing and resetting a password, and
 * changes to an account at the same time.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:password;INIT=CREATE SCHEMA IF NOT EXISTS generic",
      "spring.datasource.driverClassName=org.h2.Driver",
      "spring.jpa.database=H2",
      "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.flyway.enabled=false",
      "logging.file.path=target/logs",
      "server.servlet.context-path=/",
      "security.rate-limit.enabled=false"
    })
class PasswordAndAccessTest {

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String OLD = "Secret#123";
  private static final String NEW = "Secret#456";

  @LocalServerPort int port;
  @Autowired JdbcTemplate jdbc;
  @Autowired TransactionTemplate transaction; // the pool does not commit by itself

  @BeforeEach
  void createUsers() {
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("insert into generic.roles (id, code, name) values (901, 'ADM', 'Admin')");
          for (String name : List.of("admin", "keit", "other")) {
            UUID id = UUID.randomUUID();
            jdbc.update(
                "insert into generic.users (id, username, email, password) values (?, ?, ?, ?)",
                id, name, name + "@example.com", "{noop}" + OLD);
            jdbc.update(
                "insert into generic.user_security (id_user, enabled, banned, login_attempts)"
                    + " values (?, true, false, 0)",
                id);
          }
          jdbc.update(
              "insert into generic.user_roles (id_user, id_role) values (?, 901)", id("admin"));
        });
  }

  @AfterEach
  void deleteUsers() {
    transaction.executeWithoutResult(
        status -> {
          for (String table :
              List.of("user_sessions", "user_security", "user_roles", "roles", "users")) {
            jdbc.update("delete from generic." + table);
          }
        });
  }

  // Reading users

  @Test
  void aUserOnlyReadsTheirOwnAccount() throws Exception {
    String keit = bearer(login("keit", OLD));
    String ownId = id("keit").toString();
    for (String own :
        List.of("me", "keit", "KEIT", "k%65it", "id/" + ownId, "id/" + ownId.toUpperCase())) {
      HttpResponse<String> response = send("GET", "/users/" + own, null, keit);
      assertThat(response.statusCode()).as(own).isEqualTo(200);
      assertThat(JSON.readTree(response.body()).path("content").path("username").asText())
          .isEqualTo("keit");
      assertThat(response.body()).doesNotContain("noop", OLD, "resetCode", "verificationToken");
    }
    List<String> bodies = new ArrayList<>();
    for (String refused :
        List.of(
            "", "?search=", "?page=0", "?sort=username", "/other", "/OTHER", "/%6Fther", "/nobody",
            "/id/" + id("other"), "/id/" + UUID.randomUUID(), "/id/nonsense", "/keit/", "/id")) {
      HttpResponse<String> response = send("GET", "/users" + refused, null, keit);
      assertThat(response.statusCode()).as(refused).isEqualTo(403);
      assertThat(send("HEAD", "/users" + refused, null, keit).statusCode()).isEqualTo(403);
      assertThat(send("GET", "/users" + refused, null, null).statusCode()).isEqualTo(401);
      JsonNode body = JSON.readTree(response.body());
      bodies.add(body.path("title").asText() + body.path("detail") + body.path("type"));
    }
    assertThat(bodies).containsOnly(bodies.get(0));
  }

  @Test
  void anAdministratorReadsEveryone() throws Exception {
    String admin = bearer(login("admin", OLD));
    for (String path : List.of("?search=", "/me", "/other", "/id/" + id("other"))) {
      assertThat(send("GET", "/users" + path, null, admin).statusCode()).as(path).isEqualTo(200);
    }
    for (String path : List.of("/nobody", "/id/" + UUID.randomUUID())) {
      assertThat(send("GET", "/users" + path, null, admin).statusCode()).as(path).isEqualTo(404);
    }
  }

  // Changing the password

  @Test
  void changingThePasswordEndsEverySession() throws Exception {
    JsonNode first = login("keit", OLD);
    JsonNode second = login("keit", OLD);
    JsonNode other = login("other", OLD);
    String code = code("keit");

    HttpResponse<String> response = change(first, OLD, NEW, "en");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(response.body()).contains("Password changed. Log in again");

    for (JsonNode session : List.of(first, second)) {
      assertThat(send("GET", "/users/me", null, bearer(session)).statusCode()).isEqualTo(401);
      assertThat(refresh(session).statusCode()).isEqualTo(401);
    }
    assertThat(send("GET", "/users/me", null, bearer(other)).statusCode()).isEqualTo(200);
    assertThat(tryLogin("keit", OLD).statusCode()).isEqualTo(401);
    login("keit", NEW);
    assertThat(reset(code, "Secret#789", "en").statusCode()).isEqualTo(404);
  }

  @Test
  void aPasswordThatIsNotAcceptedChangesNothing() throws Exception {
    JsonNode login = login("keit", OLD);
    assertRefused(login, "Wrong#123", NEW, "current password is not", "actual no es correcta");
    assertRefused(login, OLD, OLD, "must be different", "debe ser distinta");
    assertRefused(login, OLD, "weak", "at least 8", "al menos 8");
    assertRefused(login, OLD, "", "must not be blank", "no debe estar vac");
    assertRefused(login, OLD, "Secret#1" + "ñ".repeat(33), "too long", "demasiado larga");
    assertRefused(login, "", NEW, "must not be blank", "no debe estar vac");
    assertThat(send("PUT", "/users/me/password", body(OLD, NEW), null).statusCode()).isEqualTo(401);
    assertThat(send("GET", "/users/me", null, bearer(login)).statusCode()).isEqualTo(200);
    login("keit", OLD);
  }

  private void assertRefused(
      JsonNode login, String current, String password, String english, String spanish)
      throws Exception {
    for (String language : List.of("en", "es")) {
      HttpResponse<String> response = change(login, current, password, language);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
      assertThat(response.body())
          .contains(language.equals("en") ? english : spanish)
          .doesNotContain("Wrong#123", OLD, NEW);
    }
  }

  // Resetting it

  @Test
  void aResetCodeWorksOnceHoweverItIsTyped(CapturedOutput output) throws Exception {
    JsonNode session = login("keit", OLD);
    assertThat(tryLogin("keit", "wrong").statusCode()).isEqualTo(401);
    String replaced = code("keit");
    String code = code("keit");
    assertThat(code).matches("[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}").isNotEqualTo(replaced);
    assertThat(security("keit").get("RESET_CODE").toString()).matches("[0-9a-f]{64}");
    login("keit", OLD); // still works
    assertThat(tryLogin("keit", "wrong").statusCode()).isEqualTo(401);

    assertThat(reset(replaced, NEW, "en").statusCode()).isEqualTo(404);
    assertThat(reset(code, "weak", "en").statusCode()).isEqualTo(400);
    assertThat(reset(code, "Secret#1" + "ñ".repeat(33), "en").statusCode()).isEqualTo(400);
    String typed = " " + code.substring(0, 4).toLowerCase() + " - " + code.substring(4) + " ";
    HttpResponse<String> response = reset(typed, NEW, "es");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    assertThat(response.body()).contains("Contraseña cambiada");

    assertThat(send("GET", "/users/me", null, bearer(session)).statusCode()).isEqualTo(401);
    assertThat(security("keit")).containsEntry("LOGIN_ATTEMPTS", 0).containsEntry("RESET_CODE", null);
    assertThat(tryLogin("keit", OLD).statusCode()).isEqualTo(401);
    login("keit", NEW);
    assertThat(reset(code, OLD, "en").statusCode()).isEqualTo(404);
    assertThat(output.getAll()).doesNotContain(code, replaced, NEW);
  }

  @Test
  void everyCodeThatDoesNotWorkGetsTheSameAnswer() throws Exception {
    String expired = code("keit");
    transaction.executeWithoutResult(
        status ->
            jdbc.update(
                "update generic.user_security set reset_code_expires_at = ? where id_user = ?",
                java.time.OffsetDateTime.now().minusSeconds(1), id("keit")));
    List<String> answers = new ArrayList<>();
    for (String code : List.of(expired, "ABCDEFGH", "typed", "", "ABCD0123", "x".repeat(10000))) {
      HttpResponse<String> response = reset(code, NEW, "en");
      assertThat(response.statusCode()).as(code).isEqualTo(404);
      answers.add(JSON.readTree(response.body()).path("title").asText());
    }
    HttpResponse<String> missing =
        send("PUT", "/auth/password/reset", "{\"newPassword\":\"" + NEW + "\"}", null);
    assertThat(missing.statusCode()).isEqualTo(404);
    answers.add(JSON.readTree(missing.body()).path("title").asText());
    assertThat(answers).containsOnly("The code is not valid, has expired or has already been used");
    assertThat(reset(expired, NEW, "es").body()).contains("ha caducado");
    login("keit", OLD);
  }

  @Test
  void onlyAnAdministratorGetsACodeAndNotForABlockedAccount() throws Exception {
    String path = "/users/id/" + id("keit") + "/reset-password";
    assertThat(send("PUT", path, null, bearer(login("keit", OLD))).statusCode()).isEqualTo(403);
    assertThat(send("PUT", path, null, null).statusCode()).isEqualTo(401);
    String admin = bearer(login("admin", OLD));
    assertThat(
            send("PUT", "/users/id/" + UUID.randomUUID() + "/reset-password", null, admin)
                .statusCode())
        .isEqualTo(404);

    for (String[] action : new String[][] {{"ban", "unban"}, {"disable", "enable"}}) {
      String code = code("keit");
      String account = "/users/id/" + id("keit") + "/";
      assertThat(send("PUT", account + action[0], null, admin).statusCode()).isEqualTo(200);
      Map<String, Object> blocked = security("keit");
      HttpResponse<String> refused = send("PUT", path, null, admin, "Accept-Language", "es");
      assertThat(refused.statusCode()).isEqualTo(400);
      assertThat(refused.body()).contains("desactivada o bloqueada");
      assertThat(reset(code, NEW, "en").statusCode()).isEqualTo(404);
      assertThat(security("keit")).isEqualTo(blocked);
      assertThat(send("PUT", account + action[1], null, admin).statusCode()).isEqualTo(200);
      assertThat(reset(code, NEW, "en").statusCode()).as("still cancelled").isEqualTo(404);
    }
  }

  @Test
  void aCodeEndsTheLockButNeverABan() throws Exception {
    String before = code("keit");
    for (String code : new String[] {before, null}) { // from before the lock, and from during it
      for (int i = 0; i < 10; i++) {
        tryLogin("keit", "wrong");
      }
      assertThat(security("keit").get("LOCKED_UNTIL")).isNotNull();
      assertThat(tryLogin("keit", OLD).statusCode()).isEqualTo(401);
      assertThat(reset(code == null ? code("keit") : code, OLD, "en").statusCode()).isEqualTo(200);
      assertThat(security("keit"))
          .containsEntry("LOCKED_UNTIL", null)
          .containsEntry("LOGIN_ATTEMPTS", 0);
      login("keit", OLD);
    }

    String code = code("keit");
    String admin = bearer(login("admin", OLD));
    send("PUT", "/users/id/" + id("keit") + "/ban", null, admin);
    assertThat(reset(code, NEW, "en").statusCode()).isEqualTo(404);
    assertThat(security("keit")).containsEntry("BANNED", true);
  }

  // At the same time

  @Test
  void aBlockIsNotLostNorLeavesASession() throws Exception {
    String admin = bearer(login("admin", OLD));
    String account = "/users/id/" + id("keit") + "/";
    for (int i = 0; i < 20; i++) {
      boolean ban = i % 2 == 0;
      JsonNode open = login("keit", OLD);
      List<HttpResponse<String>> answers =
          together(
              () -> tryLogin("keit", OLD),
              () -> refresh(open),
              () -> tryLogin("keit", "wrong"),
              () -> send("PUT", account + (ban ? "ban" : "disable"), null, admin));

      assertThat(answers.get(3).statusCode()).isEqualTo(200);
      assertThat(security("keit"))
          .containsEntry("BANNED", ban)
          .containsEntry("ENABLED", ban);
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from generic.user_sessions where id_user = ?",
                  Integer.class, id("keit")))
          .isZero();
      send("PUT", account + (ban ? "unban" : "enable"), null, admin);
    }
  }

  @Test
  void verifyingOrANewPasswordDoesNotUndoABlock() throws Exception {
    String account = "/users/id/" + id("keit") + "/";
    for (int i = 0; i < 20; i++) {
      boolean ban = i % 2 == 0;
      String token = "token" + i;
      transaction.executeWithoutResult(
          status -> {
            jdbc.update("update generic.users set password = ? where username = 'keit'", "{noop}" + OLD);
            jdbc.update(
                "update generic.user_security set enabled = true, banned = false, ban_date = null,"
                    + " ban_reason = null, verification_token = null where id_user = ?",
                id("keit"));
            jdbc.update(
                "update generic.user_security set enabled = false, verification_token = ? where id_user = ?",
                token, id("other"));
          });
      JsonNode open = login("keit", OLD);
      String code = code("keit");
      String admin = bearer(login("admin", OLD)); // here: only the last five sessions are kept
      String other = "/users/id/" + id("other") + "/";
      List<HttpResponse<String>> answers =
          together(
              () -> reset(code, NEW, "en"),
              () -> change(open, OLD, NEW, "en"),
              () -> send("PUT", "/auth/verify?t=" + token, null, null),
              () -> send("PUT", account + (ban ? "ban" : "disable"), "{\"reason\":\"why\"}", admin),
              () -> send("PUT", other + "disable", null, admin));

      assertThat(answers.get(3).statusCode()).isEqualTo(200);
      assertThat(answers.get(4).statusCode()).isEqualTo(200);
      assertThat(security("keit"))
          .containsEntry("BANNED", ban)
          .containsEntry("ENABLED", ban)
          .containsEntry("BAN_REASON", ban ? "why" : null)
          .containsEntry("RESET_CODE", null);
      assertThat(security("other"))
          .containsEntry("ENABLED", false)
          .containsEntry("VERIFICATION_TOKEN", null);
      assertThat(send("GET", "/users/me", null, bearer(open)).statusCode()).isEqualTo(401);
    }
  }

  @Test
  void simultaneousFailedLoginsAreAllCounted() throws Exception {
    Callable<HttpResponse<String>> wrong = () -> tryLogin("keit", "wrong");
    together(wrong, wrong, wrong, wrong, wrong, wrong, wrong);
    assertThat(security("keit")).containsEntry("LOGIN_ATTEMPTS", 7);
  }

  @Test
  void simultaneousFailedLoginsLockTheAccountOnce() throws Exception {
    Callable<HttpResponse<String>> wrong = () -> tryLogin("keit", "wrong");
    for (int i = 0; i < 3; i++) {
      together(wrong, wrong, wrong, wrong, wrong, wrong);
    }
    assertThat(security("keit")).containsEntry("LOGIN_ATTEMPTS", 10);
    Object until = security("keit").get("LOCKED_UNTIL");
    assertThat(until).isNotNull();
    together(wrong, wrong, () -> tryLogin("keit", OLD), wrong);
    assertThat(security("keit"))
        .containsEntry("LOGIN_ATTEMPTS", 10)
        .containsEntry("LOCKED_UNTIL", until);
  }

  @Test
  void aCodeSentTwiceAtTheSameTimeWorksOnce() throws Exception {
    for (int i = 0; i < 10; i++) {
      String code = code("keit");
      assertThat(together(() -> reset(code, OLD, "en"), () -> reset(code, NEW, "en")))
          .extracting(HttpResponse::statusCode)
          .containsExactlyInAnyOrder(200, 404);
    }
  }

  @SafeVarargs
  private static List<HttpResponse<String>> together(Callable<HttpResponse<String>>... requests)
      throws Exception {
    try (ExecutorService threads = Executors.newFixedThreadPool(requests.length)) {
      List<HttpResponse<String>> answers = new ArrayList<>();
      for (Future<HttpResponse<String>> answer : threads.invokeAll(List.of(requests))) {
        answers.add(answer.get());
      }
      return answers;
    }
  }

  private UUID id(String username) {
    return jdbc.queryForObject(
        "select id from generic.users where username = ?", UUID.class, username);
  }

  private Map<String, Object> security(String username) {
    return jdbc.queryForMap(
        "select * from generic.user_security where id_user = ?", id(username));
  }

  private String code(String username) throws Exception {
    HttpResponse<String> response =
        send("PUT", "/users/id/" + id(username) + "/reset-password", null,
            bearer(login("admin", OLD)));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JSON.readTree(response.body()).path("content").asText();
  }

  private HttpResponse<String> reset(String code, String password, String language)
      throws Exception {
    String body = "{\"code\":\"%s\",\"newPassword\":\"%s\"}".formatted(code, password);
    return send("PUT", "/auth/password/reset", body, null, "Accept-Language", language);
  }

  private static String body(String current, String password) {
    return "{\"currentPassword\":\"%s\",\"newPassword\":\"%s\"}".formatted(current, password);
  }

  private HttpResponse<String> change(
      JsonNode login, String current, String password, String language) throws Exception {
    return send("PUT", "/users/me/password", body(current, password), bearer(login),
        "Accept-Language", language);
  }

  private JsonNode login(String username, String password) throws Exception {
    HttpResponse<String> response = tryLogin(username, password);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return JSON.readTree(response.body()).path("content");
  }

  private HttpResponse<String> tryLogin(String username, String password) throws Exception {
    String body = "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password);
    return send("POST", "/auth/login", body, null);
  }

  private HttpResponse<String> refresh(JsonNode login) throws Exception {
    return send("POST", "/auth/refresh", null, bearer(login),
        JwtConstants.JWT_REFRESH, login.path("refreshToken").asText());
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
