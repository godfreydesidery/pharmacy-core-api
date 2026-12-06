package tz.co.pharmacy.modules.fx.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/** Units of {@code quote} per 1 {@code base} from {@code effectiveOn}, from one source. */
@Getter
@Entity
@Table(schema = "fx", name = "exchange_rates")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ExchangeRate extends TenantEntity {

  private String base;
  private String quote;

  @Column(precision = 24, scale = 10)
  private BigDecimal rate;

  private LocalDate effectiveOn;
  private String source;

  public ExchangeRate(
      String base, String quote, BigDecimal rate, LocalDate effectiveOn, String source) {
    this.base = base;
    this.quote = quote;
    this.rate = rate;
    this.effectiveOn = effectiveOn;
    this.source = source;
  }

  /**
   * The source's new rate for the day. The same rate again changes nothing, so it is not taken for
   * a newer decision than a rate saved since (QA-FX-3, api#153: the rate changed last is in use).
   */
  public void replaceRate(BigDecimal rate) {
    if (this.rate != null && this.rate.compareTo(rate) == 0) {
      return;
    }
    this.rate = rate;
  }

  /**
   * A manager's decision for the day (a manual rate, or an accepted held rate): always the newest
   * change, even at the rate already stored, so it is the rate in use (api#153).
   */
  public void decide(BigDecimal rate) {
    this.rate = rate;
    markChanged();
  }
}
