package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/** Purchase orders of the current branch. */
public interface PurchaseOrderService {

  /** Number PO-&lt;branchCode&gt;-000001; status ORDERED. */
  PurchaseOrderView create(CreatePurchaseOrderCommand command);

  /** 422 not_cancellable unless ORDERED. */
  PurchaseOrderView cancel(UUID uid, String reason);

  Optional<PurchaseOrderView> find(UUID uid);

  /**
   * Newest first. {@code awaitingGoods} true keeps only the orders goods can still be received
   * against (ORDERED or PARTIALLY_RECEIVED); {@code text} is part of the order's number or of the
   * supplier's name, in any case. {@code recent} true is the everyday list: without the cancelled
   * orders, and without those received in full whose last goods came in over 12 hours ago (all of
   * them stay in the history). {@code from} and {@code to} are the days the orders were made, both
   * whole, in the pharmacy's time zone; 422 invalid_period. A null or blank filter is no
   * restriction.
   */
  Page<PurchaseOrderView> list(
      PurchaseOrderStatus status,
      UUID supplierUid,
      boolean awaitingGoods,
      String text,
      boolean recent,
      LocalDate from,
      LocalDate to,
      PageQuery query);
}
