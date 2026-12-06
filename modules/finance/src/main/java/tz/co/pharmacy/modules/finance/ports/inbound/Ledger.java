package tz.co.pharmacy.modules.finance.ports.inbound;

import java.time.LocalDate;
import java.util.List;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

public interface Ledger {

  /** The chart of accounts with balances; seeds the default chart on first use (idempotent). */
  List<AccountView> accounts();

  Page<JournalEntryView> journal(LocalDate from, LocalDate to, PageQuery query);

  /** Idempotent per (sourceType, sourceUid): a redelivered event posts nothing new. */
  void postSale(SalePosting posting);

  void postReturn(ReturnPosting posting);

  void postReceipt(ReceiptPosting posting);

  /** Whether anything has been posted to the current tenant's books. */
  boolean hasEntries();

  /**
   * Posts the opening balances once per tenant: Dr cash, bank, mobile money, inventory and
   * receivables / Cr payables, with owner's equity (3000) taking the difference. The part of the
   * inventory already booked as opening stock (3050's balance) is cleared from 3050 instead of
   * debited to 1200 again (FRD-11). 409 opening_balances_posted when already done; 422
   * invalid_amount for a negative figure.
   */
  OpeningBalanceView postOpening(OpeningBalancesCommand command);

  java.util.Optional<OpeningBalanceView> opening();

  /** One account's balance on its natural side (an asset debit-positive), 0 when unused. */
  java.math.BigDecimal balance(String accountCode);

  /**
   * Stock returned to a supplier at cost (a debit note); idempotent per return. Awaiting the
   * supplier's credit note (FRD-16): Dr 1160 / Cr 1200 inventory; a return from before credit
   * notes: Dr 2000 accounts payable / Cr 1200.
   */
  void postSupplierReturn(
      java.util.UUID returnUid,
      String number,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal value,
      boolean awaitingCredit);

  /**
   * The supplier's credit note for a return: Dr 2000 (creditBase) / Cr 1160 (returnValue), the
   * difference to 5100; idempotent per return.
   */
  void postSupplierCredit(
      java.util.UUID returnUid,
      String number,
      String creditNoteNumber,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal returnValue,
      java.math.BigDecimal creditBase);

  /**
   * Opening stock at the batch's cost (FRD-11, owner's decision of 6 Dec 2026): Dr 1200 inventory /
   * Cr 3050 opening balance equity; idempotent per stock movement (source OPENING_STOCK). Opening
   * stock recorded before that day was never posted and is not posted now.
   */
  void postOpeningStock(
      java.util.UUID movementUid,
      String reference,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal value);

  /**
   * A stock adjustment (damage, loss, expiry, count correction, destruction) at cost: Dr 5100 / Cr
   * 1200 for a loss, the reverse for a gain; idempotent per stock movement.
   */
  void postStockAdjustment(
      java.util.UUID movementUid,
      String reference,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal value);

  /** A sales debit note (STD-2): Dr 1100 / Cr 4000 (net) and 2100 (tax); idempotent per note. */
  void postSaleDebitNote(
      java.util.UUID debitNoteUid,
      String number,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal net,
      java.math.BigDecimal tax);

  /**
   * A supplier's debit note (STD-2): Dr 5120 (net) and 1150 (VAT) / Cr 2000; idempotent per note.
   */
  void postSupplierDebitNote(
      java.util.UUID debitNoteUid,
      String number,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal net,
      java.math.BigDecimal vat);

  /** A voucher voided with money on it: Dr 2300 / Cr 4200; idempotent per voucher (QA-FIN-2). */
  void postVoucherVoided(
      java.util.UUID voucherUid,
      String code,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal balance);

  /**
   * A lost voucher reissued (owner's decision of 6 Dec 2026): Dr 2300 (the lost voucher, {@code
   * replacedCode}) / Cr 2300 (the new one), posted as the new voucher's VOUCHER entry, so 2300 is
   * unchanged and the new voucher has its entry; idempotent per new voucher.
   */
  void postVoucherReissued(
      java.util.UUID voucherUid,
      String code,
      String replacedCode,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal balance);

  /** A voucher sold: Dr the account paid into / Cr 2300; idempotent per voucher. */
  void postVoucherIssued(
      java.util.UUID voucherUid,
      String code,
      java.util.UUID branchUid,
      java.time.LocalDate date,
      java.math.BigDecimal value,
      String paidBy);
}
