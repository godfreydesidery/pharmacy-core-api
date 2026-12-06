package tz.co.pharmacy.modules.fx.application;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.fx.domain.ExchangeRate;
import tz.co.pharmacy.modules.fx.persistence.ExchangeRateRepository;
import tz.co.pharmacy.modules.fx.ports.inbound.Currencies;
import tz.co.pharmacy.modules.fx.ports.inbound.CurrencyView;
import tz.co.pharmacy.modules.fx.ports.inbound.ExchangeRates;
import tz.co.pharmacy.modules.fx.ports.inbound.LatestRateView;
import tz.co.pharmacy.modules.fx.ports.inbound.RateCommand;
import tz.co.pharmacy.modules.fx.ports.inbound.RateView;
import tz.co.pharmacy.modules.fx.ports.outbound.FxTenant;
import tz.co.pharmacy.modules.fx.ports.outbound.RateProvider;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.TenantCalendar;
import tz.co.pharmacy.platform.persistence.Keyset;
import tz.co.pharmacy.platform.persistence.Specs;
import tz.co.pharmacy.platform.persistence.audit.AuditLog;

@Service
class ExchangeRatesImpl implements ExchangeRates {

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(ExchangeRatesImpl.class);

  static final String MANUAL = "MANUAL";

  private final ExchangeRateRepository rates;
  private final Currencies currencies;
  private final FxTenant tenant;
  private final RateProvider provider;
  private final Clock clock;
  private final TenantCalendar calendar;
  private final Approvals approvals;
  private final AuditLog audit;
  private final BigDecimal maxChangePercent;

  ExchangeRatesImpl(
      ExchangeRateRepository rates,
      Currencies currencies,
      FxTenant tenant,
      RateProvider provider,
      Clock clock,
      TenantCalendar calendar,
      Approvals approvals,
      AuditLog audit,
      @Value("${pharmacy.fx.max-rate-change-percent:20}") BigDecimal maxChangePercent) {
    this.approvals = approvals;
    this.audit = audit;
    this.maxChangePercent = maxChangePercent;
    this.calendar = calendar;
    this.rates = rates;
    this.currencies = currencies;
    this.tenant = tenant;
    this.provider = provider;
    this.clock = clock;
  }

  static final int STALE_AFTER_DAYS = 7;

  @Override
  @Transactional(readOnly = true)
  public BigDecimal rate(String base, String quote, LocalDate on) {
    return latest(base, quote, on).rate();
  }

  @Override
  @Transactional(readOnly = true)
  public LatestRateView latest(String base, String quote, LocalDate on) {
    String from = code(base, "base");
    String to = code(quote, "quote");
    LocalDate day = on == null ? calendar.today() : on;
    if (from.equals(to)) {
      return new LatestRateView(from, to, BigDecimal.ONE, day, "IDENTITY", false);
    }
    Optional<ExchangeRate> direct = find(from, to, day);
    Optional<ExchangeRate> opposite = find(to, from, day);
    // The more recent of the direct and the opposite rate wins; the direct one wins a tie.
    if (direct.isPresent()
        && (opposite.isEmpty()
            || !opposite.get().getEffectiveOn().isAfter(direct.get().getEffectiveOn()))) {
      ExchangeRate row = direct.get();
      return new LatestRateView(
          from, to, row.getRate(), row.getEffectiveOn(), row.getSource(), stale(row, day));
    }
    ExchangeRate row =
        opposite.orElseThrow(
            () ->
                Refusal.invalid(
                    "rate_missing",
                    "There is no exchange rate from "
                        + from
                        + " to "
                        + to
                        + " on "
                        + day
                        + ". Record one under Finance → Exchange rates.",
                    "currency"));
    return new LatestRateView(
        from,
        to,
        Conversion.invert(row.getRate()),
        row.getEffectiveOn(),
        "INVERSE",
        stale(row, day));
  }

  @Override
  public BigDecimal realisedDifference(
      BigDecimal foreignAmount, BigDecimal bookedRate, BigDecimal settlementRate, String base) {
    Checks.required(foreignAmount, "amount");
    Checks.required(bookedRate, "bookedRate");
    Checks.required(settlementRate, "settlementRate");
    return Conversion.difference(foreignAmount, bookedRate, settlementRate, code(base, "base"));
  }

  @Override
  public int minorUnits(String currency) {
    return Conversion.minorUnits(code(currency, "currency"));
  }

  private static boolean stale(ExchangeRate row, LocalDate day) {
    return row.getEffectiveOn().isBefore(day.minusDays(STALE_AFTER_DAYS));
  }

  @Override
  @Transactional(readOnly = true)
  public BigDecimal convert(BigDecimal amount, String from, String to, LocalDate on) {
    Checks.required(amount, "amount");
    return Conversion.convert(amount, rate(from, to, on), code(to, "quote"));
  }

  @Override
  @Transactional(readOnly = true)
  public Page<RateView> list(String quote, PageQuery query) {
    Specification<ExchangeRate> filter = Specs.all();
    if (quote != null && !quote.isBlank()) {
      String code = code(quote, "quote");
      Specification<ExchangeRate> asQuote = Specs.equal("quote", code);
      filter = filter.and(asQuote.or(Specs.equal("base", code)));
    }
    return Keyset.page(rates, filter, query, ExchangeRatesImpl::view);
  }

  @Override
  @Transactional
  public RateView record(RateCommand command) {
    Checks.required(command, "rate");
    String base = code(command.base(), "base");
    String quote = code(command.quote(), "quote");
    if (base.equals(quote)) {
      throw Refusal.invalid("same_currency", "base and quote must differ.", "quote");
    }
    BigDecimal rate = Checks.required(command.rate(), "rate");
    if (rate.signum() <= 0) {
      throw Refusal.invalid("invalid_rate", "rate must be more than zero.", "rate");
    }
    LocalDate today = calendar.today();
    LocalDate on = command.effectiveOn() == null ? today : command.effectiveOn();
    if (on.isAfter(today.plusDays(1))) {
      throw Refusal.invalid(
          "invalid_effective_on", "effectiveOn cannot be in the future.", "effectiveOn");
    }
    BigDecimal normalised = Conversion.normalise(rate);
    Optional<BigDecimal> previous = previous(base, quote, on);
    BigDecimal change = previous.map(last -> changePercent(last, normalised)).orElse(null);
    if (change != null && change.compareTo(maxChangePercent) > 0) {
      // QA-FX-1: a rate far from the last one is a typo until a manager says otherwise; refused,
      // it is not saved, so the till keeps using the last rate.
      String pair = base + "/" + quote + " " + normalised.stripTrailingZeros().toPlainString();
      try {
        approvals.require(ApprovalActions.FX_RATE_JUMP, change, pair);
      } catch (Refusal refusal) {
        throw refusal
            .with("previousRate", previous.get().stripTrailingZeros())
            .with("rate", normalised.stripTrailingZeros())
            .with("changePercent", change)
            .with("maxChangePercent", maxChangePercent);
      }
      ExchangeRate saved = save(base, quote, normalised, on, MANUAL);
      Map<String, Object> details = new java.util.LinkedHashMap<>();
      details.put("pair", base + "/" + quote);
      details.put("previousRate", previous.get().stripTrailingZeros().toPlainString());
      details.put("rate", normalised.stripTrailingZeros().toPlainString());
      details.put("changePercent", change);
      details.put("effectiveOn", on.toString());
      audit.record(
          "EXCHANGE_RATE_JUMP",
          "ExchangeRate",
          saved.getUid(),
          Map.of("rate", previous.get().stripTrailingZeros().toPlainString()),
          details);
      return view(saved);
    }
    return view(save(base, quote, normalised, on, MANUAL));
  }

  /** The rate in force for the pair on {@code on} (direct or inverse), or empty when none. */
  private Optional<BigDecimal> previous(String base, String quote, LocalDate on) {
    try {
      return Optional.of(latest(base, quote, on).rate());
    } catch (Refusal none) {
      if ("rate_missing".equals(none.reason())) {
        return Optional.empty();
      }
      throw none;
    }
  }

  /** How far {@code rate} is from {@code last}, in percent of {@code last} (2 decimals, up). */
  static BigDecimal changePercent(BigDecimal last, BigDecimal rate) {
    return rate.subtract(last)
        .abs()
        .multiply(BigDecimal.valueOf(100))
        .divide(last, 2, java.math.RoundingMode.UP);
  }

  @Override
  @Transactional
  public List<RateView> refresh() {
    String base = tenant.baseCurrency();
    Set<String> quotes = new TreeSet<>(tenant.acceptedCurrencies());
    quotes.remove(base);
    if (quotes.isEmpty()) {
      return List.of();
    }
    Map<String, BigDecimal> latest = provider.latest(base, quotes);
    LocalDate today = calendar.today();
    List<RateView> saved = new ArrayList<>();
    for (String quote : quotes) {
      BigDecimal perBase = latest.get(quote);
      if (perBase == null || perBase.signum() <= 0) {
        continue;
      }
      // Stored as foreign → base: base units per 1 foreign unit, the way documents quote it.
      BigDecimal rate = Conversion.invert(perBase);
      Optional<BigDecimal> previous = previous(quote, base, today);
      if (previous.isPresent()
          && changePercent(previous.get(), rate).compareTo(maxChangePercent) > 0) {
        // QA-FX-1: a provider's rate far from the last one is not used; a manager records the
        // rate by hand (with an approval) if the market really moved that far.
        log.warn(
            "Exchange rate {}/{} from {} skipped: {} is more than {}% from the last rate {}",
            quote, base, provider.name(), rate, maxChangePercent, previous.get());
        continue;
      }
      saved.add(view(save(quote, base, rate, today, provider.name())));
    }
    return saved;
  }

  private Optional<ExchangeRate> find(String base, String quote, LocalDate on) {
    return rates.findFirstByBaseAndQuoteAndEffectiveOnLessThanEqualOrderByEffectiveOnDescIdDesc(
        base, quote, on);
  }

  private ExchangeRate save(
      String base, String quote, BigDecimal rate, LocalDate on, String source) {
    return rates
        .findByBaseAndQuoteAndEffectiveOnAndSource(base, quote, on, source)
        .map(
            existing -> {
              existing.replaceRate(rate);
              return existing;
            })
        .orElseGet(() -> rates.save(new ExchangeRate(base, quote, rate, on, source)));
  }

  private String code(String value, String field) {
    String text = Checks.text(value, field, 3);
    return currencies
        .find(text)
        .map(CurrencyView::code)
        .orElseThrow(
            () ->
                Refusal.invalid(
                    "invalid_currency", field + " is not an ISO 4217 currency code.", field));
  }

  static RateView view(ExchangeRate row) {
    return new RateView(
        row.getUid(),
        row.getBase(),
        row.getQuote(),
        row.getRate().stripTrailingZeros(),
        row.getEffectiveOn(),
        row.getSource(),
        row.getCreatedAt());
  }
}
