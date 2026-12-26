package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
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
    /* Who placed it, by name (their sign-in when it is not known); null on the orders of a list. */
    String createdByName) {

  /** This order, naming who placed it: by their sign-in when {@code name} is null. */
  public PurchaseOrderView placedBy(String name) {
    return new PurchaseOrderView(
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
        name == null ? createdBy : name);
  }

  /** This order, its lines with their products' pack sizes, by product. */
  public PurchaseOrderView packedIn(Map<UUID, String> packSizes) {
    return new PurchaseOrderView(
        uid,
        number,
        branchUid,
        supplierUid,
        supplierName,
        status,
        expectedDate,
        note,
        total,
        lines.stream()
            .map(
                line ->
                    new PurchaseOrderLineView(
                        line.uid(),
                        line.productUid(),
                        line.productName(),
                        line.quantity(),
                        line.receivedQuantity(),
                        line.unitCost(),
                        line.lineTotal(),
                        packSizes.get(line.productUid())))
            .toList(),
        createdAt,
        createdBy,
        currency,
        exchangeRate,
        baseTotal,
        createdByName);
  }
}
