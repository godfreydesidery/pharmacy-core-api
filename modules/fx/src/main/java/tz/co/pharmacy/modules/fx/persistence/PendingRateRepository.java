package tz.co.pharmacy.modules.fx.persistence;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import tz.co.pharmacy.modules.fx.domain.PendingRate;

/** Row-level security limits every query to the current tenant. */
public interface PendingRateRepository extends JpaRepository<PendingRate, Long> {

  /** The pair's held rate, if any, locked until the transaction ends. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<PendingRate> findFirstByBaseAndQuoteAndStatus(String base, String quote, String status);

  /** A held rate by uid, locked until the transaction ends. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<PendingRate> findByUid(UUID uid);

  /** Rates in {@code status}, newest first. */
  List<PendingRate> findByStatusOrderByCreatedAtDescIdDesc(String status);
}
