package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record PurchaseOrderView(
    UUID uid,
    String number,
    UUID branchUid,
    UUID supplierUid,
    String supplierName,
    PurchaseOrderStatus status,
    LocalDate expectedDate,
    String note,
    BigDecimal total,
    List<PurchaseOrderLineView> lines,
    Instant createdAt,
    String createdBy,
    String currency,
    BigDecimal exchangeRate,
    BigDecimal baseTotal,
    /* Who placed it, by name; their sign-in (createdBy) until a caller that knows names gives it. */
    String createdByName) {

  /** This order, naming who placed it; unchanged when the name is not known. */
  public PurchaseOrderView placedBy(String name) {
    return name == null
        ? this
        : new PurchaseOrderView(
            uid,
            number,
            branchUid,
            supplierUid,
            supplierName,
            status,
            expectedDate,
            note,
            total,
            lines,
            createdAt,
            createdBy,
            currency,
            exchangeRate,
            baseTotal,
            name);
  }
}
