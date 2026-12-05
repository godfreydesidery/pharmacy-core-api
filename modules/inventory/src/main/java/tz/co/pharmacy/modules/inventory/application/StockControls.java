package tz.co.pharmacy.modules.inventory.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tz.co.pharmacy.modules.inventory.domain.Batch;
import tz.co.pharmacy.modules.inventory.domain.ProductRecord;
import tz.co.pharmacy.modules.inventory.persistence.MovementRepository;
import tz.co.pharmacy.modules.inventory.persistence.ProductRecordRepository;
import tz.co.pharmacy.modules.inventory.persistence.StockLevelRepository;
import tz.co.pharmacy.modules.inventory.ports.inbound.ProductSnapshot;
import tz.co.pharmacy.modules.inventory.ports.outbound.ProductCatalogue;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * The owner's stock controls of 23 Nov 2026 (FRD-5, 11, 12, 15): which approval a write-off needs,
 * a write-off's note, and one approval per document.
 *
 * <p>A document that writes off several lines (a destruction, a stock-take, a transfer's shortfall)
 * is approved once, for its total, and its lines are then written off {@link #covered}; a file
 * import is approved once per action for the whole file ({@link #requireOnce}). Neither keeps
 * anything beyond the call or the transaction, so any instance may serve any request.
 */
@Component
class StockControls {

  /** Set while a document's own approval covers the write-offs of its lines. */
  private static final ThreadLocal<Boolean> COVERED = new ThreadLocal<>();

  private static final String ONCE = StockControls.class.getName() + ".approved.";

  /**
   * QA-STOCK-2: a cost below this share of the product's Normal selling price does not value a
   * write-off for its approval (a cost-0 bonus line, a batch at 0.01). Medicines are not bought for
   * less than a tenth of what they sell for; a cost that low says nothing of what the units are
   * worth.
   */
  static final BigDecimal COST_FLOOR_SHARE = new BigDecimal("0.10");

  private final Approvals approvals;
  private final ProductCatalogue catalogue;
  private final MovementRepository movements;
  private final StockLevelRepository levels;
  private final ProductRecordRepository products;

  StockControls(
      Approvals approvals,
      ProductCatalogue catalogue,
      MovementRepository movements,
      StockLevelRepository levels,
      ProductRecordRepository products) {
    this.approvals = approvals;
    this.catalogue = catalogue;
    this.movements = movements;
    this.levels = levels;
    this.products = products;
  }

  /** Whether the product is a controlled medicine now. */
  boolean controlled(UUID productUid) {
    return "CONTROLLED".equals(catalogue.schedule(productUid));
  }

  /** The dispensing class, ranked: OTC 0, PRESCRIPTION 1, CONTROLLED 2 (unknown counts as OTC). */
  int rank(UUID productUid) {
    String schedule = catalogue.schedule(productUid);
    if ("CONTROLLED".equals(schedule)) {
      return 2;
    }
    return "PRESCRIPTION".equals(schedule) ? 1 : 0;
  }

  /** A write-off's note: 422 note_required when it has none. */
  static String requireNote(String note, String field) {
    return requireNote(note, field, "Say why the stock is written off (a note is required).");
  }

  /** As {@link #requireNote(String, String)}, saying {@code message} when the note is missing. */
  static String requireNote(String note, String field, String message) {
    String text = Checks.optionalText(note, field, 500);
    if (text == null) {
      throw Refusal.invalid("note_required", message, field);
    }
    return text;
  }

  /**
   * The manager whose approval an action used; {@code self} when the owner, alone able to approve,
   * approved their own request.
   */
  record Approver(String name, UUID uid, boolean self) {}

  /**
   * Lets a write-off of {@code value} at cost go ahead: a controlled medicine always needs a
   * manager (CONTROLLED_WRITE_OFF), other stock above the pharmacy's limit (STOCK_WRITE_OFF).
   * Returns the approving manager's name when an approval was used.
   */
  Optional<Approver> approveWriteOff(boolean controlled, BigDecimal value, String reference) {
    return approve(
        controlled ? ApprovalActions.CONTROLLED_WRITE_OFF : ApprovalActions.STOCK_WRITE_OFF,
        value,
        reference);
  }

  /**
   * QA-STOCK-2: what {@code units} of {@code batch} added or taken off are worth for deciding their
   * approval: {@code units} × {@link #approvalUnitValue}. Only the approval is judged on it; the
   * books still post the change at the batch's own cost.
   */
  BigDecimal approvalValue(Batch batch, long units) {
    return approvalUnitValue(batch).multiply(BigDecimal.valueOf(Math.abs(units)));
  }

  /**
   * QA-STOCK-2: what one unit of {@code batch} is worth for an approval. The batch's cost, when it
   * can value the units: above zero and at least {@link #COST_FLOOR_SHARE} of the product's Normal
   * selling price. Otherwise (a bonus line at cost 0, a batch at 0.01) the first of these that can:
   *
   * <ol>
   *   <li>the product's latest cost from a goods receipt (what it is bought at now);
   *   <li>its average cost over the stock held at a cost, at every branch;
   *   <li>its Normal selling price.
   * </ol>
   *
   * A product with no cost and no Normal price is worth 0 here (nothing to judge it on).
   */
  BigDecimal approvalUnitValue(Batch batch) {
    java.util.UUID product = batch.getProductUid();
    BigDecimal normal = normalPrice(product);
    BigDecimal floor = normal.multiply(COST_FLOOR_SHARE);
    if (values(batch.getUnitCost(), floor)) {
      return batch.getUnitCost();
    }
    List<BigDecimal> latest = movements.receiptCosts(product, PageRequest.of(0, 1));
    if (!latest.isEmpty() && values(latest.getFirst(), floor)) {
      return latest.getFirst();
    }
    List<Object[]> held = levels.heldAtCost(product);
    if (!held.isEmpty() && held.getFirst()[1] != null) {
      BigDecimal units = new BigDecimal(held.getFirst()[1].toString());
      if (units.signum() > 0) {
        BigDecimal average =
            new BigDecimal(held.getFirst()[0].toString()).divide(units, 2, RoundingMode.HALF_UP);
        if (values(average, floor)) {
          return average;
        }
      }
    }
    return normal;
  }

  private static boolean values(BigDecimal cost, BigDecimal floor) {
    return cost != null && cost.signum() > 0 && cost.compareTo(floor) >= 0;
  }

  /** The product's Normal selling price now, from the catalogue (else inventory's snapshot). */
  private BigDecimal normalPrice(java.util.UUID product) {
    BigDecimal price =
        catalogue
            .product(product)
            .map(ProductSnapshot::sellingPrice)
            .orElseGet(
                () ->
                    products
                        .findByProductUid(product)
                        .map(ProductRecord::getSellingPrice)
                        .orElse(null));
    return price == null || price.signum() < 0 ? BigDecimal.ZERO : price;
  }

  /** {@link Approvals#require} and, when an approval was used, the manager who gave it. */
  Optional<Approver> approve(String action, BigDecimal value, String reference) {
    BigDecimal amount = Amounts.money(value == null ? BigDecimal.ZERO : value);
    if (!approvals.needed(action, amount)) {
      return Optional.empty();
    }
    return approvals
        .require(action, amount, reference)
        .map(approver -> new Approver(approver.name(), approver.uid(), approver.selfApproved()));
  }

  /**
   * As {@link #approve}, once per action in the transaction: the rows of an import are approved
   * together. The mark lives in the transaction's resources and goes with it.
   */
  void requireOnce(String action, BigDecimal value, String reference) {
    String key = ONCE + action;
    if (TransactionSynchronizationManager.hasResource(key)) {
      return;
    }
    approve(action, value, reference);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.bindResource(key, Boolean.TRUE);
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
              TransactionSynchronizationManager.unbindResourceIfPossible(key);
            }
          });
    }
  }

  /** Runs the write-offs of a document whose approval was taken for its total. */
  <T> T covered(Supplier<T> work) {
    Boolean previous = COVERED.get();
    COVERED.set(Boolean.TRUE);
    try {
      return work.get();
    } finally {
      if (previous == null) {
        COVERED.remove();
      } else {
        COVERED.set(previous);
      }
    }
  }

  /** Whether the current write-off is part of a document already approved. */
  boolean isCovered() {
    return Boolean.TRUE.equals(COVERED.get());
  }
}
