package tz.co.pharmacy.modules.catalogue.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import tz.co.pharmacy.modules.catalogue.domain.PriceChange;

public interface PriceChangeRepository extends JpaRepository<PriceChange, Long> {

  List<PriceChange> findTop200ByProductUidOrderByCreatedAtDescIdDesc(UUID productUid);

  /**
   * #137: the highest Normal Sale prices the product had since {@code since}, from its price
   * history: one row of the highest new price and the highest old price of its Normal changes since
   * then (the old price stood until its change, so it counts too). Nulls when it has none.
   */
  @Query(
      "select max(c.newPrice), max(c.oldPrice) from PriceChange c where c.productUid = :product"
          + " and c.priceListUid is null and c.createdAt >= :since")
  List<Object[]> highestNormalRows(
      @Param("product") UUID productUid, @Param("since") Instant since);

  /**
   * api#150: {@link #highestNormalRows} for several products at once: rows of product uid, the
   * highest new price and the highest old price of its Normal changes since {@code since}. A
   * product without one is left out.
   */
  @Query(
      "select c.productUid, max(c.newPrice), max(c.oldPrice) from PriceChange c"
          + " where c.productUid in :products and c.priceListUid is null and c.createdAt >= :since"
          + " group by c.productUid")
  List<Object[]> highestNormalRowsOf(
      @Param("products") java.util.Collection<UUID> productUids, @Param("since") Instant since);

  /** {@link #highestNormalRows} as a list of prices (nulls left out). */
  default List<BigDecimal> highestNormal(UUID productUid, Instant since) {
    List<BigDecimal> out = new java.util.ArrayList<>();
    for (Object[] row : highestNormalRows(productUid, since)) {
      for (Object value : row) {
        if (value instanceof BigDecimal price) {
          out.add(price);
        }
      }
    }
    return out;
  }
}
