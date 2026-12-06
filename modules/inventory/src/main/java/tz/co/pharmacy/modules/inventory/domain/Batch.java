package tz.co.pharmacy.modules.inventory.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/**
 * A batch (lot) of a product, with its expiry (null for a product without one) and unit cost; any
 * branch may hold some of it.
 */
@Getter
@Entity
@Table(schema = "inventory", name = "batches")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Batch extends TenantEntity {

  private UUID productUid;
  private String batchNumber;
  private LocalDate expiryDate;
  private BigDecimal unitCost;
  private boolean quarantined;
  private String quarantineReason;
  private Instant quarantinedAt;
  private String quarantinedBy;

  public Batch(UUID productUid, String batchNumber, LocalDate expiryDate, BigDecimal unitCost) {
    this.productUid = productUid;
    this.batchNumber = batchNumber;
    this.expiryDate = expiryDate;
    this.unitCost = Amounts.money(unitCost);
  }

  /**
   * The owner's decision of 6 Dec 2026: the one cost at which the {@code held} units of the batch
   * (on the shelves of every branch and in transit between them) and {@code quantity} more worth
   * {@code value} together are worth exactly what they were, to {@code scale} decimals; empty when
   * the weighted average falls between two minor units. The same cost always averages exactly. A
   * receipt never re-costs a batch by rounding, so no gain or loss is ever posted for it.
   */
  public Optional<BigDecimal> averagedWith(long held, int quantity, BigDecimal value, int scale) {
    return CostShare.average(unitCost, Math.max(held, 0), value, quantity, scale);
  }

  /**
   * QA-STOCK-3: the batch costs exactly {@code unitCost}, a cost {@link CostShare} worked out so
   * that the units it holds are worth what came in, not a cent more or less. Not rounded again.
   */
  public void costAt(BigDecimal unitCost) {
    this.unitCost = unitCost;
  }

  /** Recalled: kept on hand but never sold, transferred or transformed until released. */
  public void quarantine(String reason, Instant at, String by) {
    this.quarantined = true;
    this.quarantineReason = reason;
    this.quarantinedAt = at;
    this.quarantinedBy = by;
  }

  public void release() {
    this.quarantined = false;
    this.quarantineReason = null;
    this.quarantinedAt = null;
    this.quarantinedBy = null;
  }

  /**
   * Whether the batch may no longer be sold on {@code day}: its expiry date is the first day it may
   * not be sold, dispensed or moved for sale (owner's decision of 29 Nov 2026), so a batch is
   * expired on its expiry date and after.
   */
  public boolean expiredOn(LocalDate day) {
    return expiryDate != null && !expiryDate.isAfter(day);
  }
}
