package tz.co.pharmacy.modules.finance.application;

import java.util.Arrays;
import java.util.Locale;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * How real money moves: paid out (an expense, a supplier payment) or paid in by a customer on
 * account, and the money account it comes from or goes into. Only these: a free-text method once
 * let "CREDIT" credit customer receivables and a typo post to cash (adversarial review MON-14), and
 * a customer's "payment" by CREDIT, VOUCHER or INSURANCE move receivables against 1100, 2300 or
 * 1110 with no money behind it (QA-FIN-9). It never touches a receivable.
 */
enum PaidFrom {
  CASH(Postings.CASH),
  BANK_TRANSFER(Postings.BANK),
  CARD(Postings.BANK),
  CHEQUE(Postings.BANK),
  MOBILE_MONEY(Postings.MOBILE_MONEY);

  private final String accountCode;

  PaidFrom(String accountCode) {
    this.accountCode = accountCode;
  }

  String accountCode() {
    return accountCode;
  }

  /** The method named, or {@code otherwise} when blank; 422 invalid_payment_method otherwise. */
  static PaidFrom parse(String method, PaidFrom otherwise, String field) {
    if (method == null || method.isBlank()) {
      return otherwise;
    }
    String name = method.trim().toUpperCase(Locale.ROOT);
    return Arrays.stream(values())
        .filter(value -> value.name().equals(name))
        .findFirst()
        .orElseThrow(
            () ->
                Refusal.invalid(
                    "invalid_payment_method",
                    "Pay with one of " + Arrays.toString(values()) + ".",
                    field));
  }

  /**
   * The method a customer's payment on account was received by, with no default: the receivables
   * module refuses anything else at the door, so a blank or other word here is a broken event, and
   * it must fail rather than post as cash (QA-FIN-9).
   */
  static PaidFrom received(String method) {
    PaidFrom paidFrom = parse(method, null, "method");
    if (paidFrom == null) {
      throw Refusal.invalid(
          "invalid_payment_method", "A customer payment needs its payment method.", "method");
    }
    return paidFrom;
  }
}
