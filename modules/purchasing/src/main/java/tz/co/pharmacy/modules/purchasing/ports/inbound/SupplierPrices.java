package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/**
 * The price list of each supplier of the current pharmacy, in the base currency. Only a person
 * changes it: receiving goods at another cost leaves it as it is.
 */
public interface SupplierPrices {

  /**
   * The supplier's prices, latest added first: those whose product name contains {@code text} (null
   * for any), of these products only when {@code productUids} is not null.
   */
  Page<SupplierPriceView> list(
      UUID supplierUid, String text, Collection<UUID> productUids, PageQuery query);

  /**
   * Sets what the product costs from the supplier, for the first time or again. 422
   * supplier_not_found, product_not_found, invalid_unitCost.
   */
  SupplierPriceView set(UUID supplierUid, UUID productUid, BigDecimal unitCost);

  /** Takes the product off the supplier's list; nothing happens when it is not on it. */
  void remove(UUID supplierUid, UUID productUid);
}
