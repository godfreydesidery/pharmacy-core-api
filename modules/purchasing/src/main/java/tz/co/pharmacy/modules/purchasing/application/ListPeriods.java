package tz.co.pharmacy.modules.purchasing.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.platform.kernel.Clocks;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.TenantCalendar;

/** When the everyday lists let a finished document go, and the days a history covers. */
@Component
@RequiredArgsConstructor
class ListPeriods {

  /** Goods received longer ago than this are in the history only (owner, 27 Dec 2026). */
  static final Duration RECENT = Duration.ofHours(12);

  private final TenantCalendar calendar;

  /** Goods received from this instant on are still on the everyday lists. */
  static Instant recentSince() {
    return Clocks.now().minus(RECENT);
  }

  /** From {@code from} (inclusive) up to {@code before} (exclusive); null is open. */
  record Period(Instant from, Instant before) {}

  /** The pharmacy's own days from {@code from} to {@code to}, both whole; 422 invalid_period. */
  Period of(LocalDate from, LocalDate to) {
    if (from != null && to != null && to.isBefore(from)) {
      throw Refusal.invalid("invalid_period", "to is before from.", "to");
    }
    return new Period(
        from == null ? null : from.atStartOfDay(calendar.zone()).toInstant(),
        to == null ? null : to.plusDays(1).atStartOfDay(calendar.zone()).toInstant());
  }
}
