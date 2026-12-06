package tz.co.pharmacy.modules.fx.persistence;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import tz.co.pharmacy.modules.fx.domain.ExchangeRate;

/** Row-level security limits every query to the current tenant. */
public interface ExchangeRateRepository
    extends JpaRepository<ExchangeRate, Long>, JpaSpecificationExecutor<ExchangeRate> {

  /**
   * The rates of the pair effective on or before the day, the one in use first: the latest day,
   * then on one day the rate saved or changed last (QA-FX-3, api#153). A source's rate of the day
   * is one row, changed in place (a refresh again, an accepted held rate), so its id says nothing
   * of when it was decided. Read with {@code PageRequest.of(0, 1)}.
   */
  @Query(
      "select r from ExchangeRate r where r.base = :base and r.quote = :quote"
          + " and r.effectiveOn <= :on"
          + " order by r.effectiveOn desc, coalesce(r.updatedAt, r.createdAt) desc, r.id desc")
  List<ExchangeRate> inUseOn(
      @Param("base") String base,
      @Param("quote") String quote,
      @Param("on") LocalDate on,
      Pageable first);

  Optional<ExchangeRate> findByBaseAndQuoteAndEffectiveOnAndSource(
      String base, String quote, LocalDate effectiveOn, String source);
}
