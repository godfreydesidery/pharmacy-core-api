package tz.co.pharmacy.modules.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CostShareTest {

  private static BigDecimal valueOf(CostShare share) {
    return share
        .majorCost()
        .multiply(BigDecimal.valueOf(share.majorUnits()))
        .add(share.minorCost().multiply(BigDecimal.valueOf(share.minorUnits())));
  }

  @Test
  @DisplayName("a value that divides evenly: every unit at one cost")
  void even() {
    CostShare share = CostShare.of(new BigDecimal("2000.00"), 10, 2);

    assertThat(share.exact()).isTrue();
    assertThat(share.majorCost()).isEqualByComparingTo("200.00");
    assertThat(share.majorUnits()).isEqualTo(10);
    assertThat(share.belowMinorUnit()).isFalse();
  }

  @Test
  @DisplayName("QA-STOCK-3: 1,500 over 7 is 4 at 214.29 and 3 at 214.28, exactly 1,500")
  void unevenSplitsOneCentApart() {
    CostShare share = CostShare.of(new BigDecimal("1500.00"), 7, 2);

    assertThat(share.exact()).isFalse();
    assertThat(share.majorCost()).isEqualByComparingTo("214.29");
    assertThat(share.majorUnits()).isEqualTo(4);
    assertThat(share.minorCost()).isEqualByComparingTo("214.28");
    assertThat(share.minorUnits()).isEqualTo(3);
    assertThat(valueOf(share)).isEqualByComparingTo("1500.00");
  }

  @Test
  @DisplayName("QA-STOCK-3: 1,500 over 100,000 (0.015 each) is half at 0.01, half at 0.02")
  void halfCent() {
    CostShare share = CostShare.of(new BigDecimal("1500.00"), 100_000, 2);

    assertThat(share.belowMinorUnit()).isFalse();
    assertThat(share.majorUnits() + share.minorUnits()).isEqualTo(100_000);
    assertThat(valueOf(share)).isEqualByComparingTo("1500.00");
  }

  @Test
  @DisplayName("QA-STOCK-3: 1,500 over 300,000 and 40,000 over 8,000,000 are below a cent a unit")
  void belowACent() {
    assertThat(CostShare.of(new BigDecimal("1500.00"), 300_000, 2).belowMinorUnit()).isTrue();
    assertThat(CostShare.of(new BigDecimal("40000.00"), 8_000_000, 2).belowMinorUnit()).isTrue();
    // Inputs that cost nothing make units that cost nothing: nothing is shared, nothing is lost.
    assertThat(CostShare.of(BigDecimal.ZERO, 10, 2).belowMinorUnit()).isFalse();
  }

  @Test
  @DisplayName("whatever the figures, the units are worth exactly the value shared")
  void alwaysExact() {
    String[][] cases = {
      {"10000.00", "30"}, {"12345.67", "100"}, {"0.07", "7"}, {"999999.99", "13"}, {"1.00", "3"}
    };
    for (String[] c : cases) {
      BigDecimal value = new BigDecimal(c[0]);
      int units = Integer.parseInt(c[1]);
      CostShare share = CostShare.of(value, units, 2);
      assertThat(valueOf(share)).as(c[0] + " over " + c[1]).isEqualByComparingTo(value);
      assertThat(share.majorUnits()).isGreaterThanOrEqualTo(share.minorUnits());
    }
    // A currency without minor units (UGX): whole shillings.
    CostShare ugx = CostShare.of(new BigDecimal("1000"), 3, 0);
    assertThat(ugx.majorCost()).isEqualByComparingTo("333");
    assertThat(ugx.minorCost()).isEqualByComparingTo("334");
    assertThat(valueOf(ugx)).isEqualByComparingTo("1000");
  }

  @Test
  @DisplayName("an average into a held batch only when it comes to a whole cost")
  void average() {
    // 1 held at 631.98 and 2 more worth 1,263.96: still 631.98.
    assertThat(CostShare.average(new BigDecimal("631.98"), 1, new BigDecimal("1263.96"), 2, 2))
        .contains(new BigDecimal("631.98"));
    // 4 at 500 and 3 worth 1,600: 3,600 / 7 falls between cents.
    assertThat(CostShare.average(new BigDecimal("500.00"), 4, new BigDecimal("1600.00"), 3, 2))
        .isEmpty();
    // 3 at 100 and 1 worth 104: 404 / 4 = 101.
    assertThat(CostShare.average(new BigDecimal("100.00"), 3, new BigDecimal("104.00"), 1, 2))
        .contains(new BigDecimal("101.00"));
  }
}
