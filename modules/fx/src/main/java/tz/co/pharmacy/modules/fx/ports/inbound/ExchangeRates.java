package tz.co.pharmacy.modules.fx.ports.inbound;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/** The current tenant's exchange rates. */
public interface ExchangeRates {

  /**
   * Units of {@code quote} per 1 {@code base}: the latest rate effective on or before {@code on},
   * or the inverse of the latest opposite rate; 1 when the currencies are the same. Refuses with
   * 422 rate_missing (field {@code currency}) when there is none.
   */
  BigDecimal rate(String base, String quote, LocalDate on);

  /** The rate in force with its date, source and whether it is stale (older than 7 days). */
  LatestRateView latest(String base, String quote, LocalDate on);

  /**
   * {@code amount} in {@code from} as {@code to}, rounded half-even to {@code to}'s minor units.
   */
  BigDecimal convert(BigDecimal amount, String from, String to, LocalDate on);

  /**
   * The realised exchange difference, in {@code base}, of settling {@code foreignAmount} at {@code
   * settlementRate} after booking it at {@code bookedRate} (both base units per 1 foreign unit):
   * settled base value minus booked base value. For a payable a positive difference is a loss; for
   * a receivable it is a gain.
   */
  BigDecimal realisedDifference(
      BigDecimal foreignAmount, BigDecimal bookedRate, BigDecimal settlementRate, String base);

  /** The number of decimals amounts in {@code currency} are rounded to (ISO 4217). */
  int minorUnits(String currency);

  /** Newest first; {@code quote} filters by either side of the pair when given. */
  Page<RateView> list(String quote, PageQuery query);

  /**
   * Records (or replaces the same day's) manual rate; source MANUAL. A rate against the tenant's
   * base currency is recorded foreign → base only ({@code USD/TZS}, TZS per 1 USD), the direction
   * the refresh stores and conversions read: {@code TZS/USD} is refused with 422 rate_direction
   * (field {@code base}, members {@code expectedBase} and {@code expectedQuote}), so a pair has one
   * row per source and day (QA-FX-6, api#159). A rate more than {@code
   * pharmacy.fx.max-rate-change-percent} (20%) from the pair's rate in force that day (direct or
   * inverse) needs a manager (QA-FX-1): 403 approval_required, action FX_RATE_JUMP, amount the
   * change in percent, reference {@code "USD/TZS 2650"} (pair and new rate), with members {@code
   * previousRate}, {@code rate}, {@code changePercent} and {@code maxChangePercent}. Refused, the
   * rate is not saved and the till keeps the last one. An approved jump is audited
   * (EXCHANGE_RATE_JUMP, old and new rate).
   */
  RateView record(RateCommand command);

  /**
   * Pulls today's rates of every accepted currency against the tenant's base from the rate
   * provider, stored as {@code foreign → base}; empty when no provider is configured. Returns the
   * rates stored and used.
   *
   * <p>A provider rate more than the allowed change from the rate in use is held, not used (owner's
   * decision of 6 Dec 2026): the old rate stays in use, the new one is kept as the pair's pending
   * rate (audited EXCHANGE_RATE_HELD) and the managers are told (event {@code fx.rate_held}). A
   * later refresh within the allowed change of the rate in use clears the pending rate (CLEARED,
   * audited EXCHANGE_RATE_HOLD_CLEARED) and is used; one still past it replaces the pending rate
   * (REPLACED). A manual rate within the allowed change of a pending rate clears it too.
   */
  List<RateView> refresh();

  /** The held rates waiting for a manager, newest first. */
  List<PendingRateView> pending();

  /**
   * A manager accepts a held rate: it is recorded as the pair's rate from today, with the
   * provider's source, and used from now on; audited EXCHANGE_RATE_ACCEPTED (old and new rate). 404
   * pending_rate_not_found; 409 pending_rate_settled (member {@code outcome}: ACCEPTED, REJECTED,
   * CLEARED or REPLACED) when it was already accepted, rejected, cleared or replaced.
   */
  RateView accept(UUID pendingUid);

  /**
   * A manager rejects a held rate: it is never used and the old rate stays; audited
   * EXCHANGE_RATE_REJECTED. Refuses as {@link #accept(UUID)}.
   */
  PendingRateView reject(UUID pendingUid);
}
