package dev.barrikeit.security.auth;

import dev.barrikeit.core.rest.Response;
import dev.barrikeit.core.security.rest.dto.JwtDto;
import dev.barrikeit.core.security.rest.dto.LoginDto;
import dev.barrikeit.core.security.rest.dto.RegisterDto;
import dev.barrikeit.core.security.util.JwtConstants;
import dev.barrikeit.service.dto.ResetPasswordDto;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

@Tag(name = "Authentication", description = "Endpoints for user authentication and session management")
@RequestMapping("/auth")
public interface AuthApi {
  @Operation(summary = "Register a new user",
      description = "Answers with a token, which works once, within 24 hours by default. After that, registering again"
          + " with the same email replaces the account that nobody verified.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Registered successfully",
          content = @Content(schema = @Schema(implementation = String.class)))
  })
  @PostMapping("/register")
  Response<String> register(@RequestBody @Valid RegisterDto registerDto);

  @Operation(summary = "Verify email using token")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Verified successfully"),
      @ApiResponse(responseCode = "404", description = "The token is not valid, has expired or has already been used"),
      @ApiResponse(responseCode = "429", description = "Too many requests from the same address")
  })
  @PutMapping("/verify")
  Response<Void> verify(@RequestParam("t") String token);

  @Operation(
      summary = "Set a new password with a code",
      description =
          "The code is the one that an administrator gets with PUT /users/id/{id}/reset-password. It"
              + " works once and for a limited time; case, spaces and hyphens are ignored. Ends all"
              + " the sessions of the user, and the lock of too many failed logins. It never enables or"
              + " unbans the account.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Password changed"),
      @ApiResponse(responseCode = "400", description = "The new password is not valid"),
      @ApiResponse(responseCode = "404", description = "Wrong, used or expired code"),
      @ApiResponse(responseCode = "429", description = "Too many attempts")
  })
  @PutMapping("/password/reset")
  Response<Void> resetPassword(@RequestBody @Valid ResetPasswordDto resetPasswordDto);

  @Operation(summary = "Login and obtain JWT tokens",
      description = "By default, 10 wrong passwords in a row lock the account for 30 minutes. Meanwhile the right one"
          + " gets the same answer as a wrong one. The open sessions go on.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Authenticated",
          content = @Content(schema = @Schema(implementation = JwtDto.class))),
      @ApiResponse(responseCode = "401", description = "Wrong username or password, or the account is disabled or banned"),
      @ApiResponse(responseCode = "429", description = "Too many requests from the same address")
  })
  @PostMapping("/login")
  Response<JwtDto> login(@RequestBody @Valid LoginDto loginDto);

  @Operation(summary = "Refresh access token using refresh token", security = {@SecurityRequirement(name = "bearerAuth")})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Refreshed",
          content = @Content(schema = @Schema(implementation = JwtDto.class)))
  })
  @PostMapping("/refresh")
  Response<JwtDto> refresh(
      HttpServletRequest request,
      @Parameter(description = "Refresh token", required = true)
      @RequestHeader(name = JwtConstants.JWT_REFRESH) String refreshToken);

  @Operation(summary = "Logout current session", security = {@SecurityRequirement(name = "bearerAuth")})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Logged out")
  })
  @PostMapping("/logout")
  Response<Void> logout(HttpServletRequest request);

  @Operation(summary = "Check current session and return user info", security = {@SecurityRequirement(name = "bearerAuth")})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Active session",
          content = @Content(schema = @Schema(implementation = JwtDto.class))),
      @ApiResponse(responseCode = "401", description = "The token is missing, expired or not valid, or its session has ended")
  })
  @PostMapping("/check")
  Response<JwtDto> checkSession(HttpServletRequest request);
}
