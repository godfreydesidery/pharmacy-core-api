package tz.co.pharmacy.modules.inventory.persistence;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import tz.co.pharmacy.modules.inventory.domain.Movement;

public interface MovementRepository
    extends JpaRepository<Movement, Long>, JpaSpecificationExecutor<Movement> {

  /**
   * The value at cost of the stock that came back under a return's reference, each movement at the
   * cost the batch had when it was restocked.
   */
  @Query(
      "select coalesce(sum(m.quantityChange * m.unitCost), 0) from Movement m"
          + " where m.type = tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.SALE_RETURN"
          + " and m.reference = :reference and m.unitCost is not null")
  java.math.BigDecimal restockedValue(String reference);

  /** Rows of [all SALE_RETURN movements under the reference, those without a recorded cost]. */
  @Query(
      "select count(m), sum(case when m.unitCost is null then 1 else 0 end) from Movement m"
          + " where m.type = tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.SALE_RETURN"
          + " and m.reference = :reference")
  List<Object[]> restockedCount(String reference);

  /**
   * Whether the branch has traded: made a sale, received goods or taken a transfer in (FRD-11:
   * opening stock after that needs a manager).
   */
  @Query(
      "select count(m) > 0 from Movement m where m.branchUid = :branchUid and m.type in ("
          + "tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.SALE,"
          + " tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.RECEIPT,"
          + " tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.TRANSFER_IN)")
  boolean tradedAt(java.util.UUID branchUid);

  /**
   * The unit costs the product's goods receipts left their batches at, latest first, above zero
   * (QA-STOCK-2: what a write-off of a batch at no cost is valued at for its approval).
   */
  @Query(
      "select m.unitCost from Movement m where m.productUid = :productUid"
          + " and m.type = tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.RECEIPT"
          + " and m.unitCost > 0 order by m.id desc")
  List<java.math.BigDecimal> receiptCosts(
      java.util.UUID productUid, org.springframework.data.domain.Pageable page);

  /**
   * Per product of these: the unit cost its latest goods receipt (above zero) left its batch at, at
   * any branch, as rows of product uid and cost (the below-cost warning of the owner's decision of
   * 6 Dec 2026, round 6). A product without one is left out.
   */
  @Query(
      "select m.productUid, m.unitCost from Movement m where m.id in (select max(r.id) from"
          + " Movement r where r.productUid in :products"
          + " and r.type = tz.co.pharmacy.modules.inventory.ports.inbound.MovementType.RECEIPT"
          + " and r.unitCost > 0 group by r.productUid)")
  List<Object[]> latestReceiptCosts(
      @org.springframework.data.repository.query.Param("products")
          java.util.Collection<java.util.UUID> productUids);
}
