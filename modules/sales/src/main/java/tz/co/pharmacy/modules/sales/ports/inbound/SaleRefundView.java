package tz.co.pharmacy.modules.sales.ports.inbound;

import java.math.BigDecimal;

/**
 * One share of a return's refund: the way the sale was paid and what went back by it, in base.
 * INSURANCE came off the claim, CREDIT and ACCOUNT_CREDIT went to the customer's account, VOUCHER
 * onto the voucher named by reference (masked: its last four characters), the one credited (the
 * replacement of a lost voucher it was owed to); the rest was paid out by that method. {@code
 * originalReference} is the voucher the sale was paid with (masked like {@code reference}) when the
 * refund went onto the voucher that replaced it (api#148), else null. {@code insteadOf} is CASH
 * when the cash share was paid by {@code method} because the drawer could not pay it (api#144),
 * else null.
 */
public record SaleRefundView(
    PaymentMethod method,
    BigDecimal amount,
    String reference,
    PaymentMethod insteadOf,
    String originalReference) {

  public SaleRefundView(PaymentMethod method, BigDecimal amount, String reference) {
    this(method, amount, reference, null, null);
  }
}
