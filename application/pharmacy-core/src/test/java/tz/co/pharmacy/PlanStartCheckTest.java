package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.AopTestUtils;
import tz.co.pharmacy.platform.persistence.jobs.JobRuns;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * A pricing plan is re-checked on its start date (the owner's decision of 6 Dec 2026, api#151). A
 * plan saved to start later is not judged when it is saved; on its first day the daily job ({@code
 * plan-start-check}) judges it against the Normal prices of that day and, when its prices need a
 * manager's DEEP_PRICE approval then, holds it: sales do not use it, the managers are told, and a
 * manager who works at every branch releases it (or a save passing the deep-price check does).
 */
class PlanStartCheckTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Mnazi#2026x-strong";
  private static final String STAFF_PASSWORD = "Pharm#2026x-strong";
  private static final ZoneId DAR = ZoneId.of("Africa/Dar_es_Salaam");

  @Autowired DataSource dataSource;
  @Autowired ApplicationContext context;
  @Autowired JobRuns jobRuns;

  private Api anonymous;
  private Api admin;
  private Api tenantWide;
  private Api atArusha;
  private Api cashier;
  private String arushaLogin;
  private String tenantUid;
  private String adminEmail;
  private String insulin;
  private String clinic;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "PS" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenantUid =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Starts %s","legalName":"Starts %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"KKO","name":"Kariakoo"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(adminEmail, ADMIN_PASSWORD)).in(tenantUid, null);
    String kariakoo =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    String arusha =
        admin
            .post("/api/v1/branches", "{\"code\":\"ARU\",\"name\":\"Arusha\"}")
            .expect(201)
            .string("$.data.uid");
    String managerLogin =
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", STAFF_PASSWORD).signIn();
    Api managerSession = anonymous.as(anonymous.signIn(managerLogin, STAFF_PASSWORD));
    tenantWide = managerSession.in(tenantUid, null);
    atArusha = managerSession.in(tenantUid, arusha);
    arushaLogin =
        Staff.login(admin, anonymous, "Arusha Manager", "BRANCH_MANAGER", STAFF_PASSWORD, arusha)
            .signIn();
    Staff.Login till = Staff.login(admin, anonymous, "Till", "CASHIER", STAFF_PASSWORD);
    cashier = anonymous.as(anonymous.signIn(till.signIn(), STAFF_PASSWORD)).in(tenantUid, kariakoo);
    insulin =
        admin
            .post(
                "/api/v1/products",
                """
                {"name":"Insulin pen","genericName":"Insulin","dosageForm":"INJECTION",
                 "schedule":"OTC","sellingPrice":60000,"costPrice":30000,"taxRatePercent":0}
                """)
            .expect(201)
            .string("$.data.uid");
    clinic =
        admin
            .post(
                "/api/v1/customers",
                "{\"name\":\"City Clinic\",\"phone\":\"+255700300480\",\"type\":\"WHOLESALE\"}")
            .expect(201)
            .string("$.data.uid");
  }

  @Test
  @DisplayName(
      "api#151: a plan saved to start later, made deep by a Normal raise before its start, is held"
          + " on its first day: sales do not use it, managers are told; a one-branch manager's"
          + " approval does not release it, an every-branch one does; a save with approval also"
          + " releases; a plan still within the maximum is not held")
  void heldOnItsFirstDay() {
    LocalDate tomorrow = LocalDate.now(DAR).plusDays(1);
    String plan =
        """
        {"name":"%s","customerType":"%s","validFrom":"%s",
         "items":[{"productUid":"%s","minQuantity":1,"price":%d}]}
        """;
    // Saved to start tomorrow, within the maximum discount (10%) of Normal 60000: no approval.
    String wholesale =
        tenantWide
            .post(
                "/api/v1/price-lists",
                plan.formatted("Wholesale", "WHOLESALE", tomorrow, insulin, 55_000))
            .expect(201)
            .string("$.data.uid");
    String hospital =
        tenantWide
            .post(
                "/api/v1/price-lists",
                plan.formatted("Hospital", "HOSPITAL", tomorrow, insulin, 54_000))
            .expect(201)
            .string("$.data.uid");
    String retail =
        tenantWide
            .post(
                "/api/v1/price-lists",
                plan.formatted("Retail", "RETAIL", tomorrow, insulin, 65_000))
            .expect(201)
            .string("$.data.uid");
    assertThat(startCheckOn(wholesale)).isEqualTo(tomorrow);

    // A Normal raise before the start: plans out of their dates do not hold it back, so 55000
    // ends up 16.67% below the new Normal of 66000 without anyone approving it.
    tenantWide
        .put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":66000}")
        .expect(200);

    // The day arrives (the plans' dates are moved back a day), and the job runs.
    for (String uid : List.of(wholesale, hospital, retail)) {
      startTomorrowIsToday(uid);
    }
    String quote =
        """
        {"customerUid":"%s",%s"lines":[{"productUid":"%s","quantity":1}]}
        """;
    // api#155: until the job has checked it, a plan on its first day does not price sales (the
    // clinic gets Normal, not the unapproved 55000), and is not offered as the default plan.
    Response unchecked = cashier.post("/api/v1/pos/prices", quote.formatted(clinic, "", insulin));
    assertThat(unchecked.expect(200).string("$.data[0].source")).isEqualTo("RETAIL");
    assertThat(unchecked.read("$.data[0].unitPrice", Double.class)).isEqualTo(66_000.0);
    assertThat(
            cashier
                .get("/api/v1/pos/price-plans?customerUid=" + clinic)
                .expect(200)
                .string("$.data.defaultPlan.name"))
        .isEqualTo("Normal Sale");
    // api#158: saving it unchanged in that window does not let it skip the check: its deep price
    // is judged as for a plan switched on now, even for the owner.
    Response resave =
        tenantWide.put(
            "/api/v1/price-lists/" + wholesale,
            plan.formatted("Wholesale", "WHOLESALE", LocalDate.now(DAR), insulin, 55_000));
    assertThat(resave.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(startCheckOn(wholesale)).isEqualTo(LocalDate.now(DAR));
    // The till's picker lists it, flagged: it does not price sales until checked.
    assertThat(planFlag(wholesale, "available")).isEqualTo(false);
    assertThat(planFlag(wholesale, "unavailableReason")).isEqualTo("STARTING");
    Api.eventually(
        () -> {
          runJob();
          return heldAt(wholesale) != null && heldAt(hospital) != null;
        });
    Response held = admin.get("/api/v1/price-lists/" + wholesale).expect(200);
    assertThat(held.string("$.data.heldReason"))
        .contains("Insulin pen")
        .contains("55000.00, 16.67%")
        .contains("A manager must approve it");
    assertThat(
            admin
                .get("/api/v1/pricing-plans/cards")
                .expect(200)
                .read("$.data[?(@.uid == '" + wholesale + "')].heldAt", List.class))
        .doesNotContainNull()
        .hasSize(1);
    // Within the maximum at the new Normal (65000 is 1.52% below 66000): not held, start checked.
    assertThat(heldAt(retail)).isNull();
    assertThat(startCheckOn(retail)).isNull();
    assertThat(
            jobRuns.statuses().stream()
                .filter(s -> s.job().equals("plan-start-check"))
                .findFirst()
                .orElseThrow()
                .lastRun())
        .isNotNull();

    // The managers are told.
    Api.eventually(
        () ->
            admin
                .get("/api/v1/notifications")
                .expect(200)
                .json()
                .<List<String>>read("$.data.items[*].title")
                .contains("Pricing plan held: Wholesale"));

    // Sales do not use it: the clinic (wholesale) is priced at Normal, even when the held plan is
    // asked for by name.
    Response normal = cashier.post("/api/v1/pos/prices", quote.formatted(clinic, "", insulin));
    assertThat(normal.expect(200).string("$.data[0].source")).isEqualTo("RETAIL");
    assertThat(normal.read("$.data[0].unitPrice", Double.class)).isEqualTo(66_000.0);
    Response asked =
        cashier.post(
            "/api/v1/pos/prices",
            quote.formatted(clinic, "\"pricePlan\":\"" + wholesale + "\",", insulin));
    assertThat(asked.expect(200).read("$.data[0].unitPrice", Double.class)).isEqualTo(66_000.0);
    assertThat(
            cashier
                .get("/api/v1/pos/price-plans?customerUid=" + clinic)
                .expect(200)
                .string("$.data.defaultPlan.name"))
        .isEqualTo("Normal Sale");
    // The till's picker lists it flagged as held, so a cashier cannot pick it unknowingly.
    assertThat(planFlag(wholesale, "available")).isEqualTo(false);
    assertThat(planFlag(wholesale, "unavailableReason")).isEqualTo("HELD");
    assertThat(planFlag(retail, "available")).isEqualTo(true);
    assertThat(planFlag(retail, "unavailableReason")).isNull();

    // A held plan does not hold back a Normal raise either (QA-PRICE-3 leaves it out): its
    // release judges its prices again, against the Normal of that moment.
    tenantWide
        .put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":67000}")
        .expect(200);

    // Release: the approval a save would ask for, at the same reference.
    String release = "/api/v1/pricing-plans/" + wholesale + "/release";
    Response needs = atArusha.post(release, null);
    assertThat(needs.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(needs.string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(needs.string("$.reference"))
        .startsWith("Wholesale: Insulin pen (")
        .contains("55000.00, 17.92%");
    assertThat(money(needs, "$.amount")).isEqualTo(17.92);
    // A manager of Arusha alone may not approve it: it applies at every branch (api#149).
    Response refused =
        atArusha.post(
            release, null, "X-Approval", approve(atArusha, needs, arushaLogin, STAFF_PASSWORD));
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(heldAt(wholesale)).isNotNull();
    // The owner (every branch) approves: released, and audited.
    Response released =
        atArusha.post(
            release, null, "X-Approval", approve(atArusha, needs, adminEmail, ADMIN_PASSWORD));
    assertThat(released.expect(200).optional("$.data.heldAt")).isNull();
    assertThat(heldAt(wholesale)).isNull();
    assertThat(
            admin
                .get("/api/v1/audit?action=PRICE_PLAN_RELEASED&entityUid=" + wholesale)
                .expect(200)
                .json()
                .<List<Object>>read("$.data.items"))
        .hasSize(1);
    // Now it prices the clinic's sales; a second release finds nothing held.
    Response priced = cashier.post("/api/v1/pos/prices", quote.formatted(clinic, "", insulin));
    assertThat(priced.expect(200).string("$.data[0].source")).isEqualTo("LIST");
    assertThat(priced.read("$.data[0].unitPrice", Double.class)).isEqualTo(55_000.0);
    assertThat(planFlag(wholesale, "available")).isEqualTo(true);
    assertThat(tenantWide.post(release, null).expect(409).string("$.reason"))
        .isEqualTo("price_plan_not_held");

    // The other held plan, saved again: every price counts, so it asks; approved, it is released.
    String body = plan.formatted("Hospital", "HOSPITAL", LocalDate.now(DAR), insulin, 54_000);
    Response save = tenantWide.put("/api/v1/price-lists/" + hospital, body);
    assertThat(save.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    Response saved =
        tenantWide.put(
            "/api/v1/price-lists/" + hospital,
            body,
            "X-Approval",
            approve(tenantWide, save, adminEmail, ADMIN_PASSWORD));
    assertThat(saved.expect(200).optional("$.data.heldAt")).isNull();
    assertThat(heldAt(hospital)).isNull();
  }

  // ------------------------------------------------------------------ helpers

  /** Drives the job the way JobRunsTest does: its scheduled method, on the bean's target. */
  /** A field of the plan {@code uid} as the till's picker lists it (null when absent). */
  private Object planFlag(String uid, String field) {
    List<Object> values =
        cashier
            .get("/api/v1/pos/price-plans?customerUid=" + clinic)
            .expect(200)
            .json()
            .read("$.data.plans[?(@.uid == '" + uid + "')]." + field);
    assertThat(values).hasSize(1);
    return values.get(0);
  }

  private void runJob() {
    try {
      Object target = AopTestUtils.getUltimateTargetObject(context.getBean("planStartSchedule"));
      Method check = target.getClass().getDeclaredMethod("check");
      check.setAccessible(true);
      check.invoke(target);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The plan's dates and start check moved back a day: its start (tomorrow) is today. */
  private void startTomorrowIsToday(String plan) {
    inTenant(
        "update catalogue.price_lists set valid_from = valid_from - 1,"
            + " start_check_on = start_check_on - 1 where uid = ?::uuid",
        plan,
        false);
  }

  private Object heldAt(String plan) {
    return inTenant("select held_at from catalogue.price_lists where uid = ?::uuid", plan, true);
  }

  private LocalDate startCheckOn(String plan) {
    Object on =
        inTenant(
            "select start_check_on from catalogue.price_lists where uid = ?::uuid", plan, true);
    return on == null ? null : ((java.sql.Date) on).toLocalDate();
  }

  private Object inTenant(String sql, String plan, boolean query) {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement scope =
          connection.prepareStatement("select set_config('pharmacy.tenant_uid', ?, true)")) {
        scope.setString(1, tenantUid);
        scope.execute();
      }
      Object out = null;
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, plan);
        if (query) {
          try (ResultSet rows = statement.executeQuery()) {
            out = rows.next() ? rows.getObject(1) : null;
          }
        } else {
          assertThat(statement.executeUpdate()).isEqualTo(1);
        }
      }
      connection.commit();
      return out;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** {@code login} approves, on the screen of {@code at}, what {@code refused} asked for. */
  private static String approve(Api at, Response refused, String login, String password) {
    return at.post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(
                    refused.string("$.action"),
                    money(refused, "$.amount"),
                    refused.string("$.reference"),
                    login,
                    password))
        .expect(201)
        .string("$.data.token");
  }

  private static double money(Response response, String path) {
    Object value = response.json().read(path);
    return value instanceof Number number
        ? number.doubleValue()
        : Double.parseDouble((String) value);
  }
}
