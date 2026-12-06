package tz.co.pharmacy.delivery.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import tz.co.pharmacy.platform.kernel.Clocks;
import tz.co.pharmacy.platform.kernel.Warnings;

/**
 * The success envelope of every response: whether it succeeded, a code, a message and the data.
 * {@code warnings}: what the request did that a person should see (a price saved below the
 * medicine's cost, {@code below_cost}); absent when there is none.
 */
public record ApiResponse<T>(
    boolean success,
    String code,
    String message,
    Instant timestamp,
    T data,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Warnings.Warning> warnings) {

  public ApiResponse(boolean success, String code, String message, Instant timestamp, T data) {
    this(success, code, message, timestamp, data, Warnings.drain());
  }

  public static <T> ApiResponse<T> ok(T data, String message) {
    return new ApiResponse<>(true, "OK", message, now(), data);
  }

  public static ApiResponse<Void> ok(String message) {
    return new ApiResponse<>(true, "OK", message, now(), null);
  }

  public static <T> ApiResponse<T> created(T data, String message) {
    return new ApiResponse<>(true, "CREATED", message, now(), data);
  }

  private static Instant now() {
    return Clocks.now().truncatedTo(ChronoUnit.MILLIS);
  }
}
