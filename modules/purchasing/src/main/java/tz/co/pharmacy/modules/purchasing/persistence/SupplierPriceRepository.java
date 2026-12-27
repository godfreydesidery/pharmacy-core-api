package tz.co.pharmacy.modules.purchasing.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import tz.co.pharmacy.modules.purchasing.domain.SupplierPrice;

public interface SupplierPriceRepository
    extends JpaRepository<SupplierPrice, Long>, JpaSpecificationExecutor<SupplierPrice> {

  Optional<SupplierPrice> findBySupplierUidAndProductUid(UUID supplierUid, UUID productUid);
}
