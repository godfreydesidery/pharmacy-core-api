package tz.co.pharmacy.modules.purchasing.persistence;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import tz.co.pharmacy.modules.purchasing.domain.SupplierDebitNote;

public interface SupplierDebitNoteRepository extends JpaRepository<SupplierDebitNote, Long> {

  List<SupplierDebitNote> findByGoodsReceiptUidOrderByIdAsc(UUID goodsReceiptUid);

  /** The supplier's debit note with this reference (any case), if one is recorded (QA-FIN-5). */
  @Query(
      "select n from SupplierDebitNote n where n.supplierUid = :supplier"
          + " and lower(n.supplierReference) = lower(:reference) order by n.id")
  List<SupplierDebitNote> withReference(
      @Param("supplier") UUID supplierUid, @Param("reference") String reference);

  default Optional<SupplierDebitNote> firstWithReference(UUID supplierUid, String reference) {
    return withReference(supplierUid, reference).stream().findFirst();
  }
}
