package tz.co.pharmacy.modules.inventory.ports.outbound;

import java.util.Optional;
import java.util.UUID;
import tz.co.pharmacy.modules.inventory.ports.inbound.ProductSnapshot;

/** The catalogue's facts about a product, read when inventory has no snapshot of it yet. */
public interface ProductCatalogue {

  Optional<ProductSnapshot> product(UUID productUid);

  /**
   * The product's dispensing class now: {@code OTC}, {@code PRESCRIPTION} or {@code CONTROLLED}
   * (null for an unknown product). Read live, never from the snapshot, so a write-off or repack
   * follows the class the catalogue holds at that moment.
   */
  String schedule(UUID productUid);

  /**
   * #137: the highest Normal selling price the product had within {@code within} up to now (its
   * price now and its price history), or null when unknown. Read live.
   */
  default java.math.BigDecimal highestNormalPrice(UUID productUid, java.time.Duration within) {
    return null;
  }
}
