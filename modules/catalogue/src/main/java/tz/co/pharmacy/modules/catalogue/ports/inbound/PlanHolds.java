package tz.co.pharmacy.modules.catalogue.ports.inbound;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A pricing plan re-checked on its start date (the owner's decision of 6 Dec 2026). A plan saved to
 * start later is not judged against Normal Sale when it is saved; on its first day it is judged
 * against the Normal prices of that day, and when it holds prices that need a manager's DEEP_PRICE
 * approval (more than the pharmacy's maximum discount below Normal, or 0, or a rule that deep) it
 * is <b>held</b>: it prices no sale (sales take the prices they would get without it) until a
 * manager releases it ({@link #release}), or a save of the plan passes the deep-price check.
 */
public interface PlanHolds {

  /**
   * In the current pharmacy, on its own day: judges the plans whose start has come and was not
   * judged yet, and holds those that need a manager. Returns the plans it held now.
   */
  List<HeldPlan> checkStartingPlans();

  /**
   * Releases a held plan. Its deep prices, judged against Normal Sale now, need the DEEP_PRICE
   * approval a save of the plan would ask for (403 approval_required, with the same reference:
   * {@code <plan>: <name> (<code>)[ (<min>+)]: <price>, <percent>%[ and N more] #<digest>}), given
   * by a manager who works at every branch (403 all_branches_required otherwise, api#149). A plan
   * that is not held: 409 price_plan_not_held. Needs a person who works at every branch.
   */
  PricingService.PriceListView release(UUID planUid);

  /**
   * A plan held on its start: {@code prices} how many of its prices need a manager, {@code
   * deepestPercent} the deepest (below Normal), {@code reason} as a manager reads it.
   */
  record HeldPlan(
      UUID uid,
      String name,
      LocalDate validFrom,
      int prices,
      BigDecimal deepestPercent,
      String reason) {}
}
