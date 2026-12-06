package tz.co.pharmacy.modules.sales.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.sales.domain.Sale;
import tz.co.pharmacy.modules.sales.domain.SaleDebitNote;
import tz.co.pharmacy.modules.sales.events.SaleDebitNoteIssued;
import tz.co.pharmacy.modules.sales.persistence.SaleDebitNoteRepository;
import tz.co.pharmacy.modules.sales.persistence.SaleRepository;
import tz.co.pharmacy.modules.sales.ports.inbound.DebitNoteView;
import tz.co.pharmacy.modules.sales.ports.inbound.SaleDebitNotes;
import tz.co.pharmacy.modules.sales.ports.inbound.SaleStatus;
import tz.co.pharmacy.modules.sales.ports.outbound.SalesSettings;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.bus.DomainEventPublisher;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.TaxCategory;
import tz.co.pharmacy.platform.persistence.DocumentNumbers;

/**
 * Sales debit notes (STD-2, owner's decision of 24 Nov 2026): a customer charged more after the
 * invoice. Numbered SDN-&lt;branch&gt;-000001 per branch, VAT at the standard rate for a STANDARD
 * supply while the pharmacy is VAT-registered (0 otherwise), a fiscal DEBIT_NOTE document when the
 * sale had a fiscal receipt. The ledger posts it after commit; the caller charges the account.
 */
@Service
class SaleDebitNotesImpl implements SaleDebitNotes {

  private final SaleRepository sales;
  private final SaleDebitNoteRepository notes;
  private final DocumentNumbers numbers;
  private final SalesSettings settings;
  private final DomainEventPublisher events;
  private final FiscalDocumentsImpl fiscal;
  private final Approvals approvals;

  SaleDebitNotesImpl(
      SaleRepository sales,
      SaleDebitNoteRepository notes,
      DocumentNumbers numbers,
      SalesSettings settings,
      DomainEventPublisher events,
      FiscalDocumentsImpl fiscal,
      Approvals approvals) {
    this.sales = sales;
    this.notes = notes;
    this.numbers = numbers;
    this.settings = settings;
    this.events = events;
    this.fiscal = fiscal;
    this.approvals = approvals;
  }

  @Override
  @Transactional(readOnly = true)
  public DebitNoteQuote quote(UUID saleUid, BigDecimal net, String taxCategory) {
    Sale sale = visibleSale(saleUid);
    Priced priced = priced(sale, net, taxCategory);
    return new DebitNoteQuote(
        sale.getCustomerUid(),
        sale.getNumber(),
        priced.amount(),
        priced.tax(),
        priced.amount().add(priced.tax()));
  }

  @Override
  @Transactional
  public DebitNoteView issue(UUID saleUid, BigDecimal net, String taxCategory, String reason) {
    Sale sale = visibleSale(saleUid);
    Priced priced = priced(sale, net, taxCategory);
    String why = Checks.text(reason, "reason", 500);
    TaxCategory category = priced.category();
    BigDecimal rate = priced.rate();
    BigDecimal amount = priced.amount();
    BigDecimal tax = priced.tax();
    BigDecimal total = amount.add(tax);
    // QA-FIN-8 (owner's decision of 6 Dec 2026): charging a customer more is a money action like a
    // refund: above the pharmacy's approval limit a manager approves it, bound to the sale and the
    // amount.
    approvals.require(
        ApprovalActions.DEBIT_NOTE,
        total,
        "Debit note on " + sale.getNumber() + ", " + total.toPlainString());
    SaleDebitNote note =
        notes.saveAndFlush(
            new SaleDebitNote(
                numbers.format("SDN-" + settings.branchCode(sale.getBranchUid()), 6),
                sale,
                why,
                category,
                rate.setScale(2, RoundingMode.HALF_UP),
                amount,
                tax));
    if (fiscal.creditNoteFor(sale)) {
      fiscal.newDebitNote(note, sale);
    }
    events.publish(
        "sale.debit_note_issued",
        metadata ->
            new SaleDebitNoteIssued(
                metadata,
                note.getUid(),
                note.getNumber(),
                sale.getUid(),
                sale.getNumber(),
                note.getBranchUid(),
                note.getCustomerUid(),
                category.name(),
                note.getNet(),
                note.getTax(),
                note.getTotal()));
    return view(note);
  }

  @Override
  @Transactional(readOnly = true)
  public List<DebitNoteView> ofSale(UUID saleUid) {
    visibleSale(saleUid);
    return notes.findBySaleUidOrderByIdAsc(saleUid).stream().map(SaleDebitNotesImpl::view).toList();
  }

  /** A note's tax category, rate, net and VAT, checked (shared by {@link #quote} and issue). */
  private record Priced(TaxCategory category, BigDecimal rate, BigDecimal amount, BigDecimal tax) {}

  private Priced priced(Sale sale, BigDecimal net, String taxCategory) {
    if (sale.getCustomerUid() == null) {
      throw Refusal.invalid(
          "debit_note_needs_customer",
          "A debit note is charged to the sale's customer; this sale has none.",
          "saleUid");
    }
    if (sale.getStatus() == SaleStatus.RETURNED) {
      throw Refusal.invalid(
              "debit_note_on_returned_sale",
              "Sale "
                  + sale.getNumber()
                  + " was returned in full; a debit note cannot charge more on it.",
              "saleUid")
          .with("saleNumber", sale.getNumber());
    }
    // QA-FIN-6: 100.005 is refused, never rounded into an amount nobody typed.
    Amounts.requireMinorUnits(net, "netAmount");
    if (net == null || Amounts.money(net).signum() <= 0) {
      throw Refusal.invalid("invalid_amount", "The amount must be more than zero.", "netAmount");
    }
    TaxCategory category =
        taxCategory == null || taxCategory.isBlank()
            ? TaxCategory.STANDARD
            : Checks.oneOf(TaxCategory.class, taxCategory, "taxCategory");
    BigDecimal rate =
        category == TaxCategory.STANDARD && settings.seller().vatRegistered()
            ? settings.standardVatRatePercent()
            : BigDecimal.ZERO;
    BigDecimal amount = Amounts.money(net);
    BigDecimal tax =
        Amounts.money(
            amount.multiply(rate).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP));
    return new Priced(category, rate, amount, tax);
  }

  /**
   * The sale, if the caller may work at its branch. A sale of another branch is answered as not
   * found, as {@code GET /sales/{uid}} answers it, so a manager of one branch neither charges nor
   * reads another branch's customers (QA-FIN-4).
   */
  private Sale visibleSale(UUID saleUid) {
    return sales
        .findByUid(saleUid)
        .filter(sale -> ExecutionContext.mayUseBranch(sale.getBranchUid()))
        .orElseThrow(() -> Refusal.notFound("sale_not_found", "No such sale."));
  }

  @Override
  public void fiscalise(UUID debitNoteUid) {
    fiscal.fiscaliseDebitNote(debitNoteUid);
  }

  private static DebitNoteView view(SaleDebitNote note) {
    return new DebitNoteView(
        note.getUid(),
        note.getNumber(),
        note.getBranchUid(),
        note.getSaleUid(),
        note.getSaleNumber(),
        note.getCustomerUid(),
        note.getReason(),
        note.getTaxCategory().name(),
        note.getTaxRatePercent(),
        note.getNet(),
        note.getTax(),
        note.getTotal(),
        note.getFiscalStatus() == null ? null : note.getFiscalStatus().name(),
        note.getFiscalReference(),
        note.getCreatedAt());
  }
}
