package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import dev.barrikeit.util.constants.ExceptionConstants;
import dev.barrikeit.util.exceptions.GenericException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.RequestDispatcher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Runs the whole application, on H2: languages, sorting, API docs, addresses and health. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:web;INIT=CREATE SCHEMA IF NOT EXISTS generic",
      "spring.datasource.driverClassName=org.h2.Driver",
      "spring.jpa.database=H2",
      "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.flyway.enabled=false",
      "logging.file.path=target/logs",
      "server.servlet.context-path=/",
      "security.rate-limit.enabled=false"
    })
class WebTest {

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String API = "/api/v1";
  private static final int USERS = 30;

  /** Nothing in the application throws a GenericException: it is there for the projects. */
  @TestConfiguration
  static class Errors {
    @RestController
    static class ErrorController {
      @GetMapping("/public/generic-key")
      void key() {
        throw new GenericException(HttpStatus.CONFLICT, ExceptionConstants.ERROR_USER_DEACTIVATE_HIMSELF);
      }

      @GetMapping("/public/generic-args")
      void args() {
        throw new GenericException(
            HttpStatus.CONFLICT, URI.create("urn:x"), "Title", ExceptionConstants.ERROR_NOT_FOUND, 7);
      }

      @GetMapping("/public/generic-text")
      void text() {
        throw new GenericException(HttpStatus.CONFLICT, "A {plain} text");
      }
    }
  }

  @LocalServerPort int port;
  @Autowired JdbcTemplate jdbc;
  @Autowired @Qualifier("springSecurityFilterChain") Filter security;
  @Autowired TransactionTemplate transaction; // the pool does not commit by itself

  private final Locale serverLanguage = Locale.getDefault();

  @BeforeEach
  void createUsers() {
    transaction.executeWithoutResult(
        status -> {
          for (int i = 0; i < USERS; i++) {
            UUID id = UUID.randomUUID();
            jdbc.update(
                "insert into generic.users (id, username, email, password) values (?, ?, ?, ?)",
                id, "user" + i, "user" + i + "@example.com", "{noop}secret");
            jdbc.update(
                "insert into generic.user_security (id_user, enabled, banned, login_attempts)"
                    + " values (?, ?, ?, 0)",
                id, i % 3 != 1, i % 5 == 2);
          }
          jdbc.update("insert into generic.roles (id, code, name) values (900, 'ADM', 'Admin')");
          jdbc.update( // only an administrator can search
              "insert into generic.user_roles (id_user, id_role)"
                  + " select id, 900 from generic.users where username = 'user0'");
        });
  }

  @AfterEach
  void deleteUsers() {
    Locale.setDefault(serverLanguage);
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("delete from generic.user_sessions");
          jdbc.update("delete from generic.user_roles");
          jdbc.update("delete from generic.roles");
          jdbc.update("delete from generic.user_security");
          jdbc.update("delete from generic.users");
        });
  }

  @Test
  void theParameterWinsOverTheHeaderAndOtherLanguagesGetEnglish() throws Exception {
    for (Locale server : List.of(Locale.ENGLISH, Locale.of("es", "ES"), Locale.FRANCE)) {
      Locale.setDefault(server);
      assertLanguage("es", "?language=es", null);
      assertLanguage("es", "?language=es", "en");
      assertLanguage("en", "?language=en", "es");
      assertLanguage("en", "?language=fr", "es");
      assertLanguage("en", "?language=", null);
      assertLanguage("en", "?language=%25%00", null);
      assertLanguage("en", "", null);
      assertLanguage("es", "", "es-MX");
      assertLanguage("es", "", "fr, es;q=0.5");
      assertLanguage("en", "", "es;q=0.2, en");
      assertLanguage("en", "", "fr");
      assertLanguage("en", "", "*");
      assertLanguage("en", "", "%%%");
    }
  }

  /** One text of the application, one of core and one of Bean Validation. */
  private void assertLanguage(String expected, String query, String header) throws Exception {
    String[] language = header == null ? new String[0] : new String[] {"Accept-Language", header};
    boolean english = expected.equals("en");
    assertThat(send("PUT", API + "/auth/verify" + (query.isEmpty() ? "?" : query + "&") + "t=no", null, language).body())
        .contains(english ? "The code is not valid" : "digo no es v");
    String login = API + "/auth/login" + query;
    assertThat(send("POST", login, "{\"username\":\"nobody\",\"password\":\"x\"}", language).body())
        .contains(english ? "Incorrect username" : "Usuario o contrase");
    assertThat(send("POST", login, "{\"username\":\"\",\"password\":\"x\"}", language).body())
        .contains(english ? "must not be blank" : "no debe estar vac");
  }

  @Test
  void theTextsOfTheApplicationAreTranslated() throws Exception {
    String token = login("user0");
    assertText("GET", "/roles", token, "Endpoint disabled", "Endpoint deshabilitado");
    assertText("GET", "/roles/id/1", token, "Endpoint disabled", "Endpoint deshabilitado");
    assertText("GET", "/users", token, "Endpoint disabled", "Endpoint deshabilitado");
    assertText("GET", "/roles/code/NO", token, "Entity not found, NO", "No se ha encontrado");
    assertText("GET", "/users/id/" + new UUID(0, 1), token, "Entity not found, ", "No se ha encontrado");
    for (String search : List.of("banned:x", "banned%3Ex")) {
      assertText("GET", "/users?search=" + search, token, "banned is not a valid search filter", "banned no es un filtro");
    }
    assertText("GET", "/users?search=nope:x", token, "nope is not a valid search filter", "nope no es un filtro");
    assertText("GET", "/users?sort=nope", token, "nope is not a valid sort field", "nope no es un criterio");
    assertText("GET", "/users?search=nonsense", token, "A parameter of", "Un par");
    assertText("POST", "/auth/check", null, "token is missing", "Falta el token");
    assertText("POST", "/auth/logout", null, "token is missing", "Falta el token");
    assertText("GET", "/public/generic-key", null, "your own account", "tu propia cuenta");
    assertText("GET", "/public/generic-args", null, "not found, 7", "entidad, 7");
    assertText("GET", "/public/generic-text", null, "A {plain} text", "A {plain} text");
    assertText("POST", "/auth/logout", token, "Logout completed", "Logout finalizado");
    assertThat(send("POST", API + "/auth/logout", null).statusCode()).isEqualTo(401);
  }

  @Test
  void unusualSearchesAnswer400AndAPagePastTheEnd200() throws Exception {
    String token = login("user0");
    for (String[] search :
        new String[][] {
          {"search=unpaged:zz", "unpaged is not a valid search", "unpaged no es un filtro"},
          {"page=2147483647&size=2000", "page number is too high", "demasiado alto"},
          {"sort=%25s%25d", "%s%d is not a valid sort", "%s%d no es un criterio"},
          {"search=username:a%00b", "username is not a valid search", "username no es un filtro"}
        }) {
      String path = "/users?" + search[0];
      assertThat(send("GET", API + path, null, "Authorization", token).statusCode())
          .as(path)
          .isEqualTo(400);
      assertText("GET", path, token, search[1], search[2]);
    }
    assertThat(users("?page=1000", token)).isEmpty();
  }

  private void assertText(String method, String path, String token, String english, String spanish)
      throws Exception {
    String query = API + path + (path.contains("?") ? "&" : "?") + "language=";
    String[] headers = token == null ? new String[0] : new String[] {"Authorization", token};
    assertThat(send(method, query + "en", null, headers).body()).contains(english);
    assertThat(send(method, query + "es", null, headers).body()).contains(spanish);
  }

  @Test
  void sortingByAFlagReachesEveryUserOnce() throws Exception {
    String token = login("user0");
    for (String flag : List.of("banned", "enabled")) {
      for (String direction : List.of("asc", "desc")) {
        Set<String> names = new HashSet<>();
        Boolean last = null;
        for (int page = 0; page < 6; page++) {
          String query = "?sort=" + flag + "," + direction + "&size=5&page=" + page;
          for (JsonNode user : users(query, token)) {
            names.add(user.path("username").asText());
            boolean value = user.path("security").path(flag).asBoolean();
            if (last != null && last != value) {
              assertThat(value).isEqualTo(direction.equals("asc"));
            }
            last = value;
          }
        }
        assertThat(names).as(flag + " " + direction).hasSize(USERS);
      }
      assertThat(users("?sort=" + flag + "&search=unpaged:true", token)).hasSize(USERS);
      assertThat(users("?sort=" + flag + "&search=banned:true;enabled:true", token)).hasSize(4);
    }
  }

  @Test
  void sortingByRolesUsesTheFirstCodeOfEachUser() throws Exception {
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("insert into generic.roles (id, code, name) values (901, 'AAA', 'First')");
          jdbc.update("insert into generic.roles (id, code, name) values (902, 'BBB', 'Second')");
          jdbc.update("insert into generic.roles (id, code, name) values (903, 'CCC', 'Third')");
          for (String userRole :
              List.of("user1 903", "user1 902", "user2 901", "user2 903", "user7 903")) {
            String[] parts = userRole.split(" ");
            jdbc.update(
                "insert into generic.user_roles (id_user, id_role)"
                    + " select id, ? from generic.users where username = ?",
                Integer.valueOf(parts[1]), parts[0]);
          }
        });
    String token = login("user0");
    for (String all : List.of("", "unpaged:true;")) {
      assertThat(names(users("?sort=roles&search=" + all + "username:user", token)))
          .hasSize(all.isEmpty() ? 20 : USERS);
      assertThat(names(users("?sort=roles&search=" + all + "roles:CCC", token)))
          .containsExactly("user2", "user1", "user7");
      assertThat(names(users("?sort=roles,desc&search=" + all + "roles:CCC", token)))
          .containsExactly("user7", "user1", "user2");
      assertThat(names(users("?sort=banned&sort=roles&search=" + all + "roles:CCC", token)))
          .containsExactly("user1", "user2", "user7");
    }
    JsonNode answer =
        JSON.readTree(
            send("GET", API + "/users?sort=roles&size=7&search=banned:true", null,
                "Authorization", token).body());
    assertThat(answer.path("content").path("totalElements").asInt()).isEqualTo(6);
    assertThat(answer.path("content").path("sort").path("sorted").asBoolean()).isTrue();
    assertThat(names(answer.path("content").path("content"))).hasSize(6).contains("user12");
  }

  @Test
  void aUserMustHaveAllTheRolesOfASearch() throws Exception {
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("insert into generic.roles (id, code, name) values (901, 'AAA', 'First')");
          jdbc.update("insert into generic.roles (id, code, name) values (902, 'BBB', 'Second')");
          for (String userRole :
              List.of("user1 901", "user1 902", "user2 901", "user2 902", "user3 901", "user4 902")) {
            String[] parts = userRole.split(" ");
            jdbc.update(
                "insert into generic.user_roles (id_user, id_role)"
                    + " select id, ? from generic.users where username = ?",
                Integer.valueOf(parts[1]), parts[0]);
          }
        });
    String token = login("user0");
    for (String operator : List.of(":", "!", "%3E", "%3C", "%3D")) { // it makes no difference
      String first = "roles" + operator + "AAA;";
      String second = "roles" + operator + "BBB;";
      assertFound(token, first, "user1", "user2", "user3");
      assertFound(token, first + first, "user1", "user2", "user3");
      assertFound(token, first + second + first, "user1", "user2");
      assertFound(token, "banned:true;" + first + "username:user;" + second, "user2");
      assertFound(token, first + "roles" + operator + "NOP;");
    }
    assertTimeout(
        Duration.ofSeconds(10),
        () -> {
          assertFound(token, "roles:AAA;roles:BBB;".repeat(150), "user1", "user2");
          assertFound(token, "roles:AAA;" + "banned:true;enabled:true;".repeat(150), "user2");
        });
  }

  /** Searches with and without a sort by roles, and also checks the total. */
  private void assertFound(String token, String search, String... expected) throws Exception {
    for (String sort : List.of("username", "roles&sort=username")) {
      String query = API + "/users?size=2&sort=" + sort + "&search=" + search;
      JsonNode page =
          JSON.readTree(send("GET", query, null, "Authorization", token).body()).path("content");
      assertThat(page.path("totalElements").asInt(-1)).as(query).isEqualTo(expected.length);
      assertThat(names(users("?sort=" + sort + "&search=" + search, token)))
          .as(query)
          .containsExactlyInAnyOrder(expected);
    }
  }

  private static List<String> names(JsonNode users) {
    List<String> names = new ArrayList<>();
    users.forEach(user -> names.add(user.path("username").asText()));
    return names;
  }

  @Test
  void sortingByRolesReachesEveryUserOnceAlsoWithSeveralRoles() throws Exception {
    transaction.executeWithoutResult(
        status -> {
          jdbc.update("insert into generic.roles (id, code, name) values (901, 'AAA', 'First')");
          jdbc.update("insert into generic.roles (id, code, name) values (902, 'BBB', 'Second')");
          jdbc.update("insert into generic.roles (id, code, name) values (903, 'CCC', 'Third')");
          jdbc.update(
              "insert into generic.user_roles (id_user, id_role)"
                  + " select s.id_user, r.id from generic.user_security s, generic.roles r"
                  + " where r.id > 900 and (r.code = 'BBB' or s.enabled)"); // two thirds have three roles
        });
    String token = login("user0");
    for (String direction : List.of("asc", "desc")) {
      List<String> names = new ArrayList<>();
      for (int page = 0; page < 6; page++) {
        for (JsonNode user : users("?sort=roles," + direction + "&size=5&page=" + page, token)) {
          names.add(user.path("username").asText());
        }
      }
      assertThat(names).as(direction).hasSize(USERS).doesNotHaveDuplicates();
    }
  }

  @Test
  void aFailedLoginDoesNotChangeABan() throws Exception {
    String columns = "select ban_date, ban_reason, login_attempts, banned from generic.user_security"
        + " s join generic.users u on u.id = s.id_user where username = 'user2'";
    for (int attempts : new int[] {3, 10}) {
      transaction.executeWithoutResult(
          status ->
              jdbc.update(
                  "update generic.user_security set ban_date = timestamp '2020-01-01 00:00:00',"
                      + " ban_reason = 'spam', login_attempts = ? where banned", attempts));
      Map<String, Object> before = jdbc.queryForMap(columns);
      HttpResponse<String> response = tryLogin("user2", "wrong");
      assertThat(response.statusCode()).isEqualTo(401);
      assertThat(response.body()).contains("Incorrect username or password");
      assertThat(jdbc.queryForMap(columns)).isEqualTo(before);
    }
  }

  @Test
  void theApiDocsAreJsonAndDescribeTheHeader() throws Exception {
    HttpResponse<String> response = anonymous("GET", API + "/public/api-docs");
    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode paths = JSON.readTree(response.body()).path("paths");
    for (String path : List.of("/auth/login", "/users/id/{id}/ban", "/roles/code/{code}")) {
      assertThat(paths.has(API + path)).as(path).isTrue();
    }
    assertThat(paths.path(API + "/auth/login").toString()).contains("app-called-service");
    assertThat(paths.path(API + "/version").toString()).doesNotContain("app-called-service");

    HttpResponse<String> page = anonymous("GET", API + "/public/swagger-ui/index.html");
    assertThat(page.statusCode()).isEqualTo(200);
    assertThat(page.headers().firstValue("Content-Security-Policy").orElseThrow())
        .contains("style-src 'self' 'unsafe-inline'", "img-src 'self' data:")
        .doesNotContain("script-src");
    for (String path : List.of("/public/api-docs", "/public/swagger-uix", "/version", "/users")) {
      assertThat(anonymous("GET", API + path).headers().allValues("Content-Security-Policy"))
          .as(path)
          .containsExactly("default-src 'self'");
    }
  }

  @Test
  void noOtherFormatThanJsonIsAnswered() throws Exception {
    for (String type : List.of("application/yaml", "application/xml", "text/html")) {
      assertThat(send("GET", API + "/version", null, "Accept", type).statusCode())
          .as(type)
          .isEqualTo(406);
    }
  }

  @Test
  void datesKeepTheirFormat() throws Exception {
    JsonNode answer = JSON.readTree(tryLogin("user0", "secret").body());
    assertThat(answer.path("timestamp").isNumber()).isTrue();
    assertThat(answer.path("content").path("expireAt").isIntegralNumber()).isTrue();
    String token = "Bearer " + answer.path("content").path("token").asText();
    assertThat(send("GET", API + "/users/user0", null, "Authorization", token).body())
        .containsPattern("\"loginDate\":\"\\d\\d/\\d\\d/\\d{4} \\d\\d:\\d\\d:\\d\\d\"");
  }

  @Test
  void unknownAddressesAnswer404WithATokenAnd401Without() throws Exception {
    String token = login("user0");
    for (String path :
        List.of(API + "/nope", "/nope", "/version", "/users/user0", "/roles/code/ADM", "/")) {
      for (String method : List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")) {
        assertThat(send(method, path, null, "Authorization", token).statusCode())
            .as(method + " " + path)
            .isEqualTo(404);
        assertThat(send(method, path, null).statusCode()).as(method + " " + path).isEqualTo(401);
      }
    }
  }

  /** In a separate Tomcat, Spring Boot forwards to it: with a 401, a failure looked like an ended session. */
  @Test
  void onlyTheForwardOfAnErrorOpensTheErrorPage() throws Exception {
    assertThat(forward("/error", 500)).isEqualTo(200); // it got through
    assertThat(forward("/error", null)).isEqualTo(401);
    assertThat(forward(API + "/users/me", null)).isEqualTo(401);
    assertThat(send("GET", "/error", null).statusCode()).isEqualTo(401);
  }

  /** Without a token. */
  private int forward(String path, Integer error) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
    request.addHeader("app-called-service", "generic");
    request.setDispatcherType(DispatcherType.FORWARD);
    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, error);
    MockHttpServletResponse response = new MockHttpServletResponse();
    security.doFilter(request, response, new MockFilterChain());
    return response.getStatus();
  }

  @Test
  void onlyTheHealthChecksArePublic() throws Exception {
    for (String path : List.of("", "/liveness", "/readiness")) {
      HttpResponse<String> response = anonymous("GET", "/actuator/health" + path);
      assertThat(response.statusCode()).as(path).isEqualTo(200);
      assertThat(response.body()).contains("\"UP\"").doesNotContain("components", "details");
    }
    for (String path : List.of("", "/info", "/health/db", "/health/nope", "/env")) {
      assertThat(send("GET", "/actuator" + path, null).statusCode()).as(path).isEqualTo(401);
      assertThat(anonymous("GET", "/actuator" + path).statusCode()).as(path).isIn(400, 401);
    }
  }

  private JsonNode users(String query, String token) throws Exception {
    HttpResponse<String> response =
        send("GET", API + "/users" + query, null, "Authorization", token);
    assertThat(response.statusCode()).as(query + " " + response.body()).isEqualTo(200);
    return JSON.readTree(response.body()).path("content").path("content");
  }

  private String login(String username) throws Exception {
    HttpResponse<String> response = tryLogin(username, "secret");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return "Bearer " + JSON.readTree(response.body()).path("content").path("token").asText();
  }

  private HttpResponse<String> tryLogin(String username, String password) throws Exception {
    String body = "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password);
    return send("POST", API + "/auth/login", body);
  }

  /** With Tomcat 11, whoever read the first parameter got an exception, and it was a 500. */
  @Test
  void aBadlyEncodedParameterIsABadRequest() throws Exception {
    String login = "{\"username\":\"a\",\"password\":\"b\"}";
    for (String query : new String[] {"?x=%FF", "?&&=&"}) {
      for (HttpResponse<String> response :
          List.of(
              anonymous("GET", "/actuator/health" + query),
              send("GET", API + "/version" + query, null),
              send("POST", API + "/auth/login" + query, login))) {
        assertThat(response.statusCode()).as(response.uri().toString()).isEqualTo(400);
        assertThat(response.body()).contains("\"type\":\"urn:error:bad-request\"");
      }
    }
  }

  private HttpResponse<String> send(String method, String path, String body, String... headers)
      throws Exception {
    HttpRequest.Builder request =
        request(method, path, body)
            .header("app-called-service", "generic")
            .header("Content-Type", "application/json");
    if (headers.length > 0) request.headers(headers);
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** Without the application's header or a token. */
  private HttpResponse<String> anonymous(String method, String path) throws Exception {
    return CLIENT.send(
        request(method, path, null).build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest.Builder request(String method, String path, String body) {
    return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
        .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
  }
}
