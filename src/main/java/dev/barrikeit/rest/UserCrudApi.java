package dev.barrikeit.rest;

import dev.barrikeit.core.rest.Response;
import dev.barrikeit.service.dto.BanDto;
import dev.barrikeit.service.dto.ChangePasswordDto;
import dev.barrikeit.service.dto.UserDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

@Tag(name = "Users (CRUD)", description = "CRUD related endpoints for users")
@SecurityRequirement(name = "bearerAuth")
@RequestMapping("/users")
public interface UserCrudApi {

  @Operation(summary = "List users", description = "Disabled in this API")
  @ApiResponse(responseCode = "403", description = "Endpoint disabled, or not an administrator")
  @GetMapping(params = {"!page", "!size", "!sort", "!search"})
  Response<List<UserDto>> findAll();

  @Operation(summary = "The logged-in user")
  @ApiResponse(
      responseCode = "200",
      description = "Found",
      content = @Content(schema = @Schema(implementation = UserDto.class)))
  @GetMapping("/me")
  Response<UserDto> findOwn(@Parameter(hidden = true) UUID id);

  @Operation(
      summary = "Change your own password",
      description = "Ends all your sessions, including this one: log in again.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Password changed"),
      @ApiResponse(
          responseCode = "400",
          description =
              "Wrong current password, or a new one that is not valid or is the same as the current"),
      @ApiResponse(responseCode = "429", description = "Too many attempts")
  })
  @PutMapping("/me/password")
  Response<Void> changePassword(
      @Parameter(hidden = true) UUID id, @RequestBody @Valid ChangePasswordDto passwords);

  @Operation(summary = "Find user by id", description = "Your own, unless you are an administrator")
  @ApiResponses({
      @ApiResponse(
          responseCode = "200",
          description = "Found",
          content = @Content(schema = @Schema(implementation = UserDto.class))),
      @ApiResponse(responseCode = "403", description = "Neither an administrator nor that user"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @GetMapping("/id/{id}")
  Response<UserDto> findById(@PathVariable("id") UUID id);

  @Operation(
      summary = "Find user by username",
      description = "Your own, unless you are an administrator")
  @ApiResponses({
      @ApiResponse(
          responseCode = "200",
          description = "Found",
          content = @Content(schema = @Schema(implementation = UserDto.class))),
      @ApiResponse(responseCode = "403", description = "Neither an administrator nor that user"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @GetMapping("/{username}")
  Response<UserDto> findByUsername(@PathVariable("username") String username);

  @Operation(summary = "Disable a user and end their sessions")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Disabled"),
      @ApiResponse(responseCode = "400", description = "Own account"),
      @ApiResponse(responseCode = "403", description = "Not an administrator"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @PutMapping("/id/{id}/disable")
  Response<UserDto> disable(@PathVariable("id") UUID id);

  @Operation(summary = "Enable a user")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Enabled"),
      @ApiResponse(responseCode = "403", description = "Not an administrator"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @PutMapping("/id/{id}/enable")
  Response<UserDto> enable(@PathVariable("id") UUID id);

  @Operation(summary = "Ban a user and end their sessions")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Banned"),
      @ApiResponse(responseCode = "400", description = "Own account, or reason too long"),
      @ApiResponse(responseCode = "403", description = "Not an administrator"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @PutMapping("/id/{id}/ban")
  Response<UserDto> ban(
      @PathVariable("id") UUID id, @RequestBody(required = false) @Valid BanDto ban);

  @Operation(summary = "Lift a ban, and the lock of too many failed logins")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Neither banned nor locked"),
      @ApiResponse(responseCode = "403", description = "Not an administrator"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @PutMapping("/id/{id}/unban")
  Response<UserDto> unban(@PathVariable("id") UUID id);

  @Operation(
      summary = "Get a code for a user to set a new password",
      description =
          "Give it to the user, who sends it to PUT /auth/password/reset. It works once and for a"
              + " limited time, and replaces the previous one. The current password works until then.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The code"),
      @ApiResponse(responseCode = "400", description = "The account is disabled or banned"),
      @ApiResponse(responseCode = "403", description = "Not an administrator"),
      @ApiResponse(responseCode = "404", description = "Unknown user")
  })
  @PutMapping("/id/{id}/reset-password")
  Response<String> createResetCode(@PathVariable("id") UUID id);
}
