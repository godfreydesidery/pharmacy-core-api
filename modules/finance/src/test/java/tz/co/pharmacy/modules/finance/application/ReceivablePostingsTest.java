package tz.co.pharmacy.modules.finance.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.platform.kernel.Refusal;

class ReceivablePostingsTest {

  @Test
  @DisplayName(
      "a foreign payment on account: Dr bank / Cr receivable, the rounding balanced through 7010")
  void foreignPaymentBalances() {
    // USD 120.35 x 2,543.187 = 306,072.55545 credited 306,072.56: the exact value is 0.00455 lower.
    List<Postings.Line> lines =
        ReceivablePostingsImpl.customerPaymentLines(
            new BigDecimal("306072.56"),
            "CARD",
            new BigDecimal("-0.004550"),
            "USD",
            new BigDecimal("120.35"));
    assertThat(Postings.balanced(lines)).isEqualTo(lines);
    assertThat(lines.getFirst().accountCode()).isEqualTo("1010");
    assertThat(lines.get(1).accountCode()).isEqualTo("1100");
    assertThat(lines.get(1).credit()).isEqualByComparingTo("306072.56");
  }

  @Test
  @DisplayName(
      "a rounding of a cent or more posts to FX rounding differences so the entry still balances")
  void fxRoundingToItsOwnAccount() {
    List<Postings.Line> lines =
        ReceivablePostingsImpl.customerPaymentLines(
            new BigDecimal("1000.00"),
            "MOBILE_MONEY",
            new BigDecimal("-0.020000"),
            "KES",
            new BigDecimal("50"));
    Postings.balanced(lines);
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.accountCode()).isEqualTo("7010");
              assertThat(line.debit()).isEqualByComparingTo("0.02");
            });
    assertThat(lines.getFirst().debit()).isEqualByComparingTo("999.98");
  }

  @Test
  @DisplayName("account credit spent at the till maps to receivables")
  void accountCreditIsReceivable() {
    assertThat(Postings.paymentAccount("ACCOUNT_CREDIT")).isEqualTo("1100");
  }

  @Test
  @DisplayName("QA-FIN-9: a customer payment posts Dr its money account / Cr 1100, by method")
  void customerPaymentMoneyAccounts() {
    Map<String, String> accounts =
        Map.of(
            "CASH", "1000",
            "CARD", "1010",
            "BANK_TRANSFER", "1010",
            "CHEQUE", "1010",
            "MOBILE_MONEY", "1020");
    accounts.forEach(
        (method, account) -> {
          List<Postings.Line> lines =
              ReceivablePostingsImpl.customerPaymentLines(
                  new BigDecimal("1000"), method, null, null, null);
          assertThat(lines.getFirst().accountCode()).as(method).isEqualTo(account);
          assertThat(lines.get(1).accountCode()).as(method).isEqualTo("1100");
        });
  }

  @Test
  @DisplayName(
      "QA-FIN-9: a customer payment by no real money, or no method, is never posted as cash")
  void customerPaymentRefusesOtherMethods() {
    for (String method :
        new String[] {"CREDIT", "ACCOUNT_CREDIT", "VOUCHER", "INSURANCE", "ZZZ", "", null}) {
      assertThatThrownBy(
              () ->
                  ReceivablePostingsImpl.customerPaymentLines(
                      new BigDecimal("1000"), method, null, null, null))
          .as(String.valueOf(method))
          .isInstanceOf(Refusal.class)
          .extracting(thrown -> ((Refusal) thrown).reason())
          .isEqualTo("invalid_payment_method");
    }
  }
}
