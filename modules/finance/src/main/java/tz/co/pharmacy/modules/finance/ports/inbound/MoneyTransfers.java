package tz.co.pharmacy.modules.finance.ports.inbound;

import java.time.LocalDate;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/**
 * Bank takings / move money (api#145, the owner's decision of 6 Dec 2026): money moved between the
 * pharmacy's cash (1000), bank (1010) and mobile money (1020).
 */
public interface MoneyTransfers {

  /**
   * Records a transfer at the current branch (MTR-000001) and posts it in the same transaction: Dr
   * the account the money went to / Cr the one it came from. 422 invalid_money_account for another
   * account, same_money_account for one account to itself, invalid_amount for nothing or less,
   * future_date for a date after today, transfer_reference_required without a reference,
   * period_locked for a date the books are closed for. A transfer that leaves the account it came
   * from below zero is saved, with an {@code account_overdrawn} warning.
   */
  MoneyTransferView record(MoneyTransferCommand command);

  /**
   * Transfers of the report branches, newest first; {@code account} (either side), {@code from} and
   * {@code to} (transfer dates, inclusive) are optional.
   */
  Page<MoneyTransferView> list(MoneyAccount account, LocalDate from, LocalDate to, PageQuery query);
}
