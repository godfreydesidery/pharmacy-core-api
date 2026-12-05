package tz.co.pharmacy.modules.catalogue.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import tz.co.pharmacy.modules.catalogue.domain.BranchPrice;

/** Row-level security limits every query to the current tenant. */
public interface BranchPriceRepository extends JpaRepository<BranchPrice, Long> {

  Optional<BranchPrice> findByProductUidAndBranchUid(UUID productUid, UUID branchUid);

  List<BranchPrice> findByBranchUidAndProductUidIn(UUID branchUid, Collection<UUID> productUids);

  List<BranchPrice> findAllByOrderByProductUidAsc();

  /** Per product of these: its lowest price at any branch (rows of product uid, price). */
  @Query(
      "select b.productUid, min(b.price) from BranchPrice b where b.productUid in :products"
          + " group by b.productUid")
  List<Object[]> lowestOf(@Param("products") Collection<UUID> products);
}
