package tz.co.pharmacy.modules.purchasing.ports.inbound;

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
   * supplier's name, in any case. A null or blank filter is no restriction.
   */
  Page<PurchaseOrderView> list(
      PurchaseOrderStatus status,
      UUID supplierUid,
      boolean awaitingGoods,
      String text,
      PageQuery query);
}
