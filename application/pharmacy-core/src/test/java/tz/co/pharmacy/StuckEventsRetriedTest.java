package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import tz.co.pharmacy.platform.config.AsyncExecution;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * QA-EVT-1 (#143): an event delivery that the event-resubmission job claimed (status RESUBMITTED)
 * and that was then lost, here refused by the full reactions' queue ({@code ASYNC_REJECTED}), is
 * delivered again. Spring Modulith's claim skips a publication that is already RESUBMITTED, so
 * without the staleness monitor ({@code spring.modulith.events.staleness.*}, set from {@code
 * pharmacy.events.claim-stale-after}) such a sale stayed out of the journal for good and the health
 * "ledger" stayed DOWN.
 *
 * <p>The schedule is kept out of the way (once an hour) and driven by hand; the windows are
 * shortened: a publication is resubmitted once a second old, a claim is stale after 5 seconds
 * (checked every second), the health turns DOWN after 2 seconds. A small reactions' pool (2
 * threads, 50 queued) is filled with blocked tasks, so every reaction is refused while it is full.
 */
@TestPropertySource(
    properties = {
      "pharmacy.async.threads=2",
      "pharmacy.async.queue=50",
      "pharmacy.events.resubmit-every=PT1H",
      "pharmacy.events.resubmit-older-than=PT1S",
      "pharmacy.events.claim-stale-after=PT5S",
      "pharmacy.events.stale-check-every=PT1S",
      "pharmacy.events.stale-after=PT2S"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StuckEventsRetriedTest extends IntegrationTest {

  private static final String LEDGER_LISTENER = "%LedgerReactions.on(%SaleCompleted)";

  @Value("${spring.datasource.url}")
  String url;

  @Value("${pharmacy.database.owner-username}")
  String owner;

  @Value("${pharmacy.database.owner-password}")
  String ownerPassword;

  @Autowired ApplicationContext context;
  @Autowired Environment environment;
  @Autowired DataSource dataSource;

  @Autowired
  @Qualifier(AsyncExecution.EXECUTOR)
  ThreadPoolTaskExecutor reactions;

  @Test
  @DisplayName("a ledger posting claimed for resubmission and then lost is posted once, later")
  void claimedThenLostIsDeliveredAgain() throws Exception {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "SE" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenantUid =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Stuck Events %s","legalName":"Stuck Events %s Ltd",
                 "country":"TZ","currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s","password":"Admin#2026x-strong"}}
                """
                    .formatted(code, code, code, email))
            .expect(201)
            .string("$.data.uid");
    Api admin = anonymous.as(anonymous.signIn(email, "Admin#2026x-strong")).in(tenantUid, null);
    String branchUid =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    Api till = admin.in(tenantUid, branchUid);
    String product =
        admin
            .post(
                "/api/v1/products",
                """
                {"name":"Paracetamol 500mg","genericName":"Paracetamol","dosageForm":"TABLET",
                 "schedule":"OTC","productType":"MEDICINE","trackingMode":"BATCH",
                 "sellingPrice":500,"costPrice":200,"taxCategory":"EXEMPT"}
                """)
            .expect(201)
            .string("$.data.uid");
    till.post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"B-SE1","expiryDate":"%s","quantity":10,
             "unitCost":200}
            """
                .formatted(product, LocalDate.now().plusYears(2)))
        .expect(201);

    // The reactions' queue is full: the sale's reactions are refused (ASYNC_REJECTED).
    CountDownLatch release = new CountDownLatch(1);
    fill(release);
    String saleUid;
    try {
      saleUid =
          till.post(
                  "/api/v1/sales",
                  """
                  {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":1}],
                   "payments":[{"method":"CASH","amount":500}]}
                  """
                      .formatted(UUID.randomUUID(), product))
              .expect(201)
              .string("$.data.uid");
      assertThat(ledgerPublication(saleUid).get("completion_date")).isNull();

      // The job claims it while the queue is still full: refused again, it stays RESUBMITTED.
      Thread.sleep(1_100);
      String claimed = saleUid;
      eventually(
          () -> {
            resubmit();
            return "RESUBMITTED".equals(ledgerPublication(claimed).get("status"));
          });
      assertThat(journalEntries(tenantUid, saleUid)).isZero();
    } finally {
      release.countDown();
    }
    // The health notices the missing posting.
    Thread.sleep(2_100);
    assertThat(ledgerHealth()).isEqualTo(Status.DOWN);

    // The queue has room again. Once the claim is stale it is FAILED, and the next run posts it.
    String sale = saleUid;
    eventually(
        () -> {
          resubmit();
          return journalEntries(tenantUid, sale) == 1
              && "COMPLETED".equals(ledgerPublication(sale).get("status"));
        });
    assertThat(ledgerPublication(saleUid).get("completion_date")).isNotNull();

    // Another run adds nothing: the journal posts each source once.
    resubmit();
    Thread.sleep(500);
    assertThat(journalEntries(tenantUid, saleUid)).isEqualTo(1);
    eventually(
        () -> {
          resubmit();
          return ledgerHealth() == Status.UP;
        });

    // The production settings carry the window over to Spring Modulith's staleness monitor.
    assertThat(environment.getProperty("spring.modulith.events.staleness.resubmitted"))
        .isEqualTo("PT5S");
    assertThat(environment.getProperty("spring.modulith.events.staleness.processing"))
        .isEqualTo("PT5S");
    assertThat(environment.getProperty("spring.modulith.events.staleness.check-interval"))
        .isEqualTo("PT1S");
  }

  /**
   * Blocks every thread and fills the queue, until a further task is refused. The threads may still
   * be busy with the set-up's own reactions: the queue is topped up once they run blocked tasks.
   */
  private void fill(CountDownLatch release) {
    AtomicInteger running = new AtomicInteger();
    Runnable blocked =
        () -> {
          running.incrementAndGet();
          try {
            release.await(60, TimeUnit.SECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        };
    topUp(blocked);
    eventually(() -> running.get() >= reactions.getMaxPoolSize());
    topUp(blocked);
  }

  private void topUp(Runnable blocked) {
    for (int i = 0; i < 1_000; i++) {
      try {
        reactions.getThreadPoolExecutor().execute(blocked);
      } catch (RejectedExecutionException full) {
        return;
      }
    }
    throw new AssertionError("the reactions' queue never filled");
  }

  private Map<String, Object> ledgerPublication(String saleUid) {
    return new JdbcTemplate(dataSource)
        .queryForMap(
            "select status, completion_date, completion_attempts from platform.event_publication"
                + " where listener_id like ? and serialized_event like ?",
            LEDGER_LISTENER,
            "%\"saleUid\":\"" + saleUid + "\"%");
  }

  private Status ledgerHealth() {
    return context.getBean("ledger", HealthIndicator.class).health().getStatus();
  }

  /** The journal entries of a source, read as the owner in the pharmacy's scope. */
  private long journalEntries(String tenantUid, String sourceUid) {
    try (Connection c = DriverManager.getConnection(url, owner, ownerPassword)) {
      c.setAutoCommit(false);
      try (PreparedStatement scope =
          c.prepareStatement("select set_config('pharmacy.tenant_uid', ?, true)")) {
        scope.setString(1, tenantUid);
        try (ResultSet ignored = scope.executeQuery()) {
          // scoped
        }
      }
      try (PreparedStatement count =
          c.prepareStatement(
              "select count(*) from finance.journal_entries where source_uid = ?::uuid")) {
        count.setString(1, sourceUid);
        try (ResultSet rows = count.executeQuery()) {
          rows.next();
          long found = rows.getLong(1);
          c.commit();
          return found;
        }
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  /** One run of the event-resubmission job, as the schedule starts it. */
  private void resubmit() {
    try {
      Object target =
          AopTestUtils.getUltimateTargetObject(context.getBean("eventResubmissionSchedule"));
      Method method = target.getClass().getDeclaredMethod("resubmit");
      method.setAccessible(true);
      method.invoke(target);
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
