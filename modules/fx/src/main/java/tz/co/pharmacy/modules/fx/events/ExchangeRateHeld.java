package tz.co.pharmacy.modules.fx.events;

import java.math.BigDecimal;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.DomainEvent;
import tz.co.pharmacy.platform.kernel.EventMetadata;

/**
 * "fx.rate_held": the automatic refresh brought a rate more than the allowed change from the rate
 * in use, so it was held, not used, until a manager accepts it (owner's decision of 6 Dec 2026).
 * Units of {@code quote} per 1 {@code base}; {@code previousRate} is the rate still in use.
 */
public record ExchangeRateHeld(
    EventMetadata metadata,
    UUID pendingUid,
    String base,
    String quote,
    BigDecimal previousRate,
    BigDecimal rate,
    BigDecimal changePercent)
    implements DomainEvent {}
