package dev.barrikeit.service.dto;

import dev.barrikeit.core.data.dto.BaseDto;
import dev.barrikeit.core.validation.Password;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder(toBuilder = true)
public class ResetPasswordDto extends BaseDto {

  /** Not validated: without one, the answer is the same as with a wrong one. */
  private String code;

  @Password @NotBlank private String newPassword;
}
