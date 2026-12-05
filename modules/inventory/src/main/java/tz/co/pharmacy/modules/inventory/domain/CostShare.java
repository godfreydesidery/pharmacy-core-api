package tz.co.pharmacy.modules.inventory.domain;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Optional;

/**
 * QA-STOCK-3: a value shared over units with nothing left over and nothing made up. A batch keeps
 * one unit cost in the currency's minor units, so the stock at cost (units × cost) stays a whole
 * amount that the ledger's inventory (1200) can equal. When the value does not divide evenly, the
 * units come at two costs one minor unit apart: {@code majorUnits} at {@code majorCost} and {@code
 * minorUnits} (fewer, possibly none) at {@code minorCost}, so that majorUnits × majorCost +
 * minorUnits × minorCost is exactly the value. 1,500.00 over 7 units is 4 at 214.29 and 3 at
 * 214.28.
 *
 * <p>{@link #belowMinorUnit()} when each unit would be worth less than one minor unit (1,500.00
 * over 300,000 units, 0.005 each): there is no cost to give them but nothing.
 */
public record CostShare(
    BigDecimal majorCost, int majorUnits, BigDecimal minorCost, int minorUnits) {

  /** Shares {@code value} over {@code units} (positive) to {@code scale} decimals. */
  public static CostShare of(BigDecimal value, int units, int scale) {
    if (units <= 0) {
      throw new IllegalArgumentException("units must be positive");
    }
    BigInteger[] split = minor(value, scale).divideAndRemainder(BigInteger.valueOf(units));
    BigDecimal low = new BigDecimal(split[0], scale);
    int over = split[1].intValueExact();
    if (over == 0) {
      return new CostShare(low, units, low, 0);
    }
    BigDecimal high = low.add(BigDecimal.ONE.movePointLeft(scale));
    // The larger share keeps the batch's number; the smaller goes to a second batch.
    return over > units - over
        ? new CostShare(high, over, low, units - over)
        : new CostShare(low, units - over, high, over);
  }

  /**
   * The one cost at which {@code held} units at {@code heldCost} and {@code quantity} more worth
   * {@code value} together are worth exactly what they were, or empty when no cost to {@code scale}
   * decimals is (the average falls between two minor units).
   */
  public static Optional<BigDecimal> average(
      BigDecimal heldCost, long held, BigDecimal value, int quantity, int scale) {
    BigDecimal total = heldCost.multiply(BigDecimal.valueOf(held)).add(value);
    BigInteger[] split =
        minor(total, scale).divideAndRemainder(BigInteger.valueOf(held + (long) quantity));
    return split[1].signum() == 0 ? Optional.of(new BigDecimal(split[0], scale)) : Optional.empty();
  }

  /**
   * The decimals to share {@code value} to: the currency's minor units, or more when the value
   * itself has more (a cost recorded before, kept in the column's 2 decimals), so the value is
   * always a whole number of them.
   */
  public static int scaleFor(BigDecimal value, int currencyScale) {
    return Math.max(currencyScale, Math.min(2, value.stripTrailingZeros().scale()));
  }

  /** Whether all the units come at one cost. */
  public boolean exact() {
    return minorUnits == 0;
  }

  /** Whether some value is shared and yet a unit would cost less than one minor unit. */
  public boolean belowMinorUnit() {
    return minorUnits > 0 && (majorCost.signum() == 0 || minorCost.signum() == 0);
  }

  private static BigInteger minor(BigDecimal value, int scale) {
    // Exact by construction (scaleFor); a value finer than the scale is an error, never rounded.
    return value.movePointRight(scale).toBigIntegerExact();
  }
}
