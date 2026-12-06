package tz.co.pharmacy.modules.catalogue.ports.inbound;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Prices beyond the catalogue price: price lists (per customer type or for one customer, with
 * quantity breaks), branch prices and promotions; and the price of a line for a customer at a
 * branch.
 */
public interface PricingService {

  /**
   * Every plan, by name, without its items ({@code items} null; {@code itemCount} says how many): a
   * plan's items are read a page at a time ({@link #planItems}) or with {@link #priceList}.
   */
  List<PriceListView> priceLists();

  /** One plan with all its items. */
  java.util.Optional<PriceListView> priceList(UUID uid);

  /**
   * Creates ({@code uid} null) or replaces a price list and its items. A change that names no items
   * (null or empty) keeps the plan's items. On an active plan in its dates, a new or lower price
   * (or a new or deeper {@code adjustmentPercent}) more than the pharmacy's maximum discount below
   * the Normal Sale price, or a price of 0, needs a manager's approval (403 approval_required,
   * DEEP_PRICE, amount the deepest percent below Normal, 100 for 0); switching a plan on, or
   * bringing it into its dates, counts all of its prices. A plan off or out of its dates is not
   * checked. The same holds for an import, a bulk update and one price set in a plan. QA-PRICE-8:
   * the reference names the prices: {@code <plan>: <name> (<code>)[ (<min>+)]: <price>, <percent>%[
   * and N more] #<digest>} (a rule alone: {@code <plan>: rule, <percent>% below Normal}), and the
   * 403 lists them ({@code items}). A price list applies at every branch: saving or deleting one
   * needs a person who works at every branch (403 all_branches_required). Prices below the
   * medicine's cost are saved with a {@code below_cost} warning each.
   *
   * <p>A plan saved to start later is judged on its start date ({@link PlanHolds}); a plan held
   * then prices no sale, and a save of it that passes the deep-price check (all of its prices
   * counted, with the approval they need) releases it.
   *
   * <p>QA-PRICE-5: every save that changes a Normal Sale price or a price judged against it (this,
   * an import, {@link #setBranchPrice}, {@link #setPrice}, an applied {@link #bulk}, {@code
   * CatalogueService.changeProduct}) first holds its medicines until it commits, then checks; two
   * such saves for one medicine run one after the other, the second judged against what the first
   * saved, so a Normal raise and a deep price sent at the same moment cannot both pass unapproved.
   */
  PriceListView savePriceList(UUID uid, PriceListCommand command);

  void deletePriceList(UUID uid);

  List<BranchPriceView> branchPrices();

  /**
   * Sets a product's price at a branch; a null price removes it. A new or lower price more than the
   * pharmacy's maximum discount below the Normal Sale price, or of 0, needs a manager's approval
   * (403 approval_required, DEEP_PRICE, amount the percent below Normal, 100 for 0; reference
   * {@code Branch price at <branch>: <name> (<code>): <price>, <percent>%}), judged against Normal
   * as it stands once the medicine is held (QA-PRICE-5, see {@link #savePriceList}). A price below
   * the cost is saved with a {@code below_cost} warning.
   */
  void setBranchPrice(UUID productUid, UUID branchUid, BigDecimal price);

  List<PromotionView> promotions();

  /** One promotion, switched on or off. */
  java.util.Optional<PromotionView> promotion(UUID uid);

  /**
   * Creates ({@code uid} null) or changes a promotion. Saving one that is on and deeper than the
   * pharmacy's maximum discount needs a manager's approval each time (403 approval_required,
   * DEEP_PROMOTION, amount the percentOff); switching one off never does. One for every branch
   * ({@code branchUid} null, now or before) is saved or switched off only by a person who works at
   * every branch (403 all_branches_required, field branchUid; #123).
   */
  PromotionView savePromotion(UUID uid, PromotionCommand command);

  /**
   * Switches the promotion off; it is never deleted, so sales priced by it keep naming it (FRD-8).
   * 404 promotion_not_found.
   */
  PromotionView switchOffPromotion(UUID uid);

  /**
   * Each line's unit price for the customer (type and uid, either may be null) at the branch on the
   * day, with where it came from; the catalogue price when nothing else applies. A plan's rule or a
   * promotion that leaves a positive price rounds it to the minor units, never to 0 (QA-PRICE-6).
   */
  List<PricedLine> price(
      UUID branchUid,
      String customerType,
      UUID customerUid,
      List<PriceRequest> lines,
      LocalDate on);

  /**
   * The prices of a basket under a chosen plan: {@code null} takes the customer's own plan (their
   * special prices, else their type's), {@link PlanChoice#NORMAL} the Normal Sale prices, any other
   * choice that plan. A plan's price replaces the Normal Sale price (no promotion on top); a
   * medicine the plan has no price for takes the plan's rule, or is marked {@code unpriced} when it
   * has none. 422 price_plan_not_found for a plan that is missing, switched off or out of its
   * dates.
   */
  List<PricedLine> price(
      UUID branchUid,
      String customerType,
      UUID customerUid,
      PlanChoice plan,
      List<PriceRequest> lines,
      LocalDate on);

  /** The plan a customer buys under by default: their own, else their type's, else Normal Sale. */
  PlanView defaultPlan(UUID customerUid, String customerType, LocalDate on);

  /** The permission to sell under another plan than the customer's own. */
  String CHANGE_PLAN_PERMISSION = "sales.price_plan";

  /**
   * The plan a sale is priced under: the customer's own unless {@code requested} names another
   * ({@code NORMAL} or a plan's uid), which needs {@link #CHANGE_PLAN_PERMISSION} (403
   * price_plan_not_allowed) and an active plan in its dates (422 price_plan_not_found).
   */
  ResolvedPlan resolvePlan(String requested, UUID customerUid, String customerType, LocalDate on);

  /**
   * As {@link #resolvePlan(String, UUID, String, LocalDate)} for an insured sale: the insurer's
   * plan ({@code payerUid}), when it has one, comes before the customer's.
   */
  ResolvedPlan resolvePlan(
      String requested, UUID customerUid, String customerType, UUID payerUid, LocalDate on);

  /** The default plan of an insured sale: the insurer's, else the customer's. */
  PlanView defaultPlan(UUID customerUid, String customerType, UUID payerUid, LocalDate on);

  /**
   * Sets many prices at once: Normal Sale ({@code planUid} null) or a plan, to the Normal Sale
   * price ± {@code percent}, rounded to {@code roundTo} (NEAREST, UP or DOWN), for one category or
   * all, and for a plan only its medicines without a price when {@code onlyMissing}. {@code apply}
   * false previews; true saves, writing the price history (BULK). On Normal Sale, raising prices so
   * far that a medicine's fixed plan price or branch price ends up more than the maximum discount
   * below its new Normal, cutting them by more than the maximum discount, or to 0, needs one
   * manager's approval for the update (403 approval_required, DEEP_PRICE, QA-PRICE-3, #137; see
   * {@code CatalogueService.changeProduct}); on a plan, the prices it lowers past the maximum do
   * (see {@link #savePriceList}). The reference names the deepest, how many more and a digest of
   * every one; the 403 lists them. Applying needs a person who works at every branch (403
   * all_branches_required). {@code roundTo} null is 50, 0 no step (to the minor units).
   *
   * <p>QA-PRICE-6: rounding never turns a positive price into 0 and never moves a price against
   * {@code percent}. When the step would give 0 (20 + 10% to the nearest 50), or end a rise below
   * the Normal price it starts from (or a cut above it), the line keeps the unrounded price, to the
   * minor units (22.00), and says why in {@link BulkLine#note}. A Normal price of 0 stays 0. The
   * preview gives the same lines as the update.
   */
  BulkResult bulk(BulkCommand command, boolean apply);

  record BulkCommand(
      UUID planUid,
      BigDecimal percent,
      BigDecimal roundTo,
      String rounding,
      UUID categoryUid,
      Boolean onlyMissing) {}

  record BulkResult(String planName, List<BulkLine> lines, boolean applied) {}

  /**
   * One price a bulk update changes. {@code note} null when {@code newPrice} is rounded to the
   * step; {@code NOT_ROUNDED_ZERO} when it is the unrounded price because the step would have made
   * it 0, {@code NOT_ROUNDED_REVERSED} because the step would have moved it against the change
   * (QA-PRICE-6).
   */
  record BulkLine(
      UUID productUid,
      String code,
      String name,
      BigDecimal oldPrice,
      BigDecimal newPrice,
      String note) {}

  /** The plan to price with ({@code choice}, null for the customer's own) and the plan itself. */
  record ResolvedPlan(PlanChoice choice, PlanView plan, PlanView customerDefault) {}

  /** Normal Sale first, then every active plan, by name. */
  List<PlanView> plans();

  /**
   * As {@link #plans}, for the till's picker on {@code on}: each says whether it prices sales that
   * day and, when not, why (a held plan, or one on its unchecked first day, is priced as Normal).
   */
  List<TillPlanView> tillPlans(LocalDate on);

  /**
   * The pricing grid: every active medicine with its Normal Sale price and its price in each plan,
   * filtered by text (name, code, barcode) and category; {@code missingOnly} keeps the medicines
   * that some plan without a rule has no price for.
   */
  tz.co.pharmacy.platform.kernel.Page<GridRow> grid(
      String q,
      UUID categoryUid,
      boolean missingOnly,
      tz.co.pharmacy.platform.kernel.PageQuery query);

  /**
   * Sets one price: the Normal Sale price ({@code planUid} null) or the medicine's price in a plan
   * (from quantity 1); {@code price} null removes it from the plan. Writes the price history. A
   * Normal Sale price raised so far that one of the medicine's fixed plan prices or branch prices
   * ends up deep below it, cut by more than the maximum discount, or set to 0, needs a manager
   * (QA-PRICE-3, #137, as {@code CatalogueService.changeProduct}); a plan price is judged against
   * Normal as it stands once the medicine is held (QA-PRICE-5), in a plan switched on and in its
   * dates, and its approval names the plan, the medicine and the price (QA-PRICE-8: {@code <plan>:
   * <name> (<code>)[ (<min>+)]: <price>, <percent>%}). Needs a person who works at every branch
   * (403 all_branches_required, field plan). A price below the cost is saved with a {@code
   * below_cost} warning.
   */
  GridRow setPrice(UUID productUid, UUID planUid, BigDecimal price);

  /** As {@link #setPrice(UUID, UUID, BigDecimal)} from {@code minQuantity} (a quantity break). */
  GridRow setPrice(UUID productUid, UUID planUid, int minQuantity, BigDecimal price);

  /** Normal Sale and every plan (active or not), each with how many medicines it prices. */
  List<PlanCard> planCards();

  /**
   * One plan's rows: Normal Sale ({@code planUid} null) lists every active medicine; a plan lists
   * the medicines it prices (a row per quantity break), or with {@code notPriced} the active
   * medicines it has no price for. By text (name, code, barcode) and category.
   */
  tz.co.pharmacy.platform.kernel.Page<PlanItemRow> planItems(
      UUID planUid,
      String q,
      UUID categoryUid,
      boolean notPriced,
      tz.co.pharmacy.platform.kernel.PageQuery query);

  /** A medicine's price in Normal Sale and every plan: set, by the plan's rule, or blocked. */
  List<PlanPriceView> planPrices(UUID productUid);

  record PlanCard(
      UUID uid,
      String name,
      String customerType,
      UUID customerUid,
      String customerName,
      UUID payerUid,
      String payerName,
      BigDecimal rulePercent,
      boolean active,
      LocalDate validFrom,
      LocalDate validTo,
      long priced,
      /* The plan's version (null for Normal Sale), for If-Match when the plan is changed. */
      Long version,
      /* When it was held on its start date (it prices no sale until released); null: not held. */
      java.time.Instant heldAt,
      /* Why it is held, as a manager reads it; null when not held. */
      String heldReason) {}

  /** {@code price} null: not priced in the plan. */
  record PlanItemRow(
      UUID productUid,
      String code,
      String name,
      String barcode,
      String category,
      BigDecimal costPrice,
      BigDecimal normalPrice,
      int minQuantity,
      BigDecimal price) {}

  /** {@code basis}: PRICE (set in the plan), RULE (Normal ± the plan's %) or BLOCKED. */
  record PlanPriceView(
      UUID planUid,
      String planName,
      BigDecimal price,
      String basis,
      List<PriceBreak> breaks,
      boolean active) {}

  record PriceBreak(int minQuantity, BigDecimal price) {}

  /** A medicine's price changes, newest first. */
  List<PriceChangeView> history(UUID productUid);

  /** As {@link #savePriceList}, for an import: its price history says so. */
  PriceListView importPriceList(UUID uid, PriceListCommand command);

  /** Normal Sale ({@code planUid} null) or one plan, chosen for a sale. */
  record PlanChoice(UUID planUid) {
    public static final PlanChoice NORMAL = new PlanChoice(null);
  }

  /** A plan; {@code uid} null is Normal Sale. {@code rulePercent} null: no rule (blocks). */
  record PlanView(
      UUID uid,
      String name,
      BigDecimal rulePercent,
      String customerType,
      UUID customerUid,
      String customerName,
      UUID payerUid,
      String payerName) {
    public static PlanView normal() {
      return new PlanView(null, "Normal Sale", BigDecimal.ZERO, null, null, null, null, null);
    }
  }

  /**
   * A plan as the till lists it: {@link PlanView}'s fields, {@code available} when it prices sales
   * today, and when not {@code unavailableReason}: {@code HELD} (waiting for a manager), {@code
   * STARTING} (its first day, not yet checked) or {@code OUT_OF_DATES}.
   */
  record TillPlanView(
      UUID uid,
      String name,
      BigDecimal rulePercent,
      String customerType,
      UUID customerUid,
      String customerName,
      UUID payerUid,
      String payerName,
      boolean available,
      String unavailableReason) {
    public static TillPlanView of(PlanView p, String unavailableReason) {
      return new TillPlanView(
          p.uid(),
          p.name(),
          p.rulePercent(),
          p.customerType(),
          p.customerUid(),
          p.customerName(),
          p.payerUid(),
          p.payerName(),
          unavailableReason == null,
          unavailableReason);
    }
  }

  /** One row of the grid; {@code prices} holds each plan's price from quantity 1, where set. */
  record GridRow(
      UUID productUid,
      String code,
      String name,
      String barcode,
      String category,
      BigDecimal costPrice,
      BigDecimal normalPrice,
      Map<UUID, BigDecimal> prices) {}

  record PriceChangeView(
      UUID planUid,
      String planName,
      int minQuantity,
      BigDecimal oldPrice,
      BigDecimal newPrice,
      String source,
      String changedBy,
      java.time.Instant changedAt) {}

  record PriceListCommand(
      String name,
      String customerType,
      UUID customerUid,
      String customerName,
      BigDecimal adjustmentPercent,
      LocalDate validFrom,
      LocalDate validTo,
      Boolean active,
      List<ItemCommand> items,
      UUID payerUid,
      String payerName) {
    /** A plan that is not an insurer's. */
    public PriceListCommand(
        String name,
        String customerType,
        UUID customerUid,
        String customerName,
        BigDecimal adjustmentPercent,
        LocalDate validFrom,
        LocalDate validTo,
        Boolean active,
        List<ItemCommand> items) {
      this(
          name,
          customerType,
          customerUid,
          customerName,
          adjustmentPercent,
          validFrom,
          validTo,
          active,
          items,
          null,
          null);
    }
  }

  record ItemCommand(UUID productUid, Integer minQuantity, BigDecimal price) {}

  record PriceListView(
      UUID uid,
      String name,
      String customerType,
      UUID customerUid,
      String customerName,
      BigDecimal adjustmentPercent,
      LocalDate validFrom,
      LocalDate validTo,
      boolean active,
      /* null in the list of plans (priceLists); every item for one plan. */
      List<ItemView> items,
      UUID payerUid,
      String payerName,
      int itemCount,
      /* The plan's version: the ETag of /price-lists/{uid} and what If-Match names. */
      long version,
      /* When it was held on its start date (it prices no sale until released); null: not held. */
      java.time.Instant heldAt,
      /* Why it is held, as a manager reads it; null when not held. */
      String heldReason)
      implements tz.co.pharmacy.platform.kernel.Versioned {}

  record ItemView(UUID productUid, String productName, int minQuantity, BigDecimal price) {}

  record BranchPriceView(UUID productUid, String productName, UUID branchUid, BigDecimal price) {}

  record PromotionCommand(
      String name,
      BigDecimal percentOff,
      UUID productUid,
      UUID categoryUid,
      UUID branchUid,
      LocalDate validFrom,
      LocalDate validTo,
      Boolean active) {}

  record PromotionView(
      UUID uid,
      String name,
      BigDecimal percentOff,
      UUID productUid,
      String productName,
      UUID categoryUid,
      String categoryName,
      UUID branchUid,
      LocalDate validFrom,
      LocalDate validTo,
      boolean active) {}

  record PriceRequest(UUID productUid, int quantity) {}

  /**
   * {@code source}: RETAIL, BRANCH, LIST or PROMOTION; {@code label} names the list or promotion,
   * and {@code promotionUid} the promotion (source PROMOTION). {@code belowCost} warns when the
   * price is under the product's cost. {@code discountLayers}: how many of the layers that took the
   * price below Normal Sale it went through (a branch or plan price, a plan's rule, a promotion);
   * the till asks a manager when, with its own discount, two or more of them take the line more
   * than the maximum discount below Normal (#130).
   */
  record PricedLine(
      UUID productUid,
      int quantity,
      BigDecimal unitPrice,
      BigDecimal retailPrice,
      String source,
      String label,
      boolean belowCost,
      /* The chosen plan has no price and no rule for it: the sale is refused. */
      boolean unpriced,
      UUID promotionUid,
      int discountLayers) {}
}
