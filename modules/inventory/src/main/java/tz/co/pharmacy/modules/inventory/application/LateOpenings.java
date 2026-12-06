package tz.co.pharmacy.modules.inventory.application;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tz.co.pharmacy.modules.inventory.domain.ProductRecord;
import tz.co.pharmacy.modules.inventory.persistence.ProductRecordRepository;
import tz.co.pharmacy.modules.inventory.ports.inbound.ReceiveStockCommand;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.ApprovalReference;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.kernel.Amounts;

/**
 * FRD-11: opening stock added once a branch has traded is a manager's decision
 * (LATE_OPENING_STOCK), valued and named so the manager knows what they approve (QA-STOCK-5,
 * QA-IMP-2).
 *
 * <p>A line is valued as write-offs are ({@link StockControls#approvalUnitValue(UUID, BigDecimal)}:
 * its own unit cost when that can value it, otherwise the latest receipt cost, the average held
 * cost or the Normal price), times its quantity, so a line at cost 0 is not approved at 0. One line
 * saved on its own is approved for itself: amount its value, reference {@code Opening stock
 * Amoxicillin 500mg (P00002) AMX-1 × 100000}.
 *
 * <p>An import approves its lines together ({@link #together}, {@link #requireTogether}): amount
 * the sum of the lines' values; reference {@code Opening stock: <first line> and N more #<digest>},
 * the digest covering every line (code, batch, expiry, quantity, unit cost, serials), so an
 * approval for one file never approves another; the 403 lists the lines with their values ({@code
 * items}). Fails closed: lines still unapproved at commit are asked for then.
 */
@Component
class LateOpenings {

  private static final String TOGETHER = LateOpenings.class.getName() + ".together";

  private final StockControls controls;
  private final ProductRecordRepository products;
  private final Approvals approvals;

  LateOpenings(StockControls controls, ProductRecordRepository products, Approvals approvals) {
    this.controls = controls;
    this.products = products;
    this.approvals = approvals;
  }

  /**
   * One late opening line: what it adds ({@code what}), as the approval lists it with its value
   * ({@code item}), what the approval binds ({@code content}) and its value.
   */
  private record Line(String what, String item, String content, BigDecimal value) {}

  /**
   * A line of opening stock in a branch that has traded: approved now, for itself, unless the
   * transaction approves its lines {@link #together}.
   */
  void opening(ReceiveStockCommand command) {
    int units = Math.max(command.quantity(), 0);
    BigDecimal value =
        Amounts.money(
            controls
                .approvalUnitValue(command.productUid(), command.unitCost())
                .multiply(BigDecimal.valueOf(units)));
    ProductRecord product = products.findByProductUid(command.productUid()).orElse(null);
    String name =
        ApprovalReference.product(
            product == null ? String.valueOf(command.productUid()) : product.getName(),
            product == null ? null : product.getSku());
    String batch =
        command.batchNumber() == null || command.batchNumber().isBlank()
            ? ""
            : " " + command.batchNumber().strip();
    String what = name + batch + " × " + units;
    Pending pending = pending();
    if (pending == null) {
      approvals.require(
          ApprovalActions.LATE_OPENING_STOCK,
          value,
          ApprovalReference.fit("Opening stock " + what, ApprovalReference.MAX));
      return;
    }
    pending.lines.add(
        new Line(
            what,
            what + " = " + value.toPlainString(),
            String.join(
                "\t",
                product == null ? String.valueOf(command.productUid()) : product.getSku(),
                String.valueOf(command.batchNumber()),
                String.valueOf(command.expiryDate()),
                String.valueOf(units),
                command.unitCost() == null
                    ? "-"
                    : Amounts.money(command.unitCost()).toPlainString(),
                command.serialNumbers() == null ? "" : String.join(",", command.serialNumbers())),
            value));
  }

  /**
   * From now to the end of the transaction, late opening lines are collected and approved by {@link
   * #requireTogether} (an import's rows). Those still unapproved at commit are asked for then, so
   * the commit is refused without their approval.
   */
  void together() {
    if (!TransactionSynchronizationManager.isSynchronizationActive()
        || TransactionSynchronizationManager.hasResource(TOGETHER)) {
      return;
    }
    Pending pending = new Pending();
    TransactionSynchronizationManager.bindResource(TOGETHER, pending);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void beforeCommit(boolean readOnly) {
            approveCollected(pending);
          }

          @Override
          public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(TOGETHER);
          }
        });
  }

  /** The lines collected since {@link #together}: one approval for their total, if any. */
  void requireTogether() {
    Pending pending = pending();
    if (pending != null) {
      approveCollected(pending);
    }
  }

  private void approveCollected(Pending pending) {
    List<Line> lines = List.copyOf(pending.lines);
    if (lines.isEmpty()) {
      return;
    }
    BigDecimal total = lines.stream().map(Line::value).reduce(BigDecimal.ZERO, BigDecimal::add);
    List<String> items = lines.stream().map(Line::item).toList();
    approvals.require(
        ApprovalActions.LATE_OPENING_STOCK,
        total,
        ApprovalReference.of(
            "Opening stock: ",
            // Named without its value: the amount is the file's total.
            lines.getFirst().what(),
            lines.size(),
            lines.stream().map(Line::content).toList()),
        items);
    pending.lines.removeAll(lines);
  }

  private static Pending pending() {
    return TransactionSynchronizationManager.getResource(TOGETHER) instanceof Pending p ? p : null;
  }

  private static final class Pending {
    private final List<Line> lines = new ArrayList<>();
  }
}
