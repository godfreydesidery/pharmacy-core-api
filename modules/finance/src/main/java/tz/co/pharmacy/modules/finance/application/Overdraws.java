package tz.co.pharmacy.modules.finance.application;

import java.math.BigDecimal;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Warnings;

/**
 * A payment that takes cash (1000), the bank (1010) or mobile money (1020) below zero in the books
 * is saved, with an {@code account_overdrawn} warning (the owner's decision of 6 Dec 2026,
 * api#145): the books may not yet know where the money really came from, so it is not refused, but
 * the person paying sees that the account does not hold it.
 *
 * <p>Called once the payment's journal entry is written, in the same transaction: the account's
 * balance (the pharmacy's, across its branches, as the chart of accounts shows it) already includes
 * the payment.
 */
@Component
class Overdraws {

  private final JdbcTemplate jdbc;
  private final ChartOfAccounts chart;

  Overdraws(DataSource dataSource, ChartOfAccounts chart) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.chart = chart;
  }

  /**
   * Warns when {@code accountCode}, a money account, is now below zero; {@code field} the input.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  void warnIfBelowZero(String accountCode, String field) {
    if (!isMoneyAccount(accountCode)) {
      return;
    }
    BigDecimal balance = balance(accountCode);
    warning(accountCode, chart.names().getOrDefault(accountCode, accountCode), balance, field);
  }

  /** The warning for {@code balance} of the account, when below zero; nothing otherwise. */
  static void warning(String accountCode, String name, BigDecimal balance, String field) {
    if (balance == null || balance.signum() >= 0) {
      return;
    }
    BigDecimal money = Amounts.money(balance);
    Warnings.add(
        Warnings.Warning.account(
            Warnings.ACCOUNT_OVERDRAWN,
            accountCode
                + " "
                + name
                + " is below zero in the books after this: "
                + money.toPlainString()
                + ". Saved; check where the money came from.",
            field,
            accountCode,
            money));
  }

  static boolean isMoneyAccount(String accountCode) {
    return Postings.CASH.equals(accountCode)
        || Postings.BANK.equals(accountCode)
        || Postings.MOBILE_MONEY.equals(accountCode);
  }

  /** The account's balance, debit less credit (an asset's natural side), across every branch. */
  private BigDecimal balance(String accountCode) {
    BigDecimal balance =
        jdbc.queryForObject(
            "select coalesce(sum(debit) - sum(credit), 0) from finance.account_daily_balances"
                + " where account_code = ?",
            BigDecimal.class,
            accountCode);
    return balance == null ? Amounts.ZERO : balance;
  }
}
