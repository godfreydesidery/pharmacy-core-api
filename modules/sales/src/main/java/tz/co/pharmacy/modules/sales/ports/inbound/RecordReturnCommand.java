package tz.co.pharmacy.modules.sales.ports.inbound;

import java.util.List;
import java.util.UUID;

/**
 * Goods of a sale coming back. {@code refundCurrency} null refunds in the base currency; otherwise
 * it names a foreign currency the sale was tendered in, and the refund is paid in it.
 *
 * <p>The refund goes back the way the sale was paid (see {@code SaleReturnView.refunds}). {@code
 * refundMethod} is optional: when given it must be a way the sale was paid other than INSURANCE
 * (CREDIT and ACCOUNT_CREDIT both mean the customer's account), else 422 {@code
 * refund_method_not_allowed}.
 *
 * <p>{@code cashRefundMethod} (owner's decision of 6 Dec 2026, api#144): how the refund's cash
 * share is paid when not in cash, because the drawer cannot pay it: MOBILE_MONEY, VOUCHER (a new
 * voucher holding the share; its code comes back once, as {@code voucherCode}) or ACCOUNT_CREDIT
 * (the customer's account, for a customer's sale). Null pays the cash share in cash; a cash share
 * more than the drawer holds is then refused (422 {@code refund_exceeds_drawer}). Other values, or
 * ACCOUNT_CREDIT without a customer, or a foreign {@code refundCurrency}: 422 {@code
 * cash_refund_method_not_allowed}. The owner's decision of 6 Dec 2026 (api#154): it is taken only
 * when a plain cash refund would be refused with {@code refund_exceeds_drawer}; when the drawer can
 * pay, no drawer is kept, or the refund has no cash share, 422 {@code
 * cash_refund_method_not_needed}.
 *
 * <p>{@code refundReference} (api#154): for {@code cashRefundMethod} MOBILE_MONEY, the customer's
 * phone number or the M-Pesa transaction code the money went to, at most 64 characters; required
 * then (422 {@code refund_reference_required}), kept on the refund share and so in the audit trail.
 * Ignored otherwise.
 */
public record RecordReturnCommand(
    UUID saleUid,
    String reason,
    PaymentMethod refundMethod,
    List<ReturnLineCommand> lines,
    String refundCurrency,
    PaymentMethod cashRefundMethod,
    String refundReference) {

  public RecordReturnCommand(
      UUID saleUid, String reason, PaymentMethod refundMethod, List<ReturnLineCommand> lines) {
    this(saleUid, reason, refundMethod, lines, null, null, null);
  }

  public RecordReturnCommand(
      UUID saleUid,
      String reason,
      PaymentMethod refundMethod,
      List<ReturnLineCommand> lines,
      String refundCurrency) {
    this(saleUid, reason, refundMethod, lines, refundCurrency, null, null);
  }
}
