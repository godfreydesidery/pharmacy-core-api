package tz.co.pharmacy.modules.sales.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.limits.SharedWindows;

/**
 * Wrong voucher codes at the till (QA-SALES-3, api#105): a voucher is a bearer instrument, so
 * guessing codes is limited. Each cashier at each branch may type {@code limit} unknown codes in
 * {@code window}; the next is refused 429 {@code voucher_attempts_exceeded} with a retry time for
 * {@code lockFor}, even for a right code. The count is in the shared windows ({@code
 * platform.rate_windows}), so every instance of the API sees it, and a failure stays counted though
 * the sale that met it rolls back.
 */
@Component
class VoucherAttempts {

  private static final String KIND = "voucher-code";

  private final SharedWindows windows;
  private final Clock clock;
  private final int limit;
  private final Duration window;
  private final Duration lockFor;

  VoucherAttempts(
      SharedWindows windows,
      Clock clock,
      @Value("${pharmacy.vouchers.wrong-code-limit:5}") int limit,
      @Value("${pharmacy.vouchers.wrong-code-window:PT15M}") Duration window,
      @Value("${pharmacy.vouchers.wrong-code-lock:PT15M}") Duration lockFor) {
    this.windows = windows;
    this.clock = clock;
    this.limit = limit;
    this.window = window;
    this.lockFor = lockFor;
  }

  /** Refuses 429 while this cashier at this branch is locked out of voucher codes. */
  void requireAllowed(String field) {
    Instant now = clock.instant();
    Optional<Duration> locked = windows.lockedFor(KIND, key(), now);
    if (locked.isPresent()) {
      long seconds = Math.max(1, locked.get().toSeconds());
      throw Refusal.tooManyRequests(
              "voucher_attempts_exceeded",
              "Too many wrong voucher codes; try again in "
                  + Math.max(1, (seconds + 59) / 60)
                  + " minute(s).",
              field,
              seconds)
          .with("limit", limit)
          .with("windowMinutes", window.toMinutes());
    }
  }

  /** Counts one unknown code typed by this cashier at this branch. */
  void wrongCode() {
    windows.fail(KIND, key(), limit, window, lockFor, clock.instant());
  }

  private static String key() {
    UUID tenant = ExecutionContext.requireTenant();
    UUID user = ExecutionContext.actor() == null ? null : ExecutionContext.actor().uid();
    UUID branch = ExecutionContext.branchUid().orElse(null);
    return tenant + ":" + user + ":" + branch;
  }
}
