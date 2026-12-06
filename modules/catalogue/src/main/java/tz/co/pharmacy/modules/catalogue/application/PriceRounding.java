package tz.co.pharmacy.modules.catalogue.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import tz.co.pharmacy.platform.kernel.Amounts;

/**
 * Prices moved by a percent and rounded: a plan's rule and a promotion ({@link #moved}), a bulk
 * update ({@link #toStep}).
 *
 * <p>QA-PRICE-6: <b>rounding never turns a positive price into 0</b>, and never moves a price the
 * other way than the change asked for. A bulk +10% rounded to the nearest 50 turned a TZS 20 tablet
 * into 0, and the till sold it free. When rounding to the step would give 0 for a positive price,
 * or would end a rise below the price it started from (or a cut above it), the line keeps the
 * unrounded price, to the currency's minor units: 20 + 10% is 22.00, not 0, and not 50 either (a
 * step can be far larger than the price; for a cut it would even raise it). A price that would
 * still round to 0 at the minor units (0.01 TZS - 90%) is the smallest amount, 0.01 TZS or 1 UGX. A
 * price that is 0 before it moves stays 0, and a promotion of 100% gives exactly 0: those are
 * prices a manager set, not rounding.
 */
final class PriceRounding {

  private static final BigDecimal HUNDRED = new BigDecimal("100");

  /** The bulk line kept its unrounded price: rounding to the step would have given 0. */
  static final String NOT_ROUNDED_ZERO = "NOT_ROUNDED_ZERO";

  /**
   * The bulk line kept its unrounded price: rounding to the step would have lowered a rise below
   * the price it started from, or raised a cut above it.
   */
  static final String NOT_ROUNDED_REVERSED = "NOT_ROUNDED_REVERSED";

  private PriceRounding() {}

  /** A bulk update's price and, when it was not rounded to the step, why. */
  record Rounded(BigDecimal price, String note) {}

  /**
   * {@code price} moved by {@code percent} (negative for less), rounded to the pharmacy's minor
   * units (cents, or whole shillings in a UGX pharmacy); never below 0, and never 0 for a positive
   * result.
   */
  static BigDecimal moved(BigDecimal price, BigDecimal percent) {
    BigDecimal exact = price.multiply(HUNDRED.add(percent)).movePointLeft(2);
    return atLeastSmallest(exact, Amounts.money(exact).max(BigDecimal.ZERO));
  }

  /**
   * A bulk update's price: {@code base} moved by {@code percent}, rounded to a multiple of {@code
   * step} with {@code mode} (no step: to the minor units). The unrounded price instead, with its
   * note, when the step would give 0 for a positive price ({@link #NOT_ROUNDED_ZERO}) or would move
   * it against {@code percent} ({@link #NOT_ROUNDED_REVERSED}).
   */
  static Rounded toStep(BigDecimal base, BigDecimal percent, BigDecimal step, RoundingMode mode) {
    BigDecimal exact = base.multiply(BigDecimal.ONE.add(percent.divide(HUNDRED)));
    BigDecimal unrounded = atLeastSmallest(exact, Amounts.money(exact));
    if (step == null || step.signum() <= 0) {
      return new Rounded(unrounded, null);
    }
    BigDecimal stepped = Amounts.money(exact.divide(step, 0, mode).multiply(step));
    if (exact.signum() > 0 && stepped.signum() <= 0) {
      return new Rounded(unrounded, NOT_ROUNDED_ZERO);
    }
    if ((percent.signum() > 0 && stepped.compareTo(base) < 0)
        || (percent.signum() < 0 && stepped.compareTo(base) > 0)) {
      return new Rounded(unrounded, NOT_ROUNDED_REVERSED);
    }
    return new Rounded(stepped, null);
  }

  /** {@code rounded}, or the smallest amount when it is 0 though {@code exact} is positive. */
  private static BigDecimal atLeastSmallest(BigDecimal exact, BigDecimal rounded) {
    if (exact.signum() > 0 && rounded.signum() <= 0) {
      return Amounts.money(BigDecimal.ONE.movePointLeft(Amounts.scale()));
    }
    return rounded;
  }
}
