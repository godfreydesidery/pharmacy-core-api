package tz.co.pharmacy.modules.catalogue.ports.outbound;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Whether stock of a product exists anywhere, and what it last cost (inventory). */
public interface ProductStock {

  /** Units the tenant holds at any branch, expired ones and those in transit included. */
  long unitsHeld(UUID productUid);

  /**
   * Per product of these: the unit cost its latest goods receipt left its batch at, above 0, at any
   * branch (the owner's decision of 6 Dec 2026, round 6: what the below-cost warning compares a
   * price with). A product never received, or received only at no cost, is left out.
   */
  default Map<UUID, BigDecimal> latestReceivedCosts(Collection<UUID> productUids) {
    return Map.of();
  }
}
