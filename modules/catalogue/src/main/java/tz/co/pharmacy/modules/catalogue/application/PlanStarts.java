package tz.co.pharmacy.modules.catalogue.application;

import java.time.LocalDate;
import java.util.UUID;
import tz.co.pharmacy.modules.catalogue.persistence.PriceListRepository;

/**
 * A plan's start and hold, as a save and the till see them (the owner's decision of 6 Dec 2026;
 * {@link PlanHoldsImpl}).
 */
final class PlanStarts {

  private PlanStarts() {}

  /**
   * The start date a save leaves to check: the plan's {@code validFrom} when it is switched on and
   * starts after {@code today}, so its prices were not judged now ({@code priced} false); else
   * none.
   */
  static LocalDate toCheck(boolean priced, boolean active, LocalDate validFrom, LocalDate today) {
    return !priced && active && validFrom != null && today.isBefore(validFrom) ? validFrom : null;
  }

  /**
   * Whether the plan {@code planUid} is held on {@code day}, or its start is due and not yet
   * checked (QA-PRICE-11, api#155): either way it prices nothing (null, or no such plan: not held).
   */
  static boolean held(PriceListRepository lists, UUID planUid, LocalDate day) {
    return planUid != null
        && lists
            .planByUid(planUid)
            .map(l -> l.isHeld() || (l.validOn(day) && !l.pricesOn(day)))
            .orElse(false);
  }
}
