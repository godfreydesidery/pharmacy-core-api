package tz.co.pharmacy.modules.fx.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/**
 * A provider rate the automatic refresh held because it is more than the allowed change from the
 * rate in use (owner's decision of 6 Dec 2026): units of {@code quote} per 1 {@code base}, not used
 * until a manager accepts it. {@code previousRate} is the rate that was in use when it arrived.
 */
@Getter
@Entity
@Table(schema = "fx", name = "pending_rates")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PendingRate extends TenantEntity {

  public static final String PENDING = "PENDING";
  public static final String ACCEPTED = "ACCEPTED";
  public static final String REJECTED = "REJECTED";

  /** A later refresh came back within the allowed change of the rate in use. */
  public static final String CLEARED = "CLEARED";

  /** A later refresh, still past the allowed change, brought another rate. */
  public static final String REPLACED = "REPLACED";

  private String base;
  private String quote;

  @Column(precision = 24, scale = 10)
  private BigDecimal rate;

  @Column(precision = 24, scale = 10)
  private BigDecimal previousRate;

  @Column(precision = 12, scale = 2)
  private BigDecimal changePercent;

  private String source;
  private LocalDate arrivedOn;
  private String status;
  private Instant decidedAt;
  private String decidedBy;
  private UUID decidedByUid;

  public PendingRate(
      String base,
      String quote,
      BigDecimal rate,
      BigDecimal previousRate,
      BigDecimal changePercent,
      String source,
      LocalDate arrivedOn) {
    this.base = base;
    this.quote = quote;
    this.rate = rate;
    this.previousRate = previousRate;
    this.changePercent = changePercent;
    this.source = source;
    this.arrivedOn = arrivedOn;
    this.status = PENDING;
  }

  public boolean pending() {
    return PENDING.equals(status);
  }

  /** Settles a pending rate as {@code outcome}, by {@code actor} (a sign-in or a service). */
  public void settle(String outcome, Instant at, String actor, UUID actorUid) {
    this.status = outcome;
    this.decidedAt = at;
    this.decidedBy = actor;
    this.decidedByUid = actorUid;
  }
}
