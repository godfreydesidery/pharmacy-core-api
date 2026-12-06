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
import tz.co.pharmacy.modules.catalogue.persistence.PriceChangeRepository;
import tz.co.pharmacy.modules.catalogue.persistence.PriceListItemRepository;
import tz.co.pharmacy.modules.catalogue.ports.outbound.PricingSettings;
import tz.co.pharmacy.modules.catalogue.ports.outbound.ProductStock;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.ApprovalReference;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Clocks;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.TenantCalendar;
import tz.co.pharmacy.platform.kernel.Warnings;

/**
 * Prices more than the pharmacy's maximum discount below a medicine's Normal Sale price: a
 * manager's decision (DEEP_PRICE, the owner's decision of 6 Dec 2026; DEEP_PROMOTION stays for
 * promotions), wherever they come from.
 *
 * <p>QA-PRICE-1 checks a plan price, plan rule or branch price when it is set, against the Normal
 * price as it stands then. QA-PRICE-3 closes the other order: a Normal price <b>raised</b> so far
 * that a price already set for the medicine ends up deep. The prices that count are its fixed
 * prices in every switched-on plan in its dates (every quantity break) and its branch prices; plan
 * rules and promotions are percentages of Normal, so a new Normal moves them with it. #137: a
 * Normal price <b>cut</b> by more than the maximum discount needs the same approval (small cuts
 * stay free); api#150: the cut is measured from the highest Normal price of the last {@link
 * #NORMAL_WINDOW 30 days}, not from the price just before the save, so small steps add up. And a
 * price of 0 anywhere (Normal, plan, price list, branch) always needs it, at 100%.
 *
 * <p>One approval covers one save, and names exactly what it covers (QA-PRICE-8, api#141): a single
 * price names the medicine, the price and how far below Normal it is; a save of several prices (a
 * price list, a bulk update, an import) names the deepest one, how many more, and ends with a
 * digest of every one, and its 403 lists them ({@code items}). An approval for one medicine never
 * covers another. Its amount is the deepest percent, rounded up to the cent ({@link #below}).
 *
 * <p>QA-PRICE-5: each check reads what the other order wrote, so the two must not run side by side
 * for one medicine. Every save that changes a medicine's Normal price or one of the prices judged
 * against it first {@link #hold holds} the medicine: its product row is locked until the
 * transaction ends, and the check reads only after that. A save that waits longer than the
 * database's lock timeout is refused with 409 prices_busy (QA-PRICE-7, api#142).
 */
@Component
@RequiredArgsConstructor
class DeepPrices {

  private static final BigDecimal HUNDRED = new BigDecimal("100");

  /** How far below Normal a price of 0 is: always a manager's decision. */
  static final BigDecimal ALL = new BigDecimal("100.00");

  /** Products asked about per query, well below the database's limit of parameters. */
  private static final int CHUNK = 1000;

  /** The longest plan name a reference quotes. */
  private static final int PLAN = 60;

  private static final String TOGETHER = DeepPrices.class.getName() + ".together";

  /**
   * api#150: a Normal cut is measured from the highest Normal price of this long back (the same
   * window #137 values cost-0 stock with).
   */
  static final java.time.Duration NORMAL_WINDOW = java.time.Duration.ofDays(30);

  private final PricingSettings settings;
  private final Approvals approvals;
  private final BranchPriceRepository branchPrices;
  private final PriceListItemRepository listItems;
  private final TenantCalendar calendar;
  private final PriceChangeRepository priceChanges;
  private final ProductStock stock;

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
   *
   * <p>QA-PRICE-7: when another save holds them longer than the database waits for a lock, 409
   * prices_busy (nothing saved; the same request may succeed in a moment).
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
      List<Object[]> rows;
      try {
        @SuppressWarnings("unchecked")
        List<Object[]> locked =
            entityManager
                .createNativeQuery(
                    "select p.uid, p.selling_price from catalogue.products p"
                        + " where p.uid in (:uids) order by p.uid for no key update")
                .setParameter("uids", chunk)
                .getResultList();
        rows = locked;
      } catch (RuntimeException failure) {
        if (lockLost(failure)) {
          throw busy();
        }
        throw failure;
      }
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

  /** QA-PRICE-7: 409 prices_busy, Retry-After 1. */
  static Refusal busy() {
    return Refusal.busy(
        "prices_busy",
        "Another price change for these medicines is still saving. Try again in a moment.",
        1);
  }

  /** Whether a failure is, somewhere in its causes, a lock the database gave up waiting for. */
  static boolean lockLost(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof org.springframework.dao.PessimisticLockingFailureException
          || t instanceof jakarta.persistence.LockTimeoutException
          || t instanceof jakarta.persistence.PessimisticLockException) {
        return true;
      }
      if (t instanceof java.sql.SQLException sql) {
        String state = sql.getSQLState();
        if ("55P03".equals(state) || "40P01".equals(state)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * FRD-8: a promotion deeper than the pharmacy's maximum discount needs a manager (DEEP_PROMOTION,
   * amount its percent off). A 100% promotion keeps this rule. {@code everyBranch}: one for every
   * branch, approved only by someone who works at every branch (QA-APPR-3, api#149).
   */
  void requirePromotion(BigDecimal percent, String reference, boolean everyBranch) {
    if (deep(percent)) {
      require(ApprovalActions.DEEP_PROMOTION, percent, reference, null, everyBranch);
    }
  }

  /**
   * The approval: {@code everyBranch} (a price that applies at every branch) only from a manager
   * who works at every branch, whatever branch the request named (QA-APPR-3, api#149).
   */
  private void require(
      String action, BigDecimal amount, String reference, List<String> items, boolean everyBranch) {
    if (everyBranch) {
      approvals.requireAtEveryBranch(action, amount, reference, items);
    } else {
      approvals.require(action, amount, reference, items);
    }
  }

  /**
   * One price {@code percent} below Normal (see {@link #depth}): when it needs a manager ({@link
   * #needs}), the DEEP_PRICE approval, {@code percent} its amount, {@code reference} (cut to {@link
   * ApprovalReference#MAX}) naming the medicine and the price. Null needs none. {@code
   * everyBranch}: a plan price, approved only by someone who works at every branch (QA-APPR-3,
   * api#149); a branch price keeps the branch's approvers.
   */
  void requireOne(BigDecimal percent, String reference, boolean everyBranch) {
    if (needs(percent)) {
      require(
          ApprovalActions.DEEP_PRICE,
          percent,
          ApprovalReference.fit(reference, ApprovalReference.MAX),
          null,
          everyBranch);
    }
  }

  /**
   * Whether a price {@code percent} below Normal needs a manager: more than the pharmacy's maximum
   * discount, or 100% (a price of 0, whatever the maximum).
   */
  boolean needs(BigDecimal percent) {
    return percent != null && (percent.compareTo(HUNDRED) >= 0 || deep(percent));
  }

  /** Whether {@code percent} below Normal is more than the pharmacy's maximum discount. */
  boolean deep(BigDecimal percent) {
    BigDecimal max = settings.maxDiscountPercent();
    return percent != null && max != null && percent.compareTo(max) > 0;
  }

  /** The pharmacy's day, for plans in their dates (#6 of 6 Dec 2026). */
  java.time.LocalDate today() {
    return calendar.today();
  }

  /** The branch's name, for a branch price's reference; null when unknown. */
  String branchName(UUID branchUid) {
    try {
      return settings.branchName(branchUid);
    } catch (Refusal unknown) {
      return null;
    }
  }

  // ------------------------------------------------------------------ several prices of one save

  /**
   * A price of one save, judged against Normal: the medicine (name, code), the quantity it applies
   * from, the price and how far below Normal it is.
   */
  record Priced(String name, String code, int minQuantity, BigDecimal price, BigDecimal percent) {

    /** As a manager reads it: {@code Insulin pen (P00006) (10+): 30000.00, 50.00%}. */
    String shown() {
      return ApprovalReference.product(name, code)
          + (minQuantity > 1 ? " (" + minQuantity + "+)" : "")
          + ": "
          + Amounts.money(price).toPlainString()
          + ", "
          + percent.toPlainString()
          + "%";
    }

    /** What the digest binds: code, quantity break, price, percent. */
    String content() {
      return code
          + "\t"
          + minQuantity
          + "\t"
          + Amounts.money(price).toPlainString()
          + "\t"
          + percent.toPlainString();
    }
  }

  /**
   * QA-PRICE-8: the prices one save of a plan sets (a price list saved by hand or imported, a bulk
   * update of a plan) and its rule. Those that need a manager ({@link #needs}) need one DEEP_PRICE
   * approval: amount the deepest percent; reference {@code <plan>: <name> (<code>)[ (<min>+)]:
   * <price>, <percent>%[ and N more] #<digest>}, the deepest first (ties: the smallest code, then
   * quantity), the digest covering every one; the 403 lists them ({@code items}). A rule deeper
   * than the maximum ({@code rulePercent}, null for none) is one of them, listed last; alone, its
   * reference is {@code <plan>: rule, <percent>% below Normal}.
   */
  void requirePlan(String plan, List<Priced> prices, BigDecimal rulePercent) {
    String head = ApprovalReference.fit(plan == null ? "?" : plan, PLAN) + ": ";
    List<Priced> needed =
        prices.stream()
            .filter(p -> needs(p.percent()))
            .sorted(
                Comparator.comparing(Priced::percent)
                    .reversed()
                    .thenComparing(p -> p.code() == null ? "" : p.code())
                    .thenComparingInt(Priced::minQuantity))
            .toList();
    boolean rule = needs(rulePercent);
    if (needed.isEmpty()) {
      if (rule) {
        approvals.requireAtEveryBranch(
            ApprovalActions.DEEP_PRICE,
            rulePercent,
            head + "rule, " + rulePercent.toPlainString() + "% below Normal",
            null);
      }
      return;
    }
    BigDecimal deepest = needed.getFirst().percent();
    List<String> shown = new ArrayList<>(needed.stream().map(Priced::shown).toList());
    List<String> content = new ArrayList<>(needed.stream().map(Priced::content).toList());
    if (rule) {
      deepest = deepest.max(rulePercent);
      shown.add("Rule: " + rulePercent.toPlainString() + "% below Normal");
      content.add("RULE\t" + rulePercent.toPlainString());
    }
    approvals.requireAtEveryBranch(
        ApprovalActions.DEEP_PRICE, deepest, ApprovalReference.of(head, shown, content), shown);
  }

  // ------------------------------------------------------------------ Normal prices

  /**
   * A medicine's Normal Sale price changed from {@code before} (null: a new medicine) to {@code
   * after}.
   */
  record NormalChange(
      UUID productUid, String sku, String name, BigDecimal before, BigDecimal after) {

    boolean raised() {
      return after != null && (before == null || after.compareTo(before) > 0);
    }

    /** Set to 0 by this save (a new medicine at 0, or a price that was not 0). */
    boolean zeroed() {
      return after != null && after.signum() == 0 && (before == null || before.signum() != 0);
    }
  }

  /**
   * A Normal change that needs a manager and how far: the deepest plan or branch price below the
   * new Normal (a raise), the cut (a cut), or 100 (a price of 0). {@code high}: for a cut, the
   * highest Normal price of the last {@link #NORMAL_WINDOW} it is measured from (api#150); null
   * otherwise.
   */
  record Deepened(NormalChange change, BigDecimal percent, BigDecimal high) {

    Deepened(NormalChange change, BigDecimal percent) {
      this(change, percent, null);
    }
  }

  /**
   * One save's Normal changes. Unless they are being approved together ({@link #together}), those
   * that need a manager ({@link #judged}) need one approval now (403 approval_required,
   * DEEP_PRICE).
   */
  void changed(Collection<NormalChange> changes) {
    Pending pending = pending();
    if (pending != null) {
      pending.changes.addAll(changes);
      return;
    }
    requireFor(judged(changes), false);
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
    requireFor(judged(collected), true);
    pending.changes.removeAll(collected);
  }

  private static Pending pending() {
    return TransactionSynchronizationManager.getResource(TOGETHER) instanceof Pending p ? p : null;
  }

  private static final class Pending {
    private final List<NormalChange> changes = new ArrayList<>();
  }

  /**
   * The Normal changes that need a manager: set to 0 (100%); cut by more than the maximum discount
   * below the highest Normal price the medicine had in the last {@link #NORMAL_WINDOW} (api#150, so
   * cuts in small steps add up; #137: in percent of that price, rounded up to the cent); raised so
   * far that one of the medicine's fixed plan prices (a switched-on plan in its dates, any quantity
   * break) or branch prices is more than the maximum below the new Normal (QA-PRICE-3: how far the
   * deepest one is). A save that raises Normal is never judged as a cut, even while it stays below
   * the high.
   */
  List<Deepened> judged(Collection<NormalChange> changes) {
    List<NormalChange> cuts =
        changes.stream()
            .filter(c -> !c.zeroed() && c.before() != null && c.after() != null)
            .filter(c -> c.after().compareTo(c.before()) < 0)
            .toList();
    Map<UUID, BigDecimal> high =
        highestNormal(cuts.stream().map(NormalChange::productUid).toList());
    List<Deepened> out = new ArrayList<>();
    for (NormalChange change : changes) {
      if (change.zeroed()) {
        out.add(new Deepened(change, ALL));
      } else if (cuts.contains(change)) {
        BigDecimal from = deeper(change.before(), high.get(change.productUid()));
        BigDecimal cut = below(from, change.after());
        if (deep(cut)) {
          out.add(new Deepened(change, cut, from));
        }
      }
    }
    out.addAll(deepened(changes.stream().filter(c -> !c.zeroed()).toList()));
    return out;
  }

  /**
   * api#150: per medicine of these, the highest Normal Sale price it had in the last {@link
   * #NORMAL_WINDOW}, from its price history (the old price of a change in the window stood until
   * then, so it counts too). A medicine without a change in the window is left out: its price now
   * is its highest.
   */
  Map<UUID, BigDecimal> highestNormal(Collection<UUID> productUids) {
    List<UUID> uids = productUids.stream().filter(Objects::nonNull).distinct().toList();
    if (uids.isEmpty()) {
      return Map.of();
    }
    java.time.Instant since = Clocks.now().minus(NORMAL_WINDOW);
    Map<UUID, BigDecimal> high = new HashMap<>();
    for (int from = 0; from < uids.size(); from += CHUNK) {
      for (Object[] row :
          priceChanges.highestNormalRowsOf(
              uids.subList(from, Math.min(from + CHUNK, uids.size())), since)) {
        BigDecimal top = deeper((BigDecimal) row[1], (BigDecimal) row[2]);
        if (top != null) {
          high.merge((UUID) row[0], top, BigDecimal::max);
        }
      }
    }
    return high;
  }

  /**
   * The changes that raise Normal so far that one of the medicine's fixed plan prices (a
   * switched-on plan in its dates, any quantity break) or branch prices is more than the maximum
   * discount below the new Normal; with how far the deepest one is.
   */
  List<Deepened> deepened(Collection<NormalChange> changes) {
    List<NormalChange> raised = changes.stream().filter(NormalChange::raised).toList();
    if (raised.isEmpty() || settings.maxDiscountPercent() == null) {
      return List.of();
    }
    List<UUID> uids = raised.stream().map(NormalChange::productUid).distinct().toList();
    java.time.LocalDate day = calendar.today();
    Map<UUID, BigDecimal> lowest = new HashMap<>();
    for (int from = 0; from < uids.size(); from += CHUNK) {
      List<UUID> chunk = uids.subList(from, Math.min(from + CHUNK, uids.size()));
      lowest(listItems.lowestActiveOf(chunk, day), lowest);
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
   * One DEEP_PRICE approval for these: amount the deepest percent. {@code bound} false (one
   * medicine's save): reference the medicine's ({@link #reference}). {@code bound} (a save of
   * several: a bulk update, an import, QA-IMP-2): the deepest one's (ties: the smallest code), "and
   * N more", and a digest of every change it covers (code, new Normal, percent), so an approval for
   * one never approves another; the 403 lists them ({@code items}). None when empty.
   */
  void requireFor(List<Deepened> deepened, boolean bound) {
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
          reference(deepest)
              + (deepened.size() > 1 ? " and " + (deepened.size() - 1) + " more" : "");
      approvals.requireAtEveryBranch(
          ApprovalActions.DEEP_PRICE,
          deepest.percent(),
          ApprovalReference.fit(reference, ApprovalReference.MAX),
          null);
      return;
    }
    List<String> items = ordered.stream().map(DeepPrices::item).toList();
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
    approvals.requireAtEveryBranch(
        ApprovalActions.DEEP_PRICE,
        deepest.percent(),
        ApprovalReference.of("", reference(deepest), ordered.size(), content),
        items);
  }

  /**
   * The approval's reference for a Normal change that needs one: {@link #reference(NormalChange)};
   * for a cut, also how far below the highest Normal of the last 30 days it is (api#150), such as
   * {@code Insulin pen (P00001): Normal Sale 43000.00, 28.34% below the 30-day high of 60000.00}.
   */
  static String reference(Deepened deepened) {
    if (deepened.high() == null) {
      return reference(deepened.change());
    }
    return reference(deepened.change())
        + ", "
        + deepened.percent().toPlainString()
        + "% below the 30-day high of "
        + Amounts.money(deepened.high()).toPlainString();
  }

  /** One change as a save of several lists it ({@code items}): its reference and its percent. */
  static String item(Deepened deepened) {
    return deepened.high() == null
        ? reference(deepened.change()) + ", " + deepened.percent().toPlainString() + "%"
        : reference(deepened);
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

  // ------------------------------------------------------------------ below cost

  /**
   * The cost a price of this medicine is compared with for the below-cost warning (the owner's
   * decision of 6 Dec 2026, round 6): the unit cost of its latest received batch (goods receipt,
   * any branch, above 0), else {@code catalogueCost}.
   */
  BigDecimal cost(UUID productUid, BigDecimal catalogueCost) {
    if (productUid == null) {
      return catalogueCost;
    }
    BigDecimal received = stock.latestReceivedCosts(List.of(productUid)).get(productUid);
    return received != null ? received : catalogueCost;
  }

  /**
   * {@link #cost} for several medicines at once: per medicine of {@code catalogueCosts} (uid to its
   * catalogue cost price), the cost its prices are compared with.
   */
  Map<UUID, BigDecimal> costs(Map<UUID, BigDecimal> catalogueCosts) {
    if (catalogueCosts.isEmpty()) {
      return Map.of();
    }
    Map<UUID, BigDecimal> received = stock.latestReceivedCosts(catalogueCosts.keySet());
    Map<UUID, BigDecimal> out = new HashMap<>();
    catalogueCosts.forEach(
        (uid, catalogue) -> {
          BigDecimal cost = received.getOrDefault(uid, catalogue);
          if (cost != null) {
            out.put(uid, cost);
          }
        });
    return out;
  }

  /**
   * The owner's decision of 6 Dec 2026: a price below the medicine's cost ({@link #cost}: its
   * latest received batch's, else the catalogue's) is allowed, and the save answers with a {@code
   * below_cost} warning. {@code plan} null for Normal Sale; {@code where} names a branch price ("at
   * Kariakoo"), else null. Nothing when the price is not below a cost above 0.
   */
  static void warnBelowCost(
      UUID productUid,
      String name,
      String code,
      String plan,
      String where,
      BigDecimal price,
      BigDecimal cost,
      String field) {
    if (price == null || cost == null || cost.signum() <= 0 || price.compareTo(cost) >= 0) {
      return;
    }
    String medicine = ApprovalReference.product(name, code);
    String in = (plan == null ? "Normal Sale" : plan) + (where == null ? "" : " " + where);
    Warnings.add(
        new Warnings.Warning(
            Warnings.BELOW_COST,
            medicine
                + " is priced below its cost in "
                + in
                + ": "
                + Amounts.money(price).toPlainString()
                + " against a cost of "
                + Amounts.money(cost).toPlainString()
                + ".",
            field,
            productUid,
            name,
            plan,
            Amounts.money(price),
            Amounts.money(cost)));
  }

  // ------------------------------------------------------------------ arithmetic

  /**
   * How far {@code price} is below {@code normal} for the deep-price rule: {@link #ALL} (100) for a
   * price of 0, whatever Normal is; otherwise {@link #below}.
   */
  static BigDecimal depth(BigDecimal normal, BigDecimal price) {
    if (price != null && price.signum() == 0) {
      return ALL;
    }
    return below(normal, price);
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
