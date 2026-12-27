package tz.co.pharmacy.modules.purchasing.ports.inbound;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A line of a goods receipt. {@code noCost} is true for a line at cost 0 (a bonus or free line,
 * allowed by the owner's decision of 6 Dec 2026): its units come into stock worth nothing.
 */
public record ReceiptLineView(
    UUID productUid,
    String productName,
    String batchNumber,
    LocalDate expiryDate,
    int quantity,
    BigDecimal unitCost,
    BigDecimal lineTotal,
    /* {@code unitCost} in the base currency at the receipt's rate: what the stock costs. */
    BigDecimal baseUnitCost,
    /* {@code lineTotal} in the base currency, converted once: the value the stock comes in at. */
    BigDecimal baseValue,
    List<String> serialNumbers,
    boolean noCost,
    /* What the receipt's order asked for of the product; null without one and on a list. */
    Integer orderedQuantity) {}
