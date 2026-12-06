package tz.co.pharmacy.modules.catalogue.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.catalogue.domain.PriceList;
import tz.co.pharmacy.modules.catalogue.domain.PriceListItem;
import tz.co.pharmacy.modules.catalogue.domain.Product;
import tz.co.pharmacy.modules.catalogue.persistence.PriceListRepository;
import tz.co.pharmacy.modules.catalogue.persistence.ProductRepository;
import tz.co.pharmacy.modules.catalogue.ports.inbound.PlanHolds;
import tz.co.pharmacy.modules.catalogue.ports.inbound.PricingService;
import tz.co.pharmacy.platform.kernel.AllBranches;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.audit.AuditLog;

/**
 * A pricing plan re-checked on its start date (the owner's decision of 6 Dec 2026; see {@link
 * PlanHolds}). The plan is judged as a save that brings it into its dates is ({@link
 * DeepPrices#requirePlan}): every price against the medicine's Normal Sale price as it stands now
 * (QA-PRICE-5: the medicines are held first), and its rule.
 */
@Service
@RequiredArgsConstructor
class PlanHoldsImpl implements PlanHolds {

  /** The longest reason kept. */
  private static final int REASON = 1000;

  private final PriceListRepository lists;
  private final ProductRepository products;
  private final DeepPrices deep;
  private final PricingServiceImpl pricing;
  private final AuditLog audit;
  private final Clock clock;

  @Override
  @Transactional
  public List<HeldPlan> checkStartingPlans() {
    LocalDate today = deep.today();
    List<HeldPlan> held = new ArrayList<>();
    for (PriceList list : lists.startsDue(today)) {
      list.startChecked();
      if (!list.validOn(today)) {
        // Switched off, past its dates or already held: it prices nothing; a save that brings it
        // back is judged then.
        continue;
      }
      Judged judged = judge(list);
      if (judged.needed().isEmpty() && !judged.ruleNeeded()) {
        continue;
      }
      String reason = judged.reason();
      list.hold(clock.instant(), reason);
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("plan", list.getName());
      details.put("validFrom", String.valueOf(list.getValidFrom()));
      details.put("prices", judged.count());
      details.put("deepestPercent", judged.deepest());
      details.put("reason", reason);
      audit.record("PRICE_PLAN_HELD", "PriceList", list.getUid(), null, details);
      held.add(
          new HeldPlan(
              list.getUid(),
              list.getName(),
              list.getValidFrom(),
              judged.count(),
              judged.deepest(),
              reason));
    }
    lists.flush();
    return held;
  }

  @Override
  @Transactional
  public PricingService.PriceListView release(UUID planUid) {
    // #123, #131: a price list applies at every branch.
    AllBranches.require("a price list", null);
    PriceList list =
        lists
            .findByUid(planUid)
            .orElseThrow(() -> Refusal.notFound("price_list_not_found", "No such price list."));
    if (!list.isHeld()) {
      throw Refusal.conflict("price_plan_not_held", "This pricing plan is not held.");
    }
    Judged judged = judge(list);
    // The approval a save bringing the plan into its dates asks for: same amount, reference and
    // items, from a manager who works at every branch (api#149).
    deep.requirePlan(list.getName(), judged.priced(), judged.rule());
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("heldAt", String.valueOf(list.getHeldAt()));
    before.put("reason", list.getHeldReason());
    list.release();
    lists.saveAndFlush(list);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("plan", list.getName());
    after.put("prices", judged.count());
    after.put("deepestPercent", judged.deepest());
    audit.record("PRICE_PLAN_RELEASED", "PriceList", list.getUid(), before, after);
    return pricing
        .priceList(planUid)
        .orElseThrow(() -> Refusal.notFound("price_list_not_found", "No such price list."));
  }

  /**
   * The plan's prices against Normal now: every price below Normal ({@code priced}, as {@link
   * DeepPrices#requirePlan} takes them), those that need a manager ({@code needed}, deepest first)
   * and its rule ({@code rule}, the percent below Normal; null for none).
   */
  private Judged judge(PriceList list) {
    Map<UUID, BigDecimal> normal =
        deep.hold(list.getItems().stream().map(PriceListItem::getProductUid).toList());
    Map<UUID, Product> byUid =
        normal.isEmpty()
            ? Map.of()
            : products.findByUidIn(normal.keySet()).stream()
                .collect(Collectors.toMap(Product::getUid, Function.identity()));
    List<DeepPrices.Priced> priced = new ArrayList<>();
    for (PriceListItem i : list.getItems()) {
      BigDecimal percent = DeepPrices.depth(normal.get(i.getProductUid()), i.getPrice());
      if (percent != null) {
        Product product = byUid.get(i.getProductUid());
        priced.add(
            new DeepPrices.Priced(
                product == null ? "?" : product.getName(),
                product == null ? null : product.getSku(),
                i.getMinQuantity(),
                i.getPrice(),
                percent));
      }
    }
    BigDecimal adjustment = list.getAdjustmentPercent();
    BigDecimal rule =
        adjustment != null && adjustment.signum() < 0
            ? adjustment.negate().setScale(2, RoundingMode.UP)
            : null;
    List<DeepPrices.Priced> needed =
        priced.stream()
            .filter(p -> deep.needs(p.percent()))
            .sorted(
                Comparator.comparing(DeepPrices.Priced::percent)
                    .reversed()
                    .thenComparing(p -> p.code() == null ? "" : p.code())
                    .thenComparingInt(DeepPrices.Priced::minQuantity))
            .toList();
    return new Judged(priced, needed, rule, deep.needs(rule));
  }

  private record Judged(
      List<DeepPrices.Priced> priced,
      List<DeepPrices.Priced> needed,
      BigDecimal rule,
      boolean ruleNeeded) {

    int count() {
      return needed.size() + (ruleNeeded ? 1 : 0);
    }

    BigDecimal deepest() {
      BigDecimal deepest = needed.isEmpty() ? null : needed.getFirst().percent();
      return ruleNeeded ? DeepPrices.deeper(deepest, rule) : deepest;
    }

    /**
     * As a manager reads it: {@code On its first day, 2 prices are past the maximum discount below
     * Normal Sale: Insulin pen (P00006): 100.00, 99.84% and 1 more. A manager must approve them.}
     */
    String reason() {
      StringBuilder out = new StringBuilder("On its first day, ");
      int n = count();
      out.append(n == 1 ? "1 price is" : n + " prices are")
          .append(" past the maximum discount below Normal Sale: ");
      if (!needed.isEmpty()) {
        out.append(needed.getFirst().shown());
      } else {
        out.append("rule, ").append(rule.toPlainString()).append("% below Normal");
      }
      if (n > 1) {
        out.append(" and ").append(n - 1).append(" more");
      }
      out.append(". A manager must approve ").append(n == 1 ? "it" : "them").append('.');
      return out.length() > REASON ? out.substring(0, REASON) : out.toString();
    }
  }
}
