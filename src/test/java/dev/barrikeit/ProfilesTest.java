package dev.barrikeit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** The settings that each profile ends up with. */
class ProfilesTest {

  private static final String[] H2 = {
    "--spring.datasource.url=jdbc:h2:mem:profiles;INIT=CREATE SCHEMA IF NOT EXISTS generic",
    "--spring.datasource.driverClassName=org.h2.Driver",
    "--spring.jpa.database=H2",
    "--spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
    "--spring.jpa.hibernate.ddl-auto=create-drop",
    "--spring.flyway.enabled=false",
    "--logging.file.path=target/logs",
    "--server.port=0"
  };

  @Configuration
  static class Empty {}

  @BeforeEach
  void withoutSettingsFromOutside() {
    assumeTrue(System.getenv("JWT_SECRET") == null, "JWT_SECRET is set on this computer");
    assumeTrue(System.getenv("SPRING_PROFILES_ACTIVE") == null, "a profile is set");
  }

  @Test
  void devIsTheDefault() {
    try (ConfigurableApplicationContext context = settings()) {
      Environment env = context.getEnvironment();
      assertThat(env.getProperty("security.jwt.secret")).startsWith("dev-only-secret");
      assertThat(env.getProperty("security.jwt.expiration")).isEqualTo("86400");
      assertThat(env.getProperty("security.jwt.expiration-refresh")).isEqualTo("604800");
    }
  }

  @Test
  void prodTakesTheSecretFromOutside() {
    try (ConfigurableApplicationContext context =
        settings("--spring.profiles.active=prod", "--JWT_SECRET=from-outside")) {
      Environment env = context.getEnvironment();
      assertThat(env.getProperty("security.jwt.secret")).isEqualTo("from-outside");
      assertThat(env.getProperty("security.jwt.expiration")).isEqualTo("600");
      assertThat(env.getProperty("security.jwt.expiration-refresh")).isEqualTo("604800");
      assertThat(env.getProperty("server.servlet.context-path")).isEqualTo("/");
    }
  }

  @Test
  void noProfileLogsTheQueries() {
    for (String profile : new String[] {"dev", "prod", "staging"}) {
      try (ConfigurableApplicationContext context =
          settings("--spring.profiles.active=" + profile, "--JWT_SECRET=from-outside")) {
        assertThat(
                context.getEnvironment().getProperty("spring.jpa.properties.hibernate.show_sql"))
            .as(profile)
            .isEqualTo("false");
      }
    }
  }

  @Test
  void outsideDevItDoesNotStartWithoutASecret() {
    for (String profile : new String[] {"prod", "staging"}) {
      SpringApplicationBuilder application = new SpringApplicationBuilder(Main.class).profiles(profile);
      assertThatThrownBy(() -> application.run(H2).close())
          .as(profile)
          .hasStackTraceContaining("security.jwt.secret is required");
    }
  }

  @Test
  void anEmptyOrShortSecretIsRefusedInEveryProfile() {
    for (String profile : new String[] {"prod", "dev"}) {
      for (String secret : new String[] {"", "too-short-secret"}) {
        String[] args = Arrays.copyOf(H2, H2.length + 1);
        args[H2.length] = "--JWT_SECRET=" + secret;
        SpringApplicationBuilder application =
            new SpringApplicationBuilder(Main.class).profiles(profile);
        assertThatThrownBy(() -> application.run(args).close())
            .as(profile + " '" + secret + "'")
            .hasStackTraceContaining("security.jwt.secret is required");
      }
    }
  }

  private static ConfigurableApplicationContext settings(String... args) {
    return new SpringApplicationBuilder(Empty.class).web(WebApplicationType.NONE).run(args);
  }
}
