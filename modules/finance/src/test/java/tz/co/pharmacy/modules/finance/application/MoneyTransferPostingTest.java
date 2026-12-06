package tz.co.pharmacy.modules.finance.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyAccount;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.Warnings;

/** Bank takings / move money and the overdraw warning (api#145, owner's decision 6 Dec 2026). */
class MoneyTransferPostingTest {

  @AfterEach
  void leave() {
    Warnings.leave();
  }

  @Test
  @DisplayName("the takings banked: Dr 1010 bank / Cr 1000 cash, balanced")
  void takingsBanked() {
    List<Postings.Line> lines = Postings.moneyTransfer("1000", "1010", new BigDecimal("150000.00"));
    assertThat(lines).hasSize(2);
    assertThat(lines.getFirst().accountCode()).isEqualTo("1010");
    assertThat(lines.getFirst().debit()).isEqualByComparingTo("150000.00");
    assertThat(lines.get(1).accountCode()).isEqualTo("1000");
    assertThat(lines.get(1).credit()).isEqualByComparingTo("150000.00");
    assertThat(Postings.balanced(lines)).isEqualTo(lines);
  }

  @Test
  @DisplayName("a transfer from an account to itself is not a transfer")
  void sameAccountRefused() {
    assertThatThrownBy(() -> Postings.moneyTransfer("1020", "1020", BigDecimal.TEN))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("the money accounts are CASH 1000, BANK 1010 and MOBILE_MONEY 1020, in any case")
  void moneyAccounts() {
    assertThat(MoneyTransfersImpl.account(" mobile_money ", "fromAccount"))
        .isEqualTo(MoneyAccount.MOBILE_MONEY);
    assertThat(MoneyAccount.CASH.accountCode()).isEqualTo(Postings.CASH);
    assertThat(MoneyAccount.BANK.accountCode()).isEqualTo(Postings.BANK);
    assertThat(MoneyAccount.MOBILE_MONEY.accountCode()).isEqualTo(Postings.MOBILE_MONEY);
    assertThatThrownBy(() -> MoneyTransfersImpl.account("RECEIVABLE", "toAccount"))
        .isInstanceOfSatisfying(
            Refusal.class,
            refusal -> assertThat(refusal.reason()).isEqualTo("invalid_money_account"));
    assertThatThrownBy(() -> MoneyTransfersImpl.account(null, "toAccount"))
        .isInstanceOf(Refusal.class);
  }

  @Test
  @DisplayName("below zero: an account_overdrawn warning naming the account and its balance")
  void overdrawWarns() {
    Warnings.enter();
    Overdraws.warning("1020", "Mobile Money", new BigDecimal("-20000"), "fromAccount");
    List<Warnings.Warning> warnings = Warnings.drain();
    assertThat(warnings).hasSize(1);
    Warnings.Warning warning = warnings.getFirst();
    assertThat(warning.reason()).isEqualTo(Warnings.ACCOUNT_OVERDRAWN);
    assertThat(warning.account()).isEqualTo("1020");
    assertThat(warning.balance()).isEqualByComparingTo("-20000.00");
    assertThat(warning.field()).isEqualTo("fromAccount");
    assertThat(warning.message()).contains("1020 Mobile Money").contains("-20000.00");
    assertThat(warning.productUid()).isNull();
    assertThat(warning.price()).isNull();
  }

  @Test
  @DisplayName("zero or more: no warning; only cash, bank and mobile money are money accounts")
  void noWarningOtherwise() {
    Warnings.enter();
    Overdraws.warning("1000", "Cash", BigDecimal.ZERO, "paymentMethod");
    Overdraws.warning("1000", "Cash", new BigDecimal("5.00"), "paymentMethod");
    assertThat(Warnings.drain()).isEmpty();
    assertThat(Overdraws.isMoneyAccount("1000")).isTrue();
    assertThat(Overdraws.isMoneyAccount("1010")).isTrue();
    assertThat(Overdraws.isMoneyAccount("1020")).isTrue();
    assertThat(Overdraws.isMoneyAccount("1100")).isFalse();
  }
}
