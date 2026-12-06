package tz.co.pharmacy.modules.sales.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.modules.sales.ports.inbound.PaymentMethod;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/**
 * One share of a return's refund, by the way the sale was paid; {@code reference} is the voucher's
 * code for a VOUCHER share (the voucher credited), else null. {@code insteadOf} is CASH when the
 * cash share was paid by {@code method} because the drawer could not pay it (api#144), else null;
 * {@code originalReference} the voucher the share was owed to when the money went onto the voucher
 * that replaced it (api#148), else null.
 */
@Entity
@Table(name = "sale_return_refunds", schema = "sales")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SaleReturnRefund extends TenantEntity {

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "return_id", nullable = false)
  private SaleReturn saleReturn;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, updatable = false)
  private PaymentMethod method;

  @Column(nullable = false, updatable = false, precision = 14, scale = 2)
  private BigDecimal amount;

  private String reference;

  @Enumerated(EnumType.STRING)
  @Column(updatable = false)
  private PaymentMethod insteadOf;

  private String originalReference;

  public SaleReturnRefund(PaymentMethod method, BigDecimal amount, String reference) {
    this(method, amount, reference, null);
  }

  public SaleReturnRefund(
      PaymentMethod method, BigDecimal amount, String reference, PaymentMethod insteadOf) {
    this.method = method;
    this.amount = amount;
    this.reference = reference;
    this.insteadOf = insteadOf;
  }

  /**
   * The share went onto {@code code}, the voucher that replaced the one it was owed to: the
   * reference names it, and the code it was owed to is kept.
   */
  public void creditedTo(String code) {
    if (code != null && reference != null && !code.equalsIgnoreCase(reference)) {
      this.originalReference = reference;
      this.reference = code;
    }
  }

  /** The way the sale was paid that this share stands for, as the split counts it. */
  public PaymentMethod owedMethod() {
    return insteadOf != null ? insteadOf : method;
  }

  /** The voucher the share was owed to (null unless a VOUCHER share), as the split counts it. */
  public String owedReference() {
    if (insteadOf != null) {
      return null;
    }
    return originalReference != null ? originalReference : reference;
  }

  void attachTo(SaleReturn saleReturn) {
    this.saleReturn = saleReturn;
  }
}
