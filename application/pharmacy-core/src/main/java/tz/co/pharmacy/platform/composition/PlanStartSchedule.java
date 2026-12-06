package tz.co.pharmacy.platform.composition;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.modules.catalogue.ports.inbound.PlanHolds;
import tz.co.pharmacy.modules.notifications.ports.inbound.Channel;
import tz.co.pharmacy.modules.notifications.ports.inbound.NotificationRequest;
import tz.co.pharmacy.modules.notifications.ports.inbound.Notifier;
import tz.co.pharmacy.modules.notifications.ports.inbound.Recipient;
import tz.co.pharmacy.modules.notifications.ports.inbound.TemplateKeys;
import tz.co.pharmacy.modules.notifications.ports.outbound.NotificationDirectory;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantService;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantStatus;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantView;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;
import tz.co.pharmacy.platform.persistence.SingleRunner;
import tz.co.pharmacy.platform.persistence.TenantContext;
import tz.co.pharmacy.platform.persistence.jobs.JobRun;

/**
 * {@code plan-start-check} (the owner's decision of 6 Dec 2026): a pricing plan saved to start
 * later is judged on its first day, in each pharmacy's own time zone ({@link PlanHolds}); one whose
 * prices need a manager's DEEP_PRICE approval then is held, and the managers are told (in-app and
 * by email: those who approve, and those who manage the catalogue). The job wakes every 15 minutes
 * on one instance ({@link SingleRunner}, recorded in {@code platform.job_runs}), so a plan is
 * judged within a quarter of an hour of its local midnight; a plan's start is judged once (an
 * instance that was down judges it at its next wake). A pharmacy whose check fails is recorded with
 * the run and tried again at the next wake.
 */
@Component
class PlanStartSchedule {

  private static final Logger LOG = LoggerFactory.getLogger(PlanStartSchedule.class);
  static final String SERVICE = "plan-start-check";
  private static final DateTimeFormatter DAY =
      DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

  private final TenantService tenants;
  private final PlanHolds holds;
  private final NotificationDirectory directory;
  private final Notifier notifier;
  private final SingleRunner runner;

  PlanStartSchedule(
      TenantService tenants,
      PlanHolds holds,
      NotificationDirectory directory,
      Notifier notifier,
      SingleRunner runner) {
    this.tenants = tenants;
    this.holds = holds;
    this.directory = directory;
    this.notifier = notifier;
    this.runner = runner;
  }

  @Scheduled(cron = "${pharmacy.pricing.plan-start-cron:0 2/15 * * * *}")
  void check() {
    runner.runAlone(SERVICE, this::checkRound);
  }

  void checkRound(JobRun run) {
    int held = 0;
    for (TenantView tenant : activeTenants()) {
      try {
        held +=
            inTenant(
                tenant.uid(),
                () -> {
                  List<PlanHolds.HeldPlan> plans = holds.checkStartingPlans();
                  plans.forEach(this::tellManagers);
                  return plans.size();
                });
      } catch (RuntimeException failure) {
        LOG.warn("Plan start check of {} failed: {}", tenant.code(), failure.getMessage());
        run.failed(tenant.uid(), failure);
      }
    }
    run.note(held + " plans held");
  }

  /** The managers: those who approve, and those who manage the catalogue (each once). */
  private void tellManagers(PlanHolds.HeldPlan plan) {
    Map<UUID, Recipient> managers = new LinkedHashMap<>();
    for (String permission : List.of("approvals.grant", "catalogue.manage")) {
      directory
          .usersWithPermission(permission, null)
          .forEach(r -> managers.putIfAbsent(r.userUid(), r));
    }
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("planName", plan.name());
    params.put("validFrom", plan.validFrom() == null ? "" : DAY.format(plan.validFrom()));
    params.put("reason", plan.reason());
    params.put("count", plan.prices());
    params.put("severity", "warning");
    params.put("link", "/catalogue/pricing-plans/" + plan.uid());
    for (Recipient manager : managers.values()) {
      notifier.send(
          new NotificationRequest(
              TemplateKeys.PRICE_PLAN_HELD,
              manager,
              EnumSet.of(Channel.IN_APP, Channel.EMAIL),
              params,
              TemplateKeys.PRICE_PLAN_HELD + ":" + plan.uid() + ":" + plan.validFrom()));
    }
  }

  private List<TenantView> activeTenants() {
    return ExecutionContext.callAs(
        ExecutionContext.Frame.service(SERVICE, null, null),
        () -> {
          List<TenantView> all = new ArrayList<>();
          PageQuery query = PageQuery.first(100);
          while (true) {
            Page<TenantView> page = tenants.list(null, query);
            page.items().stream()
                .filter(tenant -> tenant.status() == TenantStatus.ACTIVE)
                .forEach(all::add);
            if (page.nextCursor() == null) {
              return all;
            }
            query = new PageQuery(page.nextCursor(), 100);
          }
        });
  }

  private static <T> T inTenant(UUID tenantUid, Supplier<T> work) {
    return ExecutionContext.callAs(
        ExecutionContext.Frame.service(SERVICE, null, tenantUid),
        () -> TenantContext.callAs(tenantUid, work));
  }
}
