package tz.co.pharmacy.modules.catalogue.persistence;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import tz.co.pharmacy.modules.catalogue.domain.PriceList;
import tz.co.pharmacy.modules.catalogue.domain.PriceListItem;

/**
 * A plan's prices read by product, never the whole plan (PERF-11). The unique index on {@code
 * (price_list_id, product_uid, min_quantity)} serves both queries. Row-level security limits them
 * to the current tenant.
 */
public interface PriceListItemRepository extends JpaRepository<PriceListItem, Long> {

  /** The plan's prices of these products, every quantity break. */
  @Query("select i from PriceListItem i where i.priceList = :list and i.productUid in :products")
  List<PriceListItem> itemsOf(
      @Param("list") PriceList list, @Param("products") Collection<java.util.UUID> products);

  /** One product's prices in every plan. */
  @Query("select i from PriceListItem i where i.productUid = :product")
  List<PriceListItem> itemsOfProduct(@Param("product") java.util.UUID productUid);

  /**
   * Per product of these: its lowest price in any switched-on plan in its dates on {@code day},
   * every quantity break (rows of product uid, price; QA-PRICE-3). A plan whose dates have passed
   * or not started is left out (the owner's decision of 6 Dec 2026), and so is a held one: it
   * prices nothing until it is released, and its release judges its prices again (api#151).
   */
  @Query(
      "select i.productUid, min(i.price) from PriceListItem i where i.priceList.active = true"
          + " and i.priceList.heldAt is null"
          + " and (i.priceList.startCheckOn is null or i.priceList.startCheckOn > :day)"
          + " and (i.priceList.validFrom is null or i.priceList.validFrom <= :day)"
          + " and (i.priceList.validTo is null or i.priceList.validTo >= :day)"
          + " and i.productUid in :products group by i.productUid")
  List<Object[]> lowestActiveOf(
      @Param("products") Collection<java.util.UUID> products,
      @Param("day") java.time.LocalDate day);

  /** Per plan (its id): how many prices it holds and for how many products. */
  @Query(
      "select i.priceList.id, count(i), count(distinct i.productUid) from PriceListItem i"
          + " group by i.priceList.id")
  List<Object[]> counts();
}
