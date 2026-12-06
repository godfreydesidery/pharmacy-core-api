package tz.co.pharmacy.modules.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The owner's decision of 6 Dec 2026: stock received into a batch already held takes the weighted
 * average only when it comes to a whole cent; otherwise nothing is rounded (the receipt is refused)
 * and so no gain or loss is ever posted from a receipt.
 */
class BatchCostTest {

  static Batch batchAt(String cost) {
    return new Batch(UUID.randomUUID(), "LOT-1", LocalDate.of(2028, 1, 15), new BigDecimal(cost));
  }

  static BigDecimal money(String value) {
    return new BigDecimal(value);
  }

  @Test
  @DisplayName("more of a batch at another cost: the exact weighted average")
  void averages() {
    Batch batch = batchAt("300.00");

    // (10 × 300 + 10 × 310) / 20 = 305.00
    assertThat(batch.averagedWith(10, 10, money("3100"), 2)).contains(money("305.00"));
    // 40 at 150 and 10 at 151: 7,510 / 50 = 150.20
    assertThat(batchAt("150.00").averagedWith(40, 10, money("1510"), 2)).contains(money("150.20"));
  }

  @Test
  @DisplayName("an average between cents is not rounded: there is none")
  void noAverageBetweenCents() {
    Batch batch = batchAt("100.00");

    // (3 × 100 + 4 × 101) / 7 = 100.5714…
    assertThat(batch.averagedWith(3, 4, money("404"), 2)).isEmpty();
    // QA-STOCK-3's case: 40 at 150.25 and 10 worth 1,505.10 average to 150.2220.
    assertThat(batchAt("150.25").averagedWith(40, 10, money("1505.10"), 2)).isEmpty();
    // Nothing changed.
    assertThat(batch.getUnitCost()).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("the same cost always averages exactly, however many are held")
  void sameCost() {
    Batch same = batchAt("250.00");
    assertThat(same.averagedWith(40, 5, money("1250"), 2)).contains(money("250.00"));
    assertThat(batchAt("0.35").averagedWith(1_000_000, 7, money("2.45"), 2))
        .contains(money("0.35"));
    // A cost-0 bonus line into a batch held at cost 0.
    assertThat(batchAt("0").averagedWith(12, 6, money("0"), 2)).contains(money("0.00"));
  }

  @Test
  @DisplayName("when it averages, the stock's value moves by exactly what came in")
  void valueIsConserved() {
    String[][] cases = {
      {"350.00", "19", "101", "36670.00"},
      {"1200", "31", "67", "85104"},
      {"0.36", "1000", "8", "12.96"}
    };
    for (String[] c : cases) {
      Batch batch = batchAt(c[0]);
      long held = Long.parseLong(c[1]);
      int quantity = Integer.parseInt(c[2]);
      BigDecimal value = money(c[3]);
      BigDecimal before = batch.getUnitCost().multiply(BigDecimal.valueOf(held));

      Optional<BigDecimal> averaged = batch.averagedWith(held, quantity, value, 2);

      assertThat(averaged).as(c[0]).isPresent();
      batch.costAt(averaged.get());
      BigDecimal after = batch.getUnitCost().multiply(BigDecimal.valueOf(held + quantity));
      assertThat(after).as(c[0]).isEqualByComparingTo(before.add(value));
    }
  }

  @Test
  @DisplayName("a receipt into a huge cheap batch no longer rounds: it is refused instead")
  void hugeCheapBatch() {
    // 1,000,000 held at 0.01 and 1 more worth 1,500: the average 0.0115 would round to 0.01 and
    // lose 1,499.99, or post it; now there is no average.
    assertThat(batchAt("0.01").averagedWith(1_000_000, 1, money("1500"), 2)).isEmpty();
  }

  @Test
  @DisplayName("nothing held: any average is the new units' own share")
  void nothingHeld() {
    assertThat(batchAt("250.00").averagedWith(0, 5, money("1300"), 2)).contains(money("260.00"));
    assertThat(batchAt("250.00").averagedWith(-3, 5, money("1300"), 2)).contains(money("260.00"));
  }
}
