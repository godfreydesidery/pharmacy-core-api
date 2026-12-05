package tz.co.pharmacy.modules.inventory.persistence;

import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import tz.co.pharmacy.modules.inventory.domain.Batch;
import tz.co.pharmacy.modules.inventory.domain.StockLevel;

public interface StockLevelRepository extends JpaRepository<StockLevel, Long> {

  /**
   * The branch's sellable stock of a product, locked for the rest of the transaction, earliest
   * expiry first (FEFO), or first in, first out for batches without expiry: two tills selling the
   * last units wait for each other instead of both taking them. A batch is not sellable on its
   * expiry date ({@link Batch#expiredOn}).
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select s from StockLevel s join fetch s.batch b"
          + " where s.branchUid = :branchUid and s.productUid = :productUid"
          + " and s.quantity > 0 and (b.expiryDate is null or b.expiryDate > :today)"
          + " and b.quarantined = false"
          + " order by b.expiryDate asc nulls last, b.id")
  List<StockLevel> lockSellable(UUID branchUid, UUID productUid, LocalDate today);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from StockLevel s where s.branchUid = :branchUid and s.batch = :batch")
  Optional<StockLevel> lockAt(UUID branchUid, Batch batch);

  @Query(
      "select coalesce(sum(s.quantity), 0) from StockLevel s"
          + " where s.branchUid = :branchUid and s.productUid = :productUid")
  long quantityAt(UUID branchUid, UUID productUid);

  /** Every batch on hand at the branch, for a count sheet. */
  @Query(
      "select s from StockLevel s join fetch s.batch b where s.branchUid = :branchUid"
          + " and s.quantity > 0 order by s.productUid, b.batchNumber")
  List<StockLevel> allOnHand(UUID branchUid);

  /** Every batch's level at the branch, empty ones included: rows of [batchUid, quantity]. */
  @Query("select b.uid, s.quantity from StockLevel s join s.batch b where s.branchUid = :branchUid")
  List<Object[]> quantitiesByBatch(UUID branchUid);

  /** The branches holding some of the batch. */
  @Query("select distinct s.branchUid from StockLevel s where s.batch = :batch and s.quantity > 0")
  List<UUID> branchesHolding(Batch batch);

  /**
   * Rows of [value, units] of the product's stock held at a cost above zero, at every branch
   * (QA-STOCK-2: its average cost).
   */
  @Query(
      "select coalesce(sum(s.quantity * b.unitCost), 0), coalesce(sum(s.quantity), 0)"
          + " from StockLevel s join s.batch b where b.productUid = :productUid"
          + " and s.quantity > 0 and b.unitCost > 0")
  List<Object[]> heldAtCost(UUID productUid);

  /** The batch's quantity at every branch of the tenant. */
  @Query("select coalesce(sum(s.quantity), 0) from StockLevel s where s.batch = :batch")
  long quantityOfBatch(Batch batch);

  /** The product's quantity at every branch of the tenant, expired batches included. */
  @Query("select coalesce(sum(s.quantity), 0) from StockLevel s where s.productUid = :productUid")
  long quantityEverywhere(UUID productUid);

  @Query(
      "select s from StockLevel s join fetch s.batch b"
          + " where s.branchUid = :branchUid and s.productUid = :productUid and s.quantity > 0"
          + " order by b.expiryDate asc nulls last, b.id")
  List<StockLevel> inStock(UUID branchUid, UUID productUid);

  /** Each product's unexpired quantity at the branch: rows of [productUid, quantity]. */
  @Query(
      "select s.productUid, sum(s.quantity) from StockLevel s join s.batch b"
          + " where s.branchUid = :branchUid and s.productUid in :productUids"
          + " and (b.expiryDate is null or b.expiryDate > :today) and b.quarantined = false"
          + " group by s.productUid")
  List<Object[]> sellableQuantities(UUID branchUid, Collection<UUID> productUids, LocalDate today);

  /** Each product's quantity at the branch held in quarantined (recalled) batches. */
  @Query(
      "select s.productUid, sum(s.quantity) from StockLevel s join s.batch b"
          + " where s.branchUid = :branchUid and s.productUid in :productUids and s.quantity > 0"
          + " and b.quarantined = true group by s.productUid")
  List<Object[]> quarantinedQuantities(UUID branchUid, Collection<UUID> productUids);

  /** The product's stock at the branch in quarantined batches, batch by batch. */
  @Query(
      "select s from StockLevel s join fetch s.batch b where s.branchUid = :branchUid"
          + " and s.productUid = :productUid and s.quantity > 0 and b.quarantined = true"
          + " order by b.batchNumber")
  List<StockLevel> quarantinedAt(UUID branchUid, UUID productUid);

  /** The product's stock at the branch in expired batches (expiry on or before {@code today}). */
  @Query(
      "select s from StockLevel s join fetch s.batch b where s.branchUid = :branchUid"
          + " and s.productUid = :productUid and s.quantity > 0 and b.quarantined = false"
          + " and b.expiryDate <= :today order by b.expiryDate, b.batchNumber")
  List<StockLevel> expiredAt(UUID branchUid, UUID productUid, LocalDate today);

  /** The batch's quantity at the branch, read without a lock (a check before the write). */
  @Query(
      "select coalesce(sum(s.quantity), 0) from StockLevel s"
          + " where s.branchUid = :branchUid and s.batch = :batch")
  long quantityOfBatchAt(UUID branchUid, Batch batch);
}
