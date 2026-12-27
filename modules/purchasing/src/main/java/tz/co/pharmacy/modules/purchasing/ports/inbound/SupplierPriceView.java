package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A line of a supplier's price list: {@code unitCost} is what one unit of the product costs from
 * them, in the base currency. {@code updatedAt} and {@code updatedBy} are its latest change.
 */
public record SupplierPriceView(
    UUID uid,
    UUID supplierUid,
    UUID productUid,
    String productName,
    /* The product's code and pack size now; null when the product could not be read. */
    String sku,
    String packSize,
    BigDecimal unitCost,
    Instant updatedAt,
    String updatedBy) {

  /** This price with its product as the catalogue has it now. */
  public SupplierPriceView of(String name, String sku, String packSize) {
    return new SupplierPriceView(
        uid, supplierUid, productUid, name, sku, packSize, unitCost, updatedAt, updatedBy);
  }
}
