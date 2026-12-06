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
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.fx.domain.ExchangeRate;
import tz.co.pharmacy.modules.fx.domain.PendingRate;
import tz.co.pharmacy.modules.fx.events.ExchangeRateHeld;
import tz.co.pharmacy.modules.fx.persistence.ExchangeRateRepository;
import tz.co.pharmacy.modules.fx.persistence.PendingRateRepository;
import tz.co.pharmacy.modules.fx.ports.inbound.Currencies;
import tz.co.pharmacy.modules.fx.ports.inbound.CurrencyView;
import tz.co.pharmacy.modules.fx.ports.inbound.ExchangeRates;
import tz.co.pharmacy.modules.fx.ports.inbound.LatestRateView;
import tz.co.pharmacy.modules.fx.ports.inbound.PendingRateView;
import tz.co.pharmacy.modules.fx.ports.inbound.RateCommand;
import tz.co.pharmacy.modules.fx.ports.inbound.RateView;
import tz.co.pharmacy.modules.fx.ports.outbound.FxTenant;
import tz.co.pharmacy.modules.fx.ports.outbound.RateProvider;
import tz.co.pharmacy.platform.approval.ApprovalActions;
import tz.co.pharmacy.platform.approval.Approvals;
import tz.co.pharmacy.platform.bus.DomainEventPublisher;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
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
  private final PendingRateRepository pendings;
  private final DomainEventPublisher events;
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
      PendingRateRepository pendings,
      DomainEventPublisher events,
      Currencies currencies,
      FxTenant tenant,
      RateProvider provider,
      Clock clock,
      TenantCalendar calendar,
      Approvals approvals,
      AuditLog audit,
      @Value("${pharmacy.fx.max-rate-change-percent:20}") BigDecimal maxChangePercent) {
    this.pendings = pendings;
    this.events = events;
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
    String home = tenant.baseCurrency();
    if (base.equals(home)) {
      // QA-FX-6 (api#159): a rate against the pharmacy's currency is kept one way only, foreign →
      // home, the way the refresh, the web and every conversion use it. An opposite row would be a
      // second truth for the pair that the lookup cannot order against the first.
      throw Refusal.invalid(
              "rate_direction",
              "Record rates against "
                  + home
                  + " as "
                  + quote
                  + "/"
                  + home
                  + " ("
                  + home
                  + " per 1 "
                  + quote
                  + "), not "
                  + home
                  + "/"
                  + quote
                  + ".",
              "base")
          .with("expectedBase", quote)
          .with("expectedQuote", home);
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
      ExchangeRate saved = save(base, quote, normalised, on, MANUAL, true);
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
      clearSettledByManual(base, quote);
      return view(saved);
    }
    ExchangeRate saved = save(base, quote, normalised, on, MANUAL, true);
    clearSettledByManual(base, quote);
    return view(saved);
  }

  /**
   * A manual rate may make the pair's held rate moot: when the rate now in use is within the
   * allowed change of it, the held rate is cleared, as a refresh within the limit would.
   */
  private void clearSettledByManual(String base, String quote) {
    LocalDate today = calendar.today();
    for (List<String> pair : List.of(List.of(base, quote), List.of(quote, base))) {
      pendings
          .findFirstByBaseAndQuoteAndStatus(pair.get(0), pair.get(1), PendingRate.PENDING)
          .ifPresent(
              held ->
                  previous(held.getBase(), held.getQuote(), today)
                      .filter(
                          inUse ->
                              changePercent(inUse, held.getRate()).compareTo(maxChangePercent) <= 0)
                      .ifPresent(inUse -> clear(held, inUse, MANUAL)));
    }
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
      Optional<PendingRate> held =
          pendings.findFirstByBaseAndQuoteAndStatus(quote, base, PendingRate.PENDING);
      if (previous.isPresent()) {
        BigDecimal change = changePercent(previous.get(), rate);
        if (change.compareTo(maxChangePercent) > 0) {
          // Owner's decision of 6 Dec 2026: a provider's rate far from the rate in use is held,
          // not used, until a manager accepts it; the old rate stays in use meanwhile.
          hold(quote, base, rate, previous.get(), change, held.orElse(null), today);
          continue;
        }
      }
      // Back within the limit of the rate in use: the held rate is moot.
      held.ifPresent(pending -> clear(pending, rate, provider.name()));
      saved.add(view(save(quote, base, rate, today, provider.name(), false)));
    }
    return saved;
  }

  /**
   * Holds {@code rate} as the pair's pending rate, replacing a different one already held (the same
   * rate again changes nothing), audits it and tells the managers.
   */
  private void hold(
      String base,
      String quote,
      BigDecimal rate,
      BigDecimal inUse,
      BigDecimal change,
      PendingRate held,
      LocalDate today) {
    BigDecimal replaced = null;
    if (held != null) {
      if (held.getRate().compareTo(rate) == 0) {
        return;
      }
      replaced = held.getRate();
      settle(held, PendingRate.REPLACED);
      // Flushed first: one pending rate per pair (a partial unique index), and the new one is
      // inserted below.
      pendings.saveAndFlush(held);
    }
    PendingRate pending =
        pendings.save(new PendingRate(base, quote, rate, inUse, change, provider.name(), today));
    log.warn(
        "Exchange rate {}/{} from {} held: {} is more than {}% from the rate in use {}",
        base, quote, provider.name(), rate, maxChangePercent, inUse);
    Map<String, Object> details = new java.util.LinkedHashMap<>();
    details.put("pair", base + "/" + quote);
    details.put("rate", plain(rate));
    details.put("changePercent", change);
    details.put("maxChangePercent", maxChangePercent);
    details.put("source", provider.name());
    if (replaced != null) {
      details.put("replacedRate", plain(replaced));
    }
    audit.record(
        "EXCHANGE_RATE_HELD",
        "PendingRate",
        pending.getUid(),
        Map.of("rate", plain(inUse)),
        details);
    events.publish(
        "fx.rate_held",
        meta ->
            new ExchangeRateHeld(
                meta,
                pending.getUid(),
                base,
                quote,
                inUse.stripTrailingZeros(),
                rate.stripTrailingZeros(),
                change));
  }

  /** Clears a held rate that {@code rate} (from {@code by}) made moot, audited. */
  private void clear(PendingRate held, BigDecimal rate, String by) {
    settle(held, PendingRate.CLEARED);
    Map<String, Object> details = new java.util.LinkedHashMap<>();
    details.put("pair", held.getBase() + "/" + held.getQuote());
    details.put("rate", plain(rate));
    details.put("source", by);
    audit.record(
        "EXCHANGE_RATE_HOLD_CLEARED",
        "PendingRate",
        held.getUid(),
        Map.of("pendingRate", plain(held.getRate())),
        details);
  }

  private void settle(PendingRate held, String outcome) {
    held.settle(
        outcome,
        clock.instant(),
        ExecutionContext.actor().reference(),
        ExecutionContext.actor().uid());
  }

  @Override
  @Transactional(readOnly = true)
  public List<PendingRateView> pending() {
    return pendings.findByStatusOrderByCreatedAtDescIdDesc(PendingRate.PENDING).stream()
        .map(this::view)
        .toList();
  }

  @Override
  @Transactional
  public RateView accept(UUID pendingUid) {
    PendingRate held = stillPending(pendingUid);
    LocalDate today = calendar.today();
    BigDecimal inUse =
        previous(held.getBase(), held.getQuote(), today).orElse(held.getPreviousRate());
    // Used from the day it is accepted: documents of the days it waited keep the old rate.
    ExchangeRate saved =
        save(held.getBase(), held.getQuote(), held.getRate(), today, held.getSource(), true);
    settle(held, PendingRate.ACCEPTED);
    Map<String, Object> details = new java.util.LinkedHashMap<>();
    details.put("pair", held.getBase() + "/" + held.getQuote());
    details.put("rate", plain(held.getRate()));
    details.put("changePercent", changePercent(inUse, held.getRate()));
    details.put("source", held.getSource());
    details.put("arrivedOn", held.getArrivedOn().toString());
    details.put("effectiveOn", today.toString());
    audit.record(
        "EXCHANGE_RATE_ACCEPTED",
        "PendingRate",
        held.getUid(),
        Map.of("rate", plain(inUse)),
        details);
    return view(saved);
  }

  @Override
  @Transactional
  public PendingRateView reject(UUID pendingUid) {
    PendingRate held = stillPending(pendingUid);
    settle(held, PendingRate.REJECTED);
    Map<String, Object> details = new java.util.LinkedHashMap<>();
    details.put("pair", held.getBase() + "/" + held.getQuote());
    details.put("rate", plain(held.getRate()));
    details.put("previousRate", plain(held.getPreviousRate()));
    details.put("source", held.getSource());
    audit.record(
        "EXCHANGE_RATE_REJECTED",
        "PendingRate",
        held.getUid(),
        Map.of("status", PendingRate.PENDING),
        details);
    return view(held);
  }

  /** The held rate, locked; 404 when there is none, 409 when it is no longer pending. */
  private PendingRate stillPending(UUID pendingUid) {
    Checks.required(pendingUid, "uid");
    PendingRate held =
        pendings
            .findByUid(pendingUid)
            .orElseThrow(
                () ->
                    Refusal.notFound(
                        "pending_rate_not_found", "There is no such held exchange rate."));
    if (!held.pending()) {
      throw Refusal.conflict(
              "pending_rate_settled",
              "This held exchange rate was already "
                  + held.getStatus().toLowerCase(java.util.Locale.ROOT)
                  + ".")
          .with("outcome", held.getStatus());
    }
    return held;
  }

  private static String plain(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString();
  }

  PendingRateView view(PendingRate row) {
    return new PendingRateView(
        row.getUid(),
        row.getBase(),
        row.getQuote(),
        row.getRate().stripTrailingZeros(),
        row.getPreviousRate().stripTrailingZeros(),
        row.getChangePercent(),
        maxChangePercent,
        row.getSource(),
        row.getArrivedOn(),
        row.getCreatedAt(),
        row.getStatus(),
        row.getDecidedAt(),
        row.getDecidedBy());
  }

  private Optional<ExchangeRate> find(String base, String quote, LocalDate on) {
    return rates
        .inUseOn(base, quote, on, org.springframework.data.domain.PageRequest.of(0, 1))
        .stream()
        .findFirst();
  }

  /**
   * Stores the source's rate of the day. A {@code decision} (a manual rate, an accepted held rate)
   * always counts as the newest change; a refresh bringing the same rate changes nothing.
   */
  private ExchangeRate save(
      String base, String quote, BigDecimal rate, LocalDate on, String source, boolean decision) {
    return rates
        .findByBaseAndQuoteAndEffectiveOnAndSource(base, quote, on, source)
        .map(
            existing -> {
              if (decision) {
                existing.decide(rate);
              } else {
                existing.replaceRate(rate);
              }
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
