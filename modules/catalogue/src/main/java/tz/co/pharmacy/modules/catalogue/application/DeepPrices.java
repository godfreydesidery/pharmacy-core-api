package tz.co.pharmacy.modules.catalogue.application;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tz.co.pharmacy.modules.catalogue.persistence.BranchPriceRepository;
import tz.co.pharmacy.modules.catalogue.persistence.PriceListItemRepository;
import tz.co.pharmacy.modules.catalogue.ports.outbound.PricingSettings;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.ApprovalReference;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.kernel.Amounts;

/**
 * Prices more than the pharmacy's maximum discount below a medicine's Normal Sale price: a
 * manager's decision (DEEP_PROMOTION), wherever they come from.
 *
 * <p>QA-PRICE-1 checks a plan price, plan rule, branch price or promotion when it is set, against
 * the Normal price as it stands then ({@link #require}). QA-PRICE-3 closes the other order: a
 * Normal price <b>raised</b> so far that a price already set for the medicine ends up deep. The
 * prices that count are its fixed prices in every switched-on plan (every quantity break) and its
 * branch prices; plan rules and promotions are percentages of Normal, so a new Normal moves them
 * with it. Lowering Normal, or leaving it as it is, never asks: it makes no other price deeper.
 *
 * <p>One approval covers one save: its amount is how far the deepest of those prices is below the
 * new Normal (rounded up to the cent, as {@link #below}); its reference names the medicine (name
 * and code) and its new Normal price, so an approval for one change cannot be used for another.
 * When one save raises several medicines (a bulk update, an import), the reference is the deepest
 * one's (ties: the smallest code), followed by "and N more", and the amount the deepest percent. An
 * import's reference also ends with a digest of every change it covers, and its 403 lists them
 * (QA-IMP-2), so an approval for one file never approves another.
 *
 * <p>QA-PRICE-5: each check reads what the other order wrote, so the two must not run side by side
 * for one medicine (a Normal raise and a deep branch price saved a few milliseconds apart each saw
 * the other's old state and both passed). Every save that changes a medicine's Normal price or one
 * of the prices judged against it first {@link #hold holds} the medicine: its product row is locked
 * until the transaction ends, and the check reads only after that, so the second save waits for the
 * first to commit and is judged against what it wrote.
 */
@Component
@RequiredArgsConstructor
class DeepPrices {

  private static final BigDecimal HUNDRED = new BigDecimal("100");

  /** Products asked about per query, well below the database's limit of parameters. */
  private static final int CHUNK = 1000;

  private static final String TOGETHER = DeepPrices.class.getName() + ".together";

  private final PricingSettings settings;
  private final Approvals approvals;
  private final BranchPriceRepository branchPrices;
  private final PriceListItemRepository listItems;

  @PersistenceContext private EntityManager entityManager;

  /**
   * QA-PRICE-5: holds these medicines' prices until the transaction ends, and returns their Normal
   * Sale prices as they stand once held (a medicine the pharmacy does not have is left out).
   *
   * <p>The lock is the product row's ({@code FOR NO KEY UPDATE}): it waits for any other save
   * holding the medicine, or changing its row, to commit, and does not block reads, sales or rows
   * that only refer to the product. A row lock, not an advisory lock, so a bulk update of the whole
   * catalogue does not fill the database's lock table. Rows are taken in one order (by uid, as the
   * database orders uuids) in chunks, so two saves holding many medicines, such as two imports or a
   * bulk update and an import, cannot deadlock. Call it before reading the prices to check.
   */
  Map<UUID, BigDecimal> hold(Collection<UUID> productUids) {
    if (productUids == null || productUids.isEmpty()) {
      return Map.of();
    }
    // The text form of a uuid sorts as the database sorts uuids (byte by byte, unsigned).
    List<UUID> sorted =
        productUids.stream()
            .filter(Objects::nonNull)
            .distinct()
            .sorted(Comparator.comparing(UUID::toString))
            .toList();
    Map<UUID, BigDecimal> normal = new HashMap<>();
    for (int from = 0; from < sorted.size(); from += CHUNK) {
      List<UUID> chunk = sorted.subList(from, Math.min(from + CHUNK, sorted.size()));
      @SuppressWarnings("unchecked")
      List<Object[]> rows =
          entityManager
              .createNativeQuery(
                  "select p.uid, p.selling_price from catalogue.products p"
                      + " where p.uid in (:uids) order by p.uid for no key update")
              .setParameter("uids", chunk)
              .getResultList();
      for (Object[] row : rows) {
        normal.put((UUID) row[0], (BigDecimal) row[1]);
      }
    }
    return normal;
  }

  /** {@link #hold} for one medicine: its Normal Sale price once held, null when there is none. */
  BigDecimal holdOne(UUID productUid) {
    return productUid == null ? null : hold(List.of(productUid)).get(productUid);
  }

  /**
   * QA-PRICE-1: a price {@code percent} below Normal needs a manager when it is more than the
   * pharmacy's maximum discount: the DEEP_PROMOTION approval, {@code percent} its amount. Null
   * needs none.
   */
  void require(BigDecimal percent, String reference) {
    if (deep(percent)) {
      approvals.require(ApprovalActions.DEEP_PROMOTION, percent, reference);
    }
  }

  /**
   * {@link #require(BigDecimal, String)} for a price that stands for several (an import's deep
   * prices, QA-IMP-2): the 403 lists them ({@code items}).
   */
  void require(BigDecimal percent, String reference, List<String> items) {
    if (deep(percent)) {
      approvals.require(ApprovalActions.DEEP_PROMOTION, percent, reference, items);
    }
  }

  /** Whether {@code percent} below Normal is more than the pharmacy's maximum discount. */
  boolean deep(BigDecimal percent) {
    BigDecimal max = settings.maxDiscountPercent();
    return percent != null && max != null && percent.compareTo(max) > 0;
  }

  /** A medicine's Normal Sale price changed from {@code before} to {@code after}. */
  record NormalChange(
      UUID productUid, String sku, String name, BigDecimal before, BigDecimal after) {

    boolean raised() {
      return after != null && (before == null || after.compareTo(before) > 0);
    }
  }

  /** A Normal change and how far its deepest plan or branch price now is below it. */
  record Deepened(NormalChange change, BigDecimal percent) {}

  /**
   * QA-PRICE-3: one save's Normal changes. Unless they are being approved together ({@link
   * #together}), the ones that leave a price too deep need one approval now (403 approval_required,
   * DEEP_PROMOTION).
   */
  void changed(Collection<NormalChange> changes) {
    Pending pending = pending();
    if (pending != null) {
      pending.changes.addAll(changes);
      return;
    }
    requireFor(deepened(changes));
  }

  /**
   * From now to the end of the transaction, Normal changes are collected and approved once, by
   * {@link #requireTogether} (an import's rows). Fails closed: those still unapproved at commit are
   * asked for then, so the commit is refused without an approval.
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

  /** The changes collected since {@link #together}: one approval for all of them, if needed. */
  void requireTogether() {
    Pending pending = pending();
    if (pending != null) {
      approveCollected(pending);
    }
  }

  private void approveCollected(Pending pending) {
    List<NormalChange> collected = List.copyOf(pending.changes);
    requireFor(deepened(collected), true);
    pending.changes.removeAll(collected);
  }

  private static Pending pending() {
    return TransactionSynchronizationManager.getResource(TOGETHER) instanceof Pending p ? p : null;
  }

  private static final class Pending {
    private final List<NormalChange> changes = new ArrayList<>();
  }

  /**
   * The changes that raise Normal so far that one of the medicine's fixed plan prices (a
   * switched-on plan, any quantity break) or branch prices is more than the maximum discount below
   * the new Normal; with how far the deepest one is.
   */
  List<Deepened> deepened(Collection<NormalChange> changes) {
    List<NormalChange> raised = changes.stream().filter(NormalChange::raised).toList();
    if (raised.isEmpty() || settings.maxDiscountPercent() == null) {
      return List.of();
    }
    List<UUID> uids = raised.stream().map(NormalChange::productUid).distinct().toList();
    Map<UUID, BigDecimal> lowest = new HashMap<>();
    for (int from = 0; from < uids.size(); from += CHUNK) {
      List<UUID> chunk = uids.subList(from, Math.min(from + CHUNK, uids.size()));
      lowest(listItems.lowestActiveOf(chunk), lowest);
      lowest(branchPrices.lowestOf(chunk), lowest);
    }
    List<Deepened> out = new ArrayList<>();
    for (NormalChange change : raised) {
      BigDecimal percent = below(change.after(), lowest.get(change.productUid()));
      if (deep(percent)) {
        out.add(new Deepened(change, percent));
      }
    }
    return out;
  }

  private static void lowest(List<Object[]> rows, Map<UUID, BigDecimal> into) {
    for (Object[] row : rows) {
      into.merge((UUID) row[0], (BigDecimal) row[1], BigDecimal::min);
    }
  }

  /**
   * One DEEP_PROMOTION approval for these: amount the deepest percent, reference the deepest
   * change's (and how many more). None when empty.
   */
  void requireFor(List<Deepened> deepened) {
    requireFor(deepened, false);
  }

  /**
   * {@link #requireFor(List)}; {@code bound} (an import's changes, QA-IMP-2): the reference also
   * ends with a digest of every change it covers (code, new Normal, percent), so an approval for
   * one file never approves another, and the 403 lists the changes ({@code items}).
   */
  private void requireFor(List<Deepened> deepened, boolean bound) {
    if (deepened.isEmpty()) {
      return;
    }
    Comparator<Deepened> deepestFirst =
        Comparator.comparing(Deepened::percent)
            .reversed()
            .thenComparing(d -> d.change().sku() == null ? "" : d.change().sku());
    List<Deepened> ordered = deepened.stream().sorted(deepestFirst).toList();
    Deepened deepest = ordered.getFirst();
    if (!bound) {
      String reference =
          reference(deepest.change())
              + (deepened.size() > 1 ? " and " + (deepened.size() - 1) + " more" : "");
      approvals.require(ApprovalActions.DEEP_PROMOTION, deepest.percent(), reference);
      return;
    }
    List<String> items =
        ordered.stream()
            .map(d -> reference(d.change()) + ", " + d.percent().toPlainString() + "%")
            .toList();
    List<String> content =
        ordered.stream()
            .map(
                d ->
                    d.change().sku()
                        + "\t"
                        + Amounts.money(d.change().after()).toPlainString()
                        + "\t"
                        + d.percent().toPlainString())
            .toList();
    approvals.require(
        ApprovalActions.DEEP_PROMOTION,
        deepest.percent(),
        ApprovalReference.of("", reference(deepest.change()), ordered.size(), content),
        items);
  }

  /**
   * The approval's reference for a Normal change: the medicine's name (cut to 120 characters) and
   * code, and its new Normal price, such as {@code Insulin pen (P00001): Normal Sale 60000.00}.
   */
  static String reference(NormalChange change) {
    String name = change.name() == null ? "?" : change.name();
    if (name.length() > 120) {
      name = name.substring(0, 120);
    }
    return name
        + " ("
        + change.sku()
        + "): Normal Sale "
        + Amounts.money(change.after()).toPlainString();
  }

  /**
   * How far {@code price} is below {@code normal}, in percent rounded up to the cent (so a price a
   * fraction past the maximum counts as past it); null when it is not below.
   */
  static BigDecimal below(BigDecimal normal, BigDecimal price) {
    if (normal == null || normal.signum() <= 0 || price == null || price.compareTo(normal) >= 0) {
      return null;
    }
    return normal.subtract(price).multiply(HUNDRED).divide(normal, 2, RoundingMode.UP);
  }

  static BigDecimal deeper(BigDecimal a, BigDecimal b) {
    return a == null ? b : b == null ? a : a.max(b);
  }
}
