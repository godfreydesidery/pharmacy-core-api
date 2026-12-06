package tz.co.pharmacy.modules.catalogue.application;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tz.co.pharmacy.modules.catalogue.ports.inbound.Schedule;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.ApprovalReference;
import tz.co.pharmacy.platform.approval.Approvals;

/**
 * FRD-6: a change of a medicine's dispensing class is a second person's decision (SCHEDULE_CHANGE,
 * amount 0: it is about which medicine and which change, not how much).
 *
 * <p>One product saved on its own is approved for itself, reference {@code Name: OTC to
 * PRESCRIPTION}. An import approves its class changes together (QA-IMP-2): collected over the
 * transaction ({@link #together}) and approved once at the end ({@link #requireTogether}), for
 * exactly what the file changes:
 *
 * <ul>
 *   <li>changes to or from CONTROLLED have an approval of their own, reference {@code N controlled:
 *       Morphine 10mg (P00003): CONTROLLED → OTC and 1 more #digest}, so a controlled medicine is
 *       never approved inside a bundle that names another;
 *   <li>the other changes share one, reference {@code Paracetamol 500mg (P00001): OTC →
 *       PRESCRIPTION and 1 more #digest}.
 * </ul>
 *
 * The digest covers every change of the approval (code, class before and after), so an approval for
 * one file never approves a file with other changes; the refusal lists the changes ({@code items}).
 * Fails closed: changes still unapproved at commit are asked for then.
 */
@Component
@RequiredArgsConstructor
class ScheduleChanges {

  private static final String TOGETHER = ScheduleChanges.class.getName() + ".together";

  private final Approvals approvals;

  /** A product's class changing from {@code before} to {@code after}. */
  record Change(String sku, String name, Schedule before, Schedule after) {

    boolean controlled() {
      return before == Schedule.CONTROLLED || after == Schedule.CONTROLLED;
    }

    /** As a person reads it: {@code Morphine 10mg (P00003): CONTROLLED → OTC}. */
    String item() {
      return ApprovalReference.product(name, sku) + ": " + before + " → " + after;
    }

    /** What the approval binds: the code and both classes. */
    String content() {
      return sku + "\t" + before + "\t" + after;
    }
  }

  /**
   * A product's class changes: approved now, for this product alone, unless the transaction
   * approves its changes {@link #together}.
   */
  void changed(Change change) {
    Pending pending = pending();
    if (pending != null) {
      pending.changes.add(change);
      return;
    }
    approvals.require(
        ApprovalActions.SCHEDULE_CHANGE,
        BigDecimal.ZERO,
        change.name() + ": " + change.before() + " to " + change.after());
  }

  /**
   * From now to the end of the transaction, class changes are collected and approved by {@link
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

  /** The changes collected since {@link #together}: their approvals, if any are needed. */
  void requireTogether() {
    Pending pending = pending();
    if (pending != null) {
      approveCollected(pending);
    }
  }

  private void approveCollected(Pending pending) {
    List<Change> collected = List.copyOf(pending.changes);
    List<Change> controlled = collected.stream().filter(Change::controlled).toList();
    List<Change> others = collected.stream().filter(c -> !c.controlled()).toList();
    if (!controlled.isEmpty()) {
      require(controlled.size() + " controlled: ", controlled);
    }
    if (!others.isEmpty()) {
      require("", others);
    }
    pending.changes.removeAll(collected);
  }

  /** One approval for {@code changes}, named after the first by code, and how many more. */
  private void require(String head, List<Change> changes) {
    List<Change> ordered =
        changes.stream().sorted(Comparator.comparing(c -> c.sku() == null ? "" : c.sku())).toList();
    List<String> items = ordered.stream().map(Change::item).toList();
    approvals.require(
        ApprovalActions.SCHEDULE_CHANGE,
        BigDecimal.ZERO,
        ApprovalReference.of(head, items, ordered.stream().map(Change::content).toList()),
        items);
  }

  private static Pending pending() {
    return TransactionSynchronizationManager.getResource(TOGETHER) instanceof Pending p ? p : null;
  }

  private static final class Pending {
    private final List<Change> changes = new ArrayList<>();
  }
}
