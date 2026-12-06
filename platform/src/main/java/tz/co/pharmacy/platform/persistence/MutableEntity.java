package tz.co.pharmacy.platform.persistence;

import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import tz.co.pharmacy.platform.kernel.Clocks;
import tz.co.pharmacy.platform.kernel.ExecutionContext;

/**
 * An entity whose rows change: it records who changed it last and when, and carries a version for
 * optimistic locking (a stale write is refused with 409 stale_version).
 */
@Getter
@MappedSuperclass
public abstract class MutableEntity extends RecordedEntity {

  private Instant updatedAt;
  private String updatedBy;
  private UUID updatedByUid;

  @Version private long version;

  /**
   * Marks the row changed now, by the current actor, even when no other column changes: it then
   * counts as the latest change (a decision repeated at the same value, api#153).
   */
  protected void markChanged() {
    recordUpdate();
  }

  @PreUpdate
  void recordUpdate() {
    updatedAt = Clocks.now();
    updatedBy = ExecutionContext.actor().reference();
    updatedByUid = ExecutionContext.actor().uid();
  }
}
