package tz.co.pharmacy.modules.finance.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.finance.domain.MoneyTransfer;
import tz.co.pharmacy.modules.finance.persistence.MoneyTransferRepository;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyAccount;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyTransferCommand;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyTransferView;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyTransfers;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.TenantCalendar;
import tz.co.pharmacy.platform.persistence.DocumentNumbers;
import tz.co.pharmacy.platform.persistence.Keyset;
import tz.co.pharmacy.platform.persistence.Specs;

/**
 * Bank takings / move money (api#145). A transfer is a finance document of its own (MTR-000001),
 * audited like every entity, and one journal entry (source MONEY_TRANSFER) at the branch that
 * recorded it, subject to the period lock as an expense is.
 */
@Service
class MoneyTransfersImpl implements MoneyTransfers {

  static final String MONEY_TRANSFER = "MONEY_TRANSFER";

  private final MoneyTransferRepository transfers;
  private final JournalWriter writer;
  private final DocumentNumbers numbers;
  private final TenantCalendar calendar;
  private final Overdraws overdraws;

  MoneyTransfersImpl(
      MoneyTransferRepository transfers,
      JournalWriter writer,
      DocumentNumbers numbers,
      TenantCalendar calendar,
      Overdraws overdraws) {
    this.transfers = transfers;
    this.writer = writer;
    this.numbers = numbers;
    this.calendar = calendar;
    this.overdraws = overdraws;
  }

  @Override
  @Transactional
  public MoneyTransferView record(MoneyTransferCommand command) {
    if (command == null) {
      throw Refusal.malformed("A transfer is required.");
    }
    UUID branchUid = ExecutionContext.requireBranch();
    MoneyAccount from = account(command.fromAccount(), "fromAccount");
    MoneyAccount to = account(command.toAccount(), "toAccount");
    if (from == to) {
      throw Refusal.invalid(
          "same_money_account", "Money is moved from one account to another.", "toAccount");
    }
    BigDecimal amount = Checks.required(command.amount(), "amount");
    if (amount.signum() <= 0) {
      throw Refusal.invalid("invalid_amount", "amount must be more than zero.", "amount");
    }
    if (amount.stripTrailingZeros().scale() > 2) {
      throw Refusal.invalid("invalid_amount", "amount has at most two decimal places.", "amount");
    }
    LocalDate date =
        ExpenseServiceImpl.notFuture(command.transferDate(), calendar.today(), "transferDate");
    if (command.reference() == null || command.reference().isBlank()) {
      throw Refusal.invalid(
          "transfer_reference_required",
          "Give the deposit slip, the transaction code or the reason for the transfer.",
          "reference");
    }
    String reference = Checks.text(command.reference(), "reference", 200);

    MoneyTransfer transfer =
        transfers.save(
            new MoneyTransfer(
                numbers.format("MTR", 6),
                branchUid,
                from,
                to,
                Amounts.money(amount),
                date,
                reference));
    writer.post(
        MONEY_TRANSFER,
        transfer.getUid(),
        transfer.getNumber(),
        "Money moved " + label(from) + " to " + label(to) + ": " + reference,
        branchUid,
        date,
        Postings.moneyTransfer(from.accountCode(), to.accountCode(), transfer.getAmount()));
    overdraws.warnIfBelowZero(from.accountCode(), "fromAccount");
    return view(transfer);
  }

  @Override
  @Transactional(readOnly = true)
  public Page<MoneyTransferView> list(
      MoneyAccount account, LocalDate from, LocalDate to, PageQuery query) {
    Specification<MoneyTransfer> side =
        account == null
            ? Specs.all()
            : Specs.<MoneyTransfer>equal("fromAccount", account)
                .or(Specs.equal("toAccount", account));
    Specification<MoneyTransfer> filter =
        side.and(Specs.atLeast("transferDate", from))
            .and(Specs.before("transferDate", to == null ? null : to.plusDays(1)))
            .and(Specs.in("branchUid", ExecutionContext.reportBranches()));
    return Keyset.page(transfers, filter, query, MoneyTransfersImpl::view);
  }

  /** CASH, BANK or MOBILE_MONEY, any case; 422 invalid_money_account otherwise. */
  static MoneyAccount account(String value, String field) {
    String name = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    return Arrays.stream(MoneyAccount.values())
        .filter(account -> account.name().equals(name))
        .findFirst()
        .orElseThrow(
            () ->
                Refusal.invalid(
                    "invalid_money_account",
                    "Move money between " + Arrays.toString(MoneyAccount.values()) + ".",
                    field));
  }

  private static String label(MoneyAccount account) {
    return account.accountCode() + " " + account.name().replace('_', ' ').toLowerCase(Locale.ROOT);
  }

  static MoneyTransferView view(MoneyTransfer transfer) {
    return new MoneyTransferView(
        transfer.getUid(),
        transfer.getNumber(),
        transfer.getBranchUid(),
        transfer.getFromAccount(),
        transfer.getFromAccount().accountCode(),
        transfer.getToAccount(),
        transfer.getToAccount().accountCode(),
        transfer.getAmount(),
        transfer.getTransferDate(),
        transfer.getReference(),
        transfer.getCreatedAt(),
        transfer.getCreatedBy());
  }
}
