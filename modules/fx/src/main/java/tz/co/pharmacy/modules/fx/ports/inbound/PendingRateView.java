package tz.co.pharmacy.modules.fx.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A provider rate the automatic refresh held (owner's decision of 6 Dec 2026): units of {@code
 * quote} per 1 {@code base}, {@code changePercent} (always positive, 2 decimals) away from {@code
 * previousRate}, the rate in use when it arrived ({@code arrivedAt}, on {@code arrivedOn}). {@code
 * status} is PENDING until a manager accepts (ACCEPTED) or rejects (REJECTED) it, or a later
 * refresh clears it (CLEARED: back within the limit) or replaces it (REPLACED); {@code decidedAt}
 * and {@code decidedBy} say when and by whom (a service for CLEARED and REPLACED).
 */
public record PendingRateView(
    UUID uid,
    String base,
    String quote,
    BigDecimal rate,
    BigDecimal previousRate,
    BigDecimal changePercent,
    BigDecimal maxChangePercent,
    String source,
    LocalDate arrivedOn,
    Instant arrivedAt,
    String status,
    Instant decidedAt,
    String decidedBy) {}
