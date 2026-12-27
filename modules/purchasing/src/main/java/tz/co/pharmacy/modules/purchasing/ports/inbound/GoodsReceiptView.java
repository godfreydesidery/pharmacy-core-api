package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A goods receipt. {@code total} is what the supplier is owed: the lines plus {@code vatTotal}, the
 * invoice's input VAT (STD-2); {@code baseTotal} and {@code baseVatTotal} are both in the base
 * currency. {@code noCostLines} and {@code noCostQuantity} count its lines at cost 0 and their
 * units (owner's decision of 6 Dec 2026: allowed, and flagged).
 */
public record GoodsReceiptView(
    UUID uid,
    String number,
    UUID branchUid,
    UUID purchaseOrderUid,
    String purchaseOrderNumber,
    UUID supplierUid,
    String supplierName,
    String supplierInvoiceNumber,
    String note,
    BigDecimal total,
    List<ReceiptLineView> lines,
    Instant createdAt,
    String createdBy,
    String currency,
    BigDecimal exchangeRate,
    BigDecimal baseTotal,
    BigDecimal vatTotal,
    BigDecimal baseVatTotal,
    int noCostLines,
    int noCostQuantity,
    /* Who received the goods, by name (their sign-in when it is not known); null on a list. */
    String createdByName) {

  /** This receipt, naming who received the goods: by their sign-in when {@code name} is null. */
  public GoodsReceiptView receivedBy(String name) {
    return new GoodsReceiptView(
        uid,
        number,
        branchUid,
        purchaseOrderUid,
        purchaseOrderNumber,
        supplierUid,
        supplierName,
        supplierInvoiceNumber,
        note,
        total,
        lines,
        createdAt,
        createdBy,
        currency,
        exchangeRate,
        baseTotal,
        vatTotal,
        baseVatTotal,
        noCostLines,
        noCostQuantity,
        name == null ? createdBy : name);
  }

  /** This receipt, its lines with the quantity its order asked for, by product. */
  public GoodsReceiptView ordered(Map<UUID, Integer> ordered) {
    return new GoodsReceiptView(
        uid,
        number,
        branchUid,
        purchaseOrderUid,
        purchaseOrderNumber,
        supplierUid,
        supplierName,
        supplierInvoiceNumber,
        note,
        total,
        lines.stream()
            .map(
                line ->
                    new ReceiptLineView(
                        line.productUid(),
                        line.productName(),
                        line.batchNumber(),
                        line.expiryDate(),
                        line.quantity(),
                        line.unitCost(),
                        line.lineTotal(),
                        line.baseUnitCost(),
                        line.baseValue(),
                        line.serialNumbers(),
                        line.noCost(),
                        ordered.get(line.productUid())))
            .toList(),
        createdAt,
        createdBy,
        currency,
        exchangeRate,
        baseTotal,
        vatTotal,
        baseVatTotal,
        noCostLines,
        noCostQuantity,
        createdByName);
  }
}
