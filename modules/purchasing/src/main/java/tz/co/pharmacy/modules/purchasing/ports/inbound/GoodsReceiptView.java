package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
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
    int noCostQuantity) {}
