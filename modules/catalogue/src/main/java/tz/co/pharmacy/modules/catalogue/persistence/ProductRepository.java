package tz.co.pharmacy.modules.catalogue.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import tz.co.pharmacy.modules.catalogue.domain.Product;

/** Row-level security limits every query to the current tenant. */
public interface ProductRepository
    extends JpaRepository<Product, Long>, JpaSpecificationExecutor<Product> {

  @EntityGraph(attributePaths = {"category", "manufacturer"})
  Optional<Product> findByUid(UUID uid);

  @EntityGraph(attributePaths = {"category", "manufacturer"})
  List<Product> findByUidIn(Collection<UUID> uids);

  boolean existsBySkuIgnoreCase(String sku);

  Optional<Product> findBySkuIgnoreCase(String sku);

  boolean existsBySkuIgnoreCaseAndUidNot(String sku, UUID uid);

  boolean existsByGtin(String gtin);

  boolean existsByGtinAndUidNot(String gtin, UUID uid);

  /** The uids of the active products (QA-PRICE-5: what a bulk update holds). */
  @org.springframework.data.jpa.repository.Query(
      "select p.uid from Product p where p.active = true")
  List<UUID> activeUids();

  /** The uids of the active products in these categories. */
  @org.springframework.data.jpa.repository.Query(
      "select p.uid from Product p join p.category c where p.active = true and c.uid in :categories")
  List<UUID> activeUidsIn(
      @org.springframework.data.repository.query.Param("categories") Collection<UUID> categories);

  /** How many products are CONTROLLED now or were at any time before. */
  @org.springframework.data.jpa.repository.Query(
      "select count(p) from Product p where p.everControlled = true or p.schedule ="
          + " tz.co.pharmacy.modules.catalogue.ports.inbound.Schedule.CONTROLLED")
  long countControlledEver();
}
