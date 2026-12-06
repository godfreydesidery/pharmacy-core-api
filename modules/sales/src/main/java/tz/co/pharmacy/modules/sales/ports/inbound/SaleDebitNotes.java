package tz.co.pharmacy.modules.sales.ports.inbound;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Sales debit notes (STD-2): charging a sale's customer more after the invoice. The caller charges
 * the customer's account in the same transaction; the ledger posts after commit ({@code
 * sale.debit_note_issued}).
 */
public interface SaleDebitNotes {

  /**
   * A debit note on the sale for {@code net} (before VAT) of {@code taxCategory} (null: STANDARD).
   * 422 debit_note_needs_customer for a sale without a customer, debit_note_on_returned_sale for a
   * sale returned in full, invalid_amount_precision for more decimals than the currency has,
   * invalid_amount for a net of zero or less; 404 sale_not_found. Above the pharmacy's approval
   * limit (the note's total, VAT included) a manager approves it: 403 approval_required, action
   * DEBIT_NOTE, reference {@code "Debit note on <sale number>, <total>"} (QA-FIN-8, owner's
   * decision of 6 Dec 2026).
   */
  DebitNoteView issue(UUID saleUid, BigDecimal net, String taxCategory, String reason);

  /**
   * What {@link #issue} would charge, with the same checks but no approval and nothing written: the
   * caller checks the customer's credit limit against {@code total} before the note is issued.
   */
  DebitNoteQuote quote(UUID saleUid, BigDecimal net, String taxCategory);

  /** A debit note's amounts before it is issued: the customer charged, net, VAT and total. */
  record DebitNoteQuote(
      UUID customerUid, String saleNumber, BigDecimal net, BigDecimal tax, BigDecimal total) {}

  List<DebitNoteView> ofSale(UUID saleUid);

  /** Issues the note's fiscal document when one is due (after commit). */
  void fiscalise(UUID debitNoteUid);
}
