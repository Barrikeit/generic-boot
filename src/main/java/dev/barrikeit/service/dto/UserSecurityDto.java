package dev.barrikeit.service.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.barrikeit.core.data.dto.BaseDto;
import dev.barrikeit.util.constants.UtilConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder(toBuilder = true)
public class UserSecurityDto extends BaseDto {

  @JsonFormat(pattern = UtilConstants.PATTERN_DATE_TIME)
  private OffsetDateTime registrationDate;

  /** For the service that sends or returns it. Whoever has it can enable the account. */
  @JsonIgnore private String verificationToken;

  @NotNull @Builder.Default private boolean enabled = false;

  @NotNull @Builder.Default private Integer loginAttempts = 0;

  @JsonFormat(pattern = UtilConstants.PATTERN_DATE_TIME)
  private OffsetDateTime loginDate;

  @Schema(
      description =
          "Until when failed logins keep the account locked. Only administrators get it, and only"
              + " while it is locked: otherwise it is not in the answer.")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  @JsonFormat(pattern = UtilConstants.PATTERN_DATE_TIME)
  private OffsetDateTime lockedUntil;

  @NotNull @Builder.Default private boolean banned = false;

  @JsonFormat(pattern = UtilConstants.PATTERN_DATE_TIME)
  private OffsetDateTime banDate;

  private String banReason;
}
