package tz.co.pharmacy.modules.receivables.application;

import java.util.Arrays;
import java.util.Locale;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * How a customer pays money onto their account: only methods that bring real money in. A free-text
 * method once let CREDIT and ACCOUNT_CREDIT give a customer spendable account credit while the
 * books moved nothing, VOUCHER cut the voucher liability, INSURANCE book an insurer debt with no
 * claim, and an unknown word post as cash, so the account and GL 1100 drifted apart (QA-FIN-9). The
 * same set, and the same refusal, as the supplier side's PaidFrom (adversarial review MON-14).
 */
enum MoneyIn {
  CASH,
  CARD,
  MOBILE_MONEY,
  BANK_TRANSFER,
  CHEQUE;

  /** The method named, or {@code otherwise} when blank; 422 invalid_payment_method otherwise. */
  static MoneyIn parse(String method, MoneyIn otherwise, String field) {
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
}
