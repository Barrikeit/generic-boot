package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.barrikeit.core.security.util.JwtConstants;
import dev.barrikeit.model.domain.Role;
import dev.barrikeit.model.repository.RoleRepository;
import dev.barrikeit.service.UserCrudService;
import dev.barrikeit.service.dto.UserDto;
import dev.barrikeit.service.dto.UserSecurityDto;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Runs the whole application, on H2: sessions of blocked users, searches and error texts. */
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
  private static final String PASSWORD = "Secret!123";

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

  @BeforeEach
  void createUsers() {
    transaction.executeWithoutResult(
        status -> {
          createUser("keit", true, false);
          createUser("KEITH", true, false);
          createUser("banned", true, true);
          createUser("disabled", false, false);
        });
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("admin", null));
  }

  @AfterEach
  void deleteUsers() {
    SecurityContextHolder.clearContext();
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("delete from generic.user_sessions");
          jdbc.update("delete from generic.user_security");
          jdbc.update("delete from generic.users");
        });
  }

  @Test
  void disablingAUserEndsTheirSessions() throws Exception {
    JsonNode login = login("keit");
    JsonNode other = login("KEITH");

    toggle("keit", true, false);

    assertThat(flags("keit")).containsEntry("ENABLED", false).containsEntry("BANNED", false);
    assertThat(users(login).statusCode()).isEqualTo(401);
    assertThat(refresh(login).statusCode()).isEqualTo(401);
    assertThat(users(other).statusCode()).isEqualTo(200);
  }

  @Test
  void banningAUserEndsTheirSessions() throws Exception {
    JsonNode login = login("keit");

    toggle("keit", false, true); // stays enabled

    assertThat(flags("keit")).containsEntry("ENABLED", true).containsEntry("BANNED", true);
    assertThat(users(login).statusCode()).isEqualTo(401);
    assertThat(refresh(login).statusCode()).isEqualTo(401);
  }

  @Test
  void aUserWhoIsNotBlockedKeepsTheirSessions() throws Exception {
    JsonNode login = login("keit");

    toggle("keit", false, false);

    assertThat(users(login).statusCode()).isEqualTo(200);
    assertThat(refresh(login).statusCode()).isEqualTo(200);
  }

  @Test
  void failedLoginsLockTheAccountButDoNotEndItsSessions() throws Exception {
    JsonNode login = login("keit");

    for (int i = 0; i < 11; i++) {
      assertThat(tryLogin("keit", "wrong", "en").statusCode()).isEqualTo(401);
    }

    assertThat(tryLogin("keit", PASSWORD, "en").body()).contains("The account is locked");
    assertThat(flags("keit")).containsEntry("BANNED", true);
    assertThat(users(login).statusCode()).isEqualTo(200);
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

  private Map<String, Object> flags(String username) {
    return jdbc.queryForMap(
        "select s.enabled, s.banned from generic.user_security s"
            + " join generic.users u on u.id = s.id_user where u.username = ?",
        username);
  }

  /** As an administrator: {@code enabled} is the state to leave, {@code banned} the new one. */
  private void toggle(String username, boolean enabled, boolean banned) {
    users.toggleEnableUser(
        UserDto.builder()
            .username(username)
            .email("unused@example.com") // the service rejects any email that is in use
            .roles(Set.of())
            .security(UserSecurityDto.builder().enabled(enabled).banned(banned).build())
            .build());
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
    return send("GET", "/users?search=", null, bearer(login));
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
