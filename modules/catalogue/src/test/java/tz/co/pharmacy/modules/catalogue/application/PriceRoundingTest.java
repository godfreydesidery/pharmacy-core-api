package tz.co.pharmacy.modules.catalogue.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** QA-PRICE-6 (api#136): rounding never turns a positive price into 0, nor against the change. */
class PriceRoundingTest {

  private static final BigDecimal FIFTY = new BigDecimal("50");

  @Test
  @DisplayName("bulk: 20 + 10% to the nearest 50 keeps 22.00, not 0 (the issue's tablet)")
  void riseThatWouldRoundToZero() {
    PriceRounding.Rounded rounded = step("20", "10", FIFTY, RoundingMode.HALF_UP);
    assertThat(rounded.price()).isEqualByComparingTo("22.00");
    assertThat(rounded.note()).isEqualTo(PriceRounding.NOT_ROUNDED_ZERO);
    // Up and down too: never 0, never past the step for a small price.
    assertThat(step("20", "10", FIFTY, RoundingMode.FLOOR).price()).isEqualByComparingTo("22.00");
    assertThat(step("20", "10", FIFTY, RoundingMode.CEILING).price()).isEqualByComparingTo("50");
  }

  @Test
  @DisplayName("bulk: a small cut rounded down keeps the unrounded price, not 0 and not the step")
  void cutThatWouldRoundToZero() {
    PriceRounding.Rounded rounded = step("20", "-10", FIFTY, RoundingMode.FLOOR);
    assertThat(rounded.price()).isEqualByComparingTo("18.00");
    assertThat(rounded.note()).isEqualTo(PriceRounding.NOT_ROUNDED_ZERO);
    // A plan at Normal - 90% (20 -> 2), to the nearest 50.
    assertThat(step("20", "-90", FIFTY, RoundingMode.HALF_UP).price()).isEqualByComparingTo("2.00");
  }

  @Test
  @DisplayName("bulk: rounding never ends a rise below its start, nor a cut above it")
  void neverAgainstTheChange() {
    PriceRounding.Rounded rise = step("120", "1", FIFTY, RoundingMode.HALF_UP);
    assertThat(rise.price()).isEqualByComparingTo("121.20");
    assertThat(rise.note()).isEqualTo(PriceRounding.NOT_ROUNDED_REVERSED);
    PriceRounding.Rounded cut = step("130", "-1", FIFTY, RoundingMode.CEILING);
    assertThat(cut.price()).isEqualByComparingTo("128.70");
    assertThat(cut.note()).isEqualTo(PriceRounding.NOT_ROUNDED_REVERSED);
  }

  @Test
  @DisplayName("bulk: ordinary prices round to the step as before; no step rounds to the cent")
  void ordinaryRounding() {
    assertThat(step("1000", "-12", FIFTY, RoundingMode.HALF_UP))
        .isEqualTo(new PriceRounding.Rounded(new BigDecimal("900.00"), null));
    assertThat(step("500", "5", FIFTY, RoundingMode.CEILING).price()).isEqualByComparingTo("550");
    assertThat(step("1000", "5", FIFTY, RoundingMode.CEILING).price()).isEqualByComparingTo("1050");
    // A rise that rounds back to where it started is no change, not a reversal.
    assertThat(step("200", "5", FIFTY, RoundingMode.HALF_UP))
        .isEqualTo(new PriceRounding.Rounded(new BigDecimal("200.00"), null));
    assertThat(step("60000", "50", BigDecimal.ZERO, RoundingMode.HALF_UP).price())
        .isEqualByComparingTo("90000.00");
    // A price that would round to 0 even at the cent is the smallest amount.
    assertThat(step("0.01", "-90", BigDecimal.ZERO, RoundingMode.HALF_UP).price())
        .isEqualByComparingTo("0.01");
  }

  @Test
  @DisplayName("bulk: a price of 0 stays 0 (a manager's price, not rounding)")
  void zeroStaysZero() {
    PriceRounding.Rounded rounded = step("0", "10", FIFTY, RoundingMode.HALF_UP);
    assertThat(rounded.price()).isEqualByComparingTo("0");
    assertThat(rounded.note()).isNull();
  }

  @Test
  @DisplayName("plan rule and promotion: a positive result is at least 0.01; 0 and 100% off stay 0")
  void rulesNeverRoundToZero() {
    assertThat(PriceRounding.moved(new BigDecimal("20"), new BigDecimal("-99.99")))
        .isEqualByComparingTo("0.01");
    assertThat(PriceRounding.moved(new BigDecimal("20"), new BigDecimal("-10")))
        .isEqualByComparingTo("18.00");
    assertThat(PriceRounding.moved(new BigDecimal("20"), new BigDecimal("-100")))
        .isEqualByComparingTo("0");
    assertThat(PriceRounding.moved(BigDecimal.ZERO, new BigDecimal("-10")))
        .isEqualByComparingTo("0");
  }

  private static PriceRounding.Rounded step(
      String base, String percent, BigDecimal step, RoundingMode mode) {
    return PriceRounding.toStep(new BigDecimal(base), new BigDecimal(percent), step, mode);
  }
}
