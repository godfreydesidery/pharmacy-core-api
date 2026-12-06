package tz.co.pharmacy.modules.inventory.ports.inbound;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/** Reads of stock. {@code branchUids} null means every branch of the tenant. */
public interface StockQueries {

  /** The current branch's stock by product name (offset paging). */
  Page<StockItemView> stock(StockFilter filter, PageQuery query);

  StockSummaryView summary(Set<UUID> branchUids, int expiryAlertDays);

  /**
   * Stock on hand at cost (FEFO batch cost) in every branch, by branch and expiry date: what the
   * monthly expiry write-down measures (STD-3). {@code expiryDate} null for stock without one.
   */
  record ExpiryExposure(
      UUID branchUid, java.time.LocalDate expiryDate, java.math.BigDecimal cost) {}

  List<ExpiryExposure> stockByExpiry();

  /** The current branch's batches of a product in stock, earliest expiry first. */
  List<BatchView> batches(UUID productUid);

  /** Batches in stock expiring within {@code withinDays}, expired ones included, earliest first. */
  Page<ExpiringBatchView> expiring(Set<UUID> branchUids, int withinDays, PageQuery query);

  /** The current branch's stock ledger, newest first. */
  Page<MovementView> movements(UUID productUid, MovementType type, PageQuery query);

  /** Sellable (unexpired) quantity on hand at the current branch, 0 for a product with none. */
  Map<UUID, Integer> onHand(Collection<UUID> productUids);

  /** Units at the current branch held in quarantined (recalled) batches, per product. */
  Map<UUID, Integer> quarantined(Collection<UUID> productUids);

  /** Units of the product the tenant holds: at any branch (expired too) or in transit. */
  long unitsHeld(UUID productUid);

  /**
   * Per product of these: the unit cost its latest goods receipt left its batch at, above 0, at any
   * branch. A product never received (opening stock only), or received only at no cost, is left
   * out.
   */
  Map<UUID, java.math.BigDecimal> latestReceiptCosts(Collection<UUID> productUids);

  /** The current branch's units of a SERIAL product, by serial number; status null for all. */
  List<SerialUnitView> serials(UUID productUid, SerialStatus status);

  /** Transfers of the current branch: OUTGOING, INCOMING or, with null, both; newest first. */
  Page<TransferView> transfers(String direction, PageQuery query);

  /**
   * Transfers of the current branch (OUTGOING, INCOMING or both) still in transit more than {@code
   * days} days after dispatch, newest first (FRD-15); 422 invalid_days outside 1 to 365.
   */
  Page<TransferView> overdueTransfers(String direction, int days, PageQuery query);

  /**
   * The value at cost of what a return put back on the shelf (its SALE_RETURN movements under
   * {@code reference}), each unit at the cost its batch had when restocked: compared with the cost
   * the return was booked at, it gives the difference the books post (MON-9). Null when nothing was
   * restocked under it, or the movements are from before their cost was recorded.
   */
  java.math.BigDecimal restockedValue(String reference);
}
