package dev.barrikeit.config;

import dev.barrikeit.core.security.config.SecurityProperties;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Contact;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@OpenAPIDefinition(
    info =
        @Info(
            title = "Generic Boot API",
            version = "v1",
            description = "API documentation for Generic Boot services.",
            contact = @Contact(name = "Barrikeit", url = "https://github.com/barrikeit")))
@SecurityScheme(
    name = "bearerAuth",
    type = SecuritySchemeType.HTTP,
    scheme = "bearer",
    bearerFormat = "JWT",
    in = SecuritySchemeIn.HEADER)
public class OpenApiConfig {

  /** The header that AppHeaderValidatorFilter asks for, with its value already written. */
  @Bean
  public OpenApiCustomizer appHeader(
      ApplicationProperties.ServerProperties server, SecurityProperties security) {
    String version = server.getServlet().getApiPath() + "/version";
    SecurityProperties.AppValidatorFilterProperties header = security.getAppValidatorFilter();
    return openApi ->
        openApi.getPaths().entrySet().stream()
            .filter(path -> !path.getKey().equals(version))
            .flatMap(path -> path.getValue().readOperations().stream())
            .forEach(
                operation ->
                    operation.addParametersItem(
                        new HeaderParameter()
                            .name(header.getAppHeaderName())
                            .required(true)
                            .schema(new StringSchema()._default(header.getAppSelfName()))));
  }
}
