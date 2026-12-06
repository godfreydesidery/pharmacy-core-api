package tz.co.pharmacy.modules.catalogue.domain;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Entity;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/**
 * A price list: the default for a customer type, or one customer's special prices. Items set a
 * product's price from a minimum quantity (quantity breaks); products without an item take the
 * list's percentage on the base price.
 */
@Getter
@Entity
@Table(schema = "catalogue", name = "price_lists")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PriceList extends TenantEntity {

  private String name;
  private String customerType;
  private UUID customerUid;
  private String customerName;

  /** For a medicine the plan has no price for: null blocks it, 0 sells at Normal Sale, else ±%. */
  private BigDecimal adjustmentPercent;

  /** The insurer whose members' sales take this plan by default; null for none. */
  private UUID payerUid;

  private String payerName;

  private LocalDate validFrom;
  private LocalDate validTo;
  private boolean active = true;

  /**
   * When the plan was held (the owner's decision of 6 Dec 2026): on its first day it held prices
   * that needed a manager's DEEP_PRICE approval then. A held plan prices no sale until a manager
   * releases it or a save passes the deep-price check. Null: not held.
   */
  private java.time.Instant heldAt;

  /** Why it is held, as a manager reads it; null when not held. */
  private String heldReason;

  /**
   * The start date still to be checked: set when a save leaves the plan to start later (its prices
   * were not judged then), cleared once the daily check has judged them. Null: nothing to check.
   */
  private LocalDate startCheckOn;

  @OneToMany(mappedBy = "priceList", cascade = CascadeType.ALL, orphanRemoval = true)
  @OrderBy("productUid, minQuantity")
  private List<PriceListItem> items = new ArrayList<>();

  public PriceList(String name) {
    this.name = name;
  }

  public void forPayer(UUID payerUid, String payerName) {
    this.payerUid = payerUid;
    this.payerName = payerUid == null ? null : payerName;
  }

  public void change(
      String name,
      String customerType,
      UUID customerUid,
      String customerName,
      BigDecimal adjustmentPercent,
      LocalDate validFrom,
      LocalDate validTo,
      boolean active) {
    this.name = name;
    this.customerType = customerType;
    this.customerUid = customerUid;
    this.customerName = customerName;
    this.adjustmentPercent = adjustmentPercent;
    this.validFrom = validFrom;
    this.validTo = validTo;
    this.active = active;
  }

  /**
   * Replaces the items. An item of the same product and minimum quantity is kept and repriced, not
   * deleted and inserted again: Hibernate inserts before it deletes, so re-adding it would break
   * the unique (list, product, minimum quantity) key.
   */
  public void items(List<PriceListItem> replacement) {
    java.util.Map<String, PriceListItem> wanted = new java.util.LinkedHashMap<>();
    for (PriceListItem item : replacement) {
      wanted.put(item.key(), item);
    }
    items.removeIf(item -> !wanted.containsKey(item.key()));
    for (PriceListItem item : items) {
      item.reprice(wanted.remove(item.key()).getPrice());
    }
    for (PriceListItem item : wanted.values()) {
      item.attachTo(this);
      items.add(item);
    }
  }

  /** Whether it is held until a manager approves its deep prices. */
  public boolean isHeld() {
    return heldAt != null;
  }

  /** Held from {@code at}, for {@code reason}. */
  public void hold(java.time.Instant at, String reason) {
    this.heldAt = at;
    this.heldReason = reason;
  }

  /** Released: it prices sales again. */
  public void release() {
    this.heldAt = null;
    this.heldReason = null;
  }

  /** Its start has been checked. */
  public void startChecked() {
    this.startCheckOn = null;
  }

  /**
   * Saved, its deep prices judged now or left for the start: no longer held, and {@code
   * startCheckOn} the start date still to check (null when none).
   */
  public void saved(LocalDate startCheckOn) {
    release();
    this.startCheckOn = startCheckOn;
  }

  /**
   * Whether it prices sales on {@code day}: {@link #validOn} and its start, if still to check, not
   * yet due. A plan whose first day has come before the start check has judged it prices nothing
   * until then (QA-PRICE-11, api#155): its deep prices are not used unapproved.
   */
  public boolean pricesOn(LocalDate day) {
    return validOn(day) && (startCheckOn == null || day.isBefore(startCheckOn));
  }

  /** Switched on, in its dates on {@code day}, and not held. */
  public boolean validOn(LocalDate day) {
    return active
        && heldAt == null
        && (validFrom == null || !day.isBefore(validFrom))
        && (validTo == null || !day.isAfter(validTo));
  }
}
