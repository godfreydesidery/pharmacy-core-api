package tz.co.pharmacy.modules.inventory.events;

import java.math.BigDecimal;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.DomainEvent;
import tz.co.pharmacy.platform.kernel.EventMetadata;

/**
 * "stock.opening_recorded": opening stock came into a batch at the current branch (one line, or a
 * row of an import), worth {@code value} at the batch's cost ({@code quantity} × {@code unitCost},
 * in the base currency, never zero). The books post it (FRD-11, owner's decision of 6 Dec 2026): Dr
 * 1200 inventory / Cr 3050 opening balance equity, so the ledger's inventory keeps matching the
 * stock at cost. {@code movementUid} is the movement that brought the stock in, and the posting's
 * source.
 */
public record OpeningStockRecorded(
    EventMetadata metadata,
    UUID productUid,
    String productName,
    UUID batchUid,
    String batchNumber,
    int quantity,
    BigDecimal unitCost,
    BigDecimal value,
    UUID movementUid)
    implements DomainEvent {}
