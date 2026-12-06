package tz.co.pharmacy.modules.sales.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/** Prepaid value, sold for money and spent at the till by its code until the balance is used. */
@Getter
@Entity
@Table(schema = "sales", name = "vouchers")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Voucher extends TenantEntity {

  private String code;
  private BigDecimal initialValue;
  private BigDecimal balance;
  private LocalDate expiresOn;
  private String holderName;
  private String paidBy;
  private String status;

  /** Where it was sold (null for vouchers sold before branches were recorded). */
  private UUID branchUid;

  /** The lost voucher this one was reissued for, or null (owner's decision of 6 Dec 2026). */
  private UUID replacesVoucherUid;

  /** The voucher this one was reissued as when it was lost, or null. */
  private UUID replacedByVoucherUid;

  /** What {@link #paidBy} says of a reissued voucher: no money came in for it. */
  public static final String REISSUED = "REISSUE";

  /**
   * What {@link #paidBy} says of a voucher issued for a return's cash share the drawer could not
   * pay (api#144): no money came in for it; the return booked its value.
   */
  public static final String REFUND = "REFUND";

  public Voucher(
      String code,
      BigDecimal value,
      LocalDate expiresOn,
      String holderName,
      String paidBy,
      UUID branchUid) {
    this.code = code;
    // 0.001 would round to 0.00 (QA-API-3): refused, never rounded into another amount.
    Amounts.requireMinorUnits(value, "value");
    this.initialValue = Amounts.money(value);
    this.balance = Amounts.money(value);
    this.expiresOn = expiresOn;
    this.holderName = holderName;
    this.paidBy = paidBy;
    this.status = "ACTIVE";
    this.branchUid = branchUid;
  }

  public void spend(BigDecimal amount) {
    this.balance = Amounts.money(balance.subtract(amount));
    if (balance.signum() == 0) {
      this.status = "SPENT";
    }
  }

  /**
   * A return of a sale paid with this voucher: the voucher's share of the refund goes back onto its
   * balance, so the liability the ledger books back (2300) is the customer's to spend again. A
   * used-up voucher becomes spendable again; a voided one stays void.
   */
  public void refunded(BigDecimal amount) {
    this.balance = Amounts.money(balance.add(amount));
    if ("SPENT".equals(status) && balance.signum() > 0) {
      this.status = "ACTIVE";
    }
  }

  public void voided() {
    this.status = "VOID";
  }

  /**
   * A new voucher for what is left on {@code lost}: its balance, expiry, holder and branch, under a
   * new code. Nothing was paid for it ({@link #REISSUED}), so no shift counts its cash.
   */
  public static Voucher reissueOf(Voucher lost, String code) {
    Voucher voucher =
        new Voucher(
            code,
            lost.getBalance(),
            lost.getExpiresOn(),
            lost.getHolderName(),
            REISSUED,
            lost.getBranchUid());
    voucher.replacesVoucherUid = lost.getUid();
    return voucher;
  }

  /**
   * Voided because it was lost, and reissued as {@code replacement}: its balance moved to the
   * replacement, so none is left here (QA-SALES-7, api#148: shown once, not on both).
   */
  public void replacedBy(Voucher replacement) {
    this.status = "VOID";
    this.replacedByVoucherUid = replacement.getUid();
    this.balance = Amounts.money(BigDecimal.ZERO);
  }
}
