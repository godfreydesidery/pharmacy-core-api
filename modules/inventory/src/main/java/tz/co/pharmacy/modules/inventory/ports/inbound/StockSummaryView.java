package tz.co.pharmacy.modules.inventory.ports.inbound;

import java.math.BigDecimal;

/**
 * The stock of the branches asked for. {@code noCostBatches} and {@code noCostQuantity} count the
 * batches held at cost 0 (bonus or free lines, owner's decision of 6 Dec 2026) and their units:
 * stock that {@code costValue} counts as worth nothing.
 */
public record StockSummaryView(
    long products,
    long inStock,
    long lowStock,
    long outOfStock,
    long expiringSoon,
    long expired,
    BigDecimal costValue,
    BigDecimal retailValue,
    long noCostBatches,
    long noCostQuantity) {}
