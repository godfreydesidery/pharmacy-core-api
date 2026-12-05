package tz.co.pharmacy.platform.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** QA-API-3: a value the database cannot store is refused at validation, never at the insert. */
class ChecksTest {

  @Test
  @DisplayName("a NUL character anywhere in a text is refused with invalid_<field>")
  void nulIsRefused() {
    for (String value : new String[] {"SEED A\u0000B", "Asha\u0000", "\u0000"}) {
      assertThatThrownBy(() -> Checks.text(value, "name", 120))
          .isInstanceOfSatisfying(
              Refusal.class,
              refusal -> {
                assertThat(refusal.reason()).isEqualTo("invalid_name");
                assertThat(refusal.field()).isEqualTo("name");
                assertThat(refusal.kind()).isEqualTo(RefusalKind.INVALID);
              });
    }
    assertThatThrownBy(() -> Checks.optionalText("a\u0000b", "holderName", 120))
        .isInstanceOfSatisfying(
            Refusal.class,
            refusal -> assertThat(refusal.reason()).isEqualTo("invalid_holder_name"));
    assertThat(Checks.text("  Asha  ", "name", 120)).isEqualTo("Asha");
    assertThat(Checks.optionalText("  ", "name", 120)).isNull();
  }

  @Test
  @DisplayName(
      "an amount with more decimals than the base currency allows is invalid_amount_precision")
  void moreDecimalsThanTheCurrencyIsRefused() {
    assertThatThrownBy(() -> Amounts.requireMinorUnits(new BigDecimal("0.001"), "value"))
        .isInstanceOfSatisfying(
            Refusal.class,
            refusal -> {
              assertThat(refusal.reason()).isEqualTo("invalid_amount_precision");
              assertThat(refusal.field()).isEqualTo("value");
              assertThat(refusal.kind()).isEqualTo(RefusalKind.INVALID);
            });
    assertThat(Amounts.requireMinorUnits(new BigDecimal("10.500"), "value"))
        .isEqualByComparingTo("10.5");
    assertThat(Amounts.requireMinorUnits(new BigDecimal("1E+3"), "value"))
        .isEqualByComparingTo("1000");
    assertThat(Amounts.requireMinorUnits(null, "value")).isNull();

    IntSupplier wholeUnits = () -> 0;
    Amounts.useScaleSource(wholeUnits);
    try {
      assertThatThrownBy(() -> Amounts.requireMinorUnits(new BigDecimal("1500.5"), "value"))
          .isInstanceOf(Refusal.class);
      assertThat(Amounts.requireMinorUnits(new BigDecimal("1500.00"), "value"))
          .isEqualByComparingTo("1500");
    } finally {
      Amounts.releaseScaleSource(wholeUnits);
    }
  }
}
