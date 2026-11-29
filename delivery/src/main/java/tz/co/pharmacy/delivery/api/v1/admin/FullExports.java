package tz.co.pharmacy.delivery.api.v1.admin;

import java.util.UUID;
import tz.co.pharmacy.delivery.api.v1.admin.DataExportHandler.DataExportView;
import tz.co.pharmacy.modules.files.ports.inbound.DownloadLink;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantService;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantStatus;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.exports.DataExportJobs;

/**
 * A pharmacy's full export as a background job, for its own admin ({@link DataExportHandler}) and
 * for the root console (QA-PERF-2): how one starts and how its state is answered.
 */
public final class FullExports {

  private FullExports() {}

  /** Starts a stored export of the pharmacy (refused once its data is erased). */
  public static DataExportJobs.Job start(
      TenantService tenants, DataExportJobs jobs, UUID tenantUid) {
    tenants
        .find(tenantUid)
        .filter(tenant -> tenant.status() == TenantStatus.ERASED)
        .ifPresent(
            erased -> {
              throw Refusal.invalid("erased", "The pharmacy's data is already erased.", "status");
            });
    return jobs.start(tenantUid, DataExportJobs.Mode.STORED);
  }

  /** The job's state and, once READY, its download link. */
  public static DataExportView view(DataExportJobs.Job job, DownloadLink link) {
    return new DataExportView(
        job.uid(),
        job.status(),
        job.requestedAt(),
        job.requestedBy(),
        job.startedAt(),
        job.finishedAt(),
        job.expiresAt(),
        job.sizeBytes(),
        link == null ? null : link.url(),
        link == null ? null : link.expiresAt(),
        "FAILED".equals(job.status())
            ? "The export could not be prepared; start a new one."
            : null);
  }
}
