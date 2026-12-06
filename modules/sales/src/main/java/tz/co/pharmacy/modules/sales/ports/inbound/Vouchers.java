package tz.co.pharmacy.modules.sales.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/**
 * Vouchers and gift cards: sold for money (a liability until spent), then spent at the till as a
 * VOUCHER tender whose reference is the code.
 */
public interface Vouchers {

  /**
   * Issues a voucher paid by {@code paidBy} (CASH, MOBILE_MONEY, CARD, BANK_TRANSFER). Its answer
   * is the only one that carries the full code, for the seller to hand to the holder (QA-SALES-5).
   */
  VoucherView issue(IssueVoucherCommand command);

  /** The pharmacy's vouchers, each code masked ({@code ••••} and its last four characters). */
  Page<VoucherView> list(PageQuery query);

  /** Voids an unspent voucher (refunded or lost); its balance stays as a liability to clear. */
  /**
   * Voids a voucher (QA-FIN-2): {@code reason} is required (422 reason_required); a voucher of
   * another branch is not found (404 voucher_not_found); one that still holds money needs a
   * manager's approval (403 approval_required, action VOUCHER_VOID) and its balance leaves the
   * books' vouchers outstanding (event voucher.voided). 422 voucher_not_active when it is no longer
   * active.
   */
  VoucherView voidVoucher(UUID uid, String reason);

  /**
   * A lost voucher voided and reissued (owner's decision of 6 Dec 2026): the old voucher becomes
   * VOID with {@code reason} and names the new one ({@code replacedByVoucherUid}); a new voucher
   * holds the old one's balance, expiry, holder and branch under a new generated code and names the
   * old one ({@code replacesVoucherUid}). The answer is the new voucher with its code in full, the
   * one time it is shown, as {@link #issue} does; the old code is never shown again. The books move
   * the balance between the two inside 2300 (unchanged overall); the reissue is audited
   * (VOUCHER_REISSUED). 422 reason_required, voucher_not_active (void or spent), voucher_expired;
   * 404 voucher_not_found (also for another branch's voucher); above the approval limit 403
   * approval_required, action VOUCHER_REISSUE, amount the balance, reference {@code "Voucher
   * ••••XXXX"}.
   */
  VoucherView reissue(UUID uid, String reason);

  record IssueVoucherCommand(
      String code,
      BigDecimal value,
      LocalDate expiresOn,
      String holderName,
      PaymentMethod paidBy) {}

  /**
   * A voucher. {@code code} is masked ({@code ••••7K2Q}) everywhere but in the answer to {@link
   * #issue} and {@link #reissue}: the code spends the voucher (QA-SALES-5). {@code
   * replacesVoucherUid}: the lost voucher this one was reissued for; {@code replacedByVoucherUid}:
   * the voucher this one was reissued as (both null otherwise). A reissued voucher's {@code paidBy}
   * is REISSUE; one issued for a return's cash share the drawer could not pay is REFUND (its code
   * is shown in full once, in the return's answer).
   */
  record VoucherView(
      UUID uid,
      String code,
      BigDecimal initialValue,
      BigDecimal balance,
      LocalDate expiresOn,
      String holderName,
      String paidBy,
      String status,
      Instant createdAt,
      String createdBy,
      UUID replacesVoucherUid,
      UUID replacedByVoucherUid) {}
}
