package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tz.co.pharmacy.modules.fx.ports.outbound.RateProvider;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * The owner's decision of 6 Dec 2026 (api#151): an automatic exchange-rate refresh that moves a
 * rate more than 20% from the rate in use is held, not used. The old rate stays in use, the new one
 * is kept as pending (audited) and the managers are told; a manager accepts it (only then is it
 * used) or rejects it. A later refresh within 20% of the rate in use clears it; one still past 20%
 * replaces it. A manual rate within 20% of the held one clears it too.
 */
@TestPropertySource(properties = "pharmacy.integrations.fx.provider=test-feed")
@Import(FxRateHoldTest.Feed.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FxRateHoldTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Mnazi#2026x-strong";
  private static final String STAFF_PASSWORD = "Mtende#2026x-strong";
  private static final ZoneId DAR = ZoneId.of("Africa/Dar_es_Salaam");

  /** USD per 1 TZS, as the feed answers; the refresh stores TZS per 1 USD. */
  static final AtomicReference<BigDecimal> USD_PER_TZS = new AtomicReference<>();

  /** A rate provider answering whatever the test set. */
  @TestConfiguration
  static class Feed {
    @Bean
    RateProvider testFeed() {
      return new RateProvider() {
        @Override
        public String name() {
          return "TEST_FEED";
        }

        @Override
        public Map<String, BigDecimal> latest(String base, Set<String> quotes) {
          BigDecimal usd = USD_PER_TZS.get();
          return usd == null || !quotes.contains("USD") ? Map.of() : Map.of("USD", usd);
        }
      };
    }
  }

  private Api admin;
  private Api manager;
  private Api accountant;

  @BeforeEach
  void pharmacy() {
    USD_PER_TZS.set(null);
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "FH" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Fx %s","legalName":"Fx %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, email, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(email, ADMIN_PASSWORD)).in(tenant, null);
    String hq =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    admin.put("/api/v1/settings", "{\"acceptedCurrencies\":[\"TZS\",\"USD\"]}").expect(200);
    manager = member(anonymous, tenant, "Juma Manager", "BRANCH_MANAGER", hq);
    accountant = member(anonymous, tenant, "Rehema Accountant", "ACCOUNTANT", hq);
    // The rate in use: 2500 TZS per USD, since yesterday.
    manager
        .post(
            "/api/v1/fx/rates",
            "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":2500,\"effectiveOn\":\"%s\"}"
                .formatted(LocalDate.now(DAR).minusDays(1)))
        .expect(201);
  }

  @Test
  @DisplayName("a refresh past 20% is held, not used; managers are told; a manager accepts it")
  void heldThenAccepted() {
    feed("3125"); // 25% up
    assertThat(refresh(manager)).isEmpty();
    assertThat(latestUsd()).isEqualTo(2500.0);

    Response pending = manager.get("/api/v1/fx/rates/pending").expect(200);
    assertThat(pending.read("$.data.length()", Integer.class)).isEqualTo(1);
    assertThat(pending.string("$.data[0].base")).isEqualTo("USD");
    assertThat(pending.string("$.data[0].quote")).isEqualTo("TZS");
    assertThat(pending.read("$.data[0].rate", Double.class)).isEqualTo(3125.0);
    assertThat(pending.read("$.data[0].previousRate", Double.class)).isEqualTo(2500.0);
    assertThat(pending.read("$.data[0].changePercent", Double.class)).isEqualTo(25.0);
    assertThat(pending.read("$.data[0].maxChangePercent", Double.class)).isEqualTo(20.0);
    assertThat(pending.string("$.data[0].status")).isEqualTo("PENDING");
    assertThat(pending.string("$.data[0].source")).isEqualTo("TEST_FEED");
    assertThat(pending.string("$.data[0].arrivedAt")).isNotBlank();
    String uid = pending.string("$.data[0].uid");
    assertThat(admin.get("/api/v1/audit?action=EXCHANGE_RATE_HELD&limit=10").expect(200).body())
        .contains("3125")
        .contains("2500");

    // The managers who may accept it are told, in-app; an accountant (no approvals.grant) is not.
    eventually(() -> heldNotices(manager) == 1);
    eventually(() -> heldNotices(admin) == 1);
    assertThat(heldNotices(accountant)).isZero();

    // The same rate again changes nothing.
    assertThat(refresh(manager)).isEmpty();
    assertThat(manager.get("/api/v1/fx/rates/pending").expect(200).string("$.data[0].uid"))
        .isEqualTo(uid);

    // Only a manager accepts: finance.manage alone (the accountant) is not enough.
    accountant.post("/api/v1/fx/rates/pending/" + uid + "/accept", "{}").expect(403);
    accountant.get("/api/v1/fx/rates/pending").expect(200);

    Response accepted = manager.post("/api/v1/fx/rates/pending/" + uid + "/accept", "{}");
    assertThat(accepted.expect(200).read("$.data.rate", Double.class)).isEqualTo(3125.0);
    assertThat(accepted.string("$.data.source")).isEqualTo("TEST_FEED");
    assertThat(latestUsd()).isEqualTo(3125.0);
    assertThat(
            manager
                .get("/api/v1/fx/rates/pending")
                .expect(200)
                .read("$.data.length()", Integer.class))
        .isZero();
    assertThat(admin.get("/api/v1/audit?action=EXCHANGE_RATE_ACCEPTED&limit=10").expect(200).body())
        .contains("3125");

    Response again = manager.post("/api/v1/fx/rates/pending/" + uid + "/accept", "{}");
    assertThat(again.expect(409).string("$.reason")).isEqualTo("pending_rate_settled");
    assertThat(again.string("$.outcome")).isEqualTo("ACCEPTED");
    Response unknown =
        manager.post("/api/v1/fx/rates/pending/" + UUID.randomUUID() + "/accept", "{}");
    assertThat(unknown.expect(404).string("$.reason")).isEqualTo("pending_rate_not_found");
  }

  @Test
  @DisplayName("a later refresh past 20% replaces the held rate; a rejected one is never used")
  void replacedThenRejected() {
    feed("3125");
    refresh(manager);
    String first = manager.get("/api/v1/fx/rates/pending").expect(200).string("$.data[0].uid");

    feed("4000"); // 60% up: still past the limit, so it replaces the held rate
    assertThat(refresh(manager)).isEmpty();
    Response pending = manager.get("/api/v1/fx/rates/pending").expect(200);
    assertThat(pending.read("$.data.length()", Integer.class)).isEqualTo(1);
    String second = pending.string("$.data[0].uid");
    assertThat(second).isNotEqualTo(first);
    assertThat(pending.read("$.data[0].rate", Double.class)).isEqualTo(4000.0);
    // api#156: the second held rate is announced too, within the same 24 hours.
    eventually(() -> heldNotices(manager) == 2);
    Response replaced = manager.post("/api/v1/fx/rates/pending/" + first + "/accept", "{}");
    assertThat(replaced.expect(409).string("$.outcome")).isEqualTo("REPLACED");

    Response rejected = manager.post("/api/v1/fx/rates/pending/" + second + "/reject", "{}");
    assertThat(rejected.expect(200).string("$.data.status")).isEqualTo("REJECTED");
    assertThat(rejected.string("$.data.decidedBy")).isNotBlank();
    assertThat(rejected.string("$.data.decidedAt")).isNotBlank();
    assertThat(latestUsd()).isEqualTo(2500.0);
    assertThat(
            manager
                .get("/api/v1/fx/rates/pending")
                .expect(200)
                .read("$.data.length()", Integer.class))
        .isZero();
    assertThat(admin.get("/api/v1/audit?action=EXCHANGE_RATE_REJECTED&limit=10").expect(200).body())
        .contains("4000");
    manager.post("/api/v1/fx/rates/pending/" + second + "/accept", "{}").expect(409);
  }

  @Test
  @DisplayName("a later refresh within 20% of the rate in use clears the held rate and is used")
  void clearedByRefreshWithinTheLimit() {
    feed("3125");
    refresh(manager);
    assertThat(
            manager
                .get("/api/v1/fx/rates/pending")
                .expect(200)
                .read("$.data.length()", Integer.class))
        .isEqualTo(1);

    feed("2560"); // 2.4% from the rate in use
    List<?> saved = refresh(manager);
    assertThat(saved).hasSize(1);
    assertThat(latestUsd()).isEqualTo(2560.0);
    assertThat(
            manager
                .get("/api/v1/fx/rates/pending")
                .expect(200)
                .read("$.data.length()", Integer.class))
        .isZero();
    assertThat(
            admin
                .get("/api/v1/audit?action=EXCHANGE_RATE_HOLD_CLEARED&limit=10")
                .expect(200)
                .body())
        .contains("3125");
  }

  @Test
  @DisplayName("a manual rate within 20% of the held rate clears it")
  void clearedByAManualRate() {
    feed("3125");
    refresh(manager);
    // 3000 is 20% from 2500 (allowed by hand) and 4% from the held 3125.
    manager
        .post(
            "/api/v1/fx/rates",
            "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":3000,\"effectiveOn\":\"%s\"}"
                .formatted(LocalDate.now(DAR)))
        .expect(201);
    assertThat(latestUsd()).isEqualTo(3000.0);
    assertThat(
            manager
                .get("/api/v1/fx/rates/pending")
                .expect(200)
                .read("$.data.length()", Integer.class))
        .isZero();
  }

  @Test
  @DisplayName(
      "QA-FX-3 (api#153): on one day the rate decided last is in use: a manual rate after a"
          + " refresh, then an accepted held rate; an unchanged refresh does not undo a manual rate")
  void theRateDecidedLastIsInUse() {
    String today = LocalDate.now(DAR).toString();
    // Rates whose reciprocals the test feed holds exactly (1/2600 has none). A refresh within
    // 20% stores the provider's rate of the day and uses it.
    feed("2560");
    assertThat(refresh(manager)).hasSize(1);
    assertThat(latestUsd()).isEqualTo(2560.0);
    // A manager's rate of the same day, saved after it, is in use.
    manager
        .post(
            "/api/v1/fx/rates",
            "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":2700,\"effectiveOn\":\"%s\"}"
                .formatted(today))
        .expect(201);
    assertThat(latestUsd()).isEqualTo(2700.0);
    // The provider's same rate again changes nothing: the manager's rate stays in use.
    refresh(manager);
    assertThat(latestUsd()).isEqualTo(2700.0);

    // A refresh past 20% of 2700 is held; accepted, it is in use from now on (it rewrites the
    // provider's row of the day, older than the manager's).
    feed("4000");
    assertThat(refresh(manager)).isEmpty();
    String uid = manager.get("/api/v1/fx/rates/pending").expect(200).string("$.data[0].uid");
    manager.post("/api/v1/fx/rates/pending/" + uid + "/accept", "{}").expect(200);
    assertThat(latestUsd()).isEqualTo(4000.0);
    // …and the next refresh of that rate is not held again.
    refresh(manager);
    assertThat(
            manager
                .get("/api/v1/fx/rates/pending")
                .expect(200)
                .read("$.data.length()", Integer.class))
        .isZero();
    assertThat(latestUsd()).isEqualTo(4000.0);
  }

  @Test
  @DisplayName(
      "api#153 (retest): a manager's rate recorded again at the same value, after a refresh"
          + " changed the rate in use, is in use again")
  void aRepeatedManualRateIsInUse() {
    String manual =
        "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":2700,\"effectiveOn\":\"%s\"}"
            .formatted(LocalDate.now(DAR));
    feed("2560");
    refresh(manager);
    manager.post("/api/v1/fx/rates", manual).expect(201);
    assertThat(latestUsd()).isEqualTo(2700.0);
    // The provider's new rate of the day (within 20%) is in use…
    feed("2500");
    refresh(manager);
    assertThat(latestUsd()).isEqualTo(2500.0);
    // …until the manager records 2700 again: the same value, but the newest decision.
    manager.post("/api/v1/fx/rates", manual).expect(201);
    assertThat(latestUsd()).isEqualTo(2700.0);
  }

  @Test
  @DisplayName(
      "QA-FX-6 (api#159): a rate against the pharmacy's currency is recorded foreign → base only;"
          + " the inverse direction is refused, so the pair keeps one row per source and day")
  void theInverseDirectionIsRefused() {
    String today = LocalDate.now(DAR).toString();
    // The refresh stores the provider's rate as USD/TZS, and it is in use.
    feed("2560");
    assertThat(refresh(manager)).hasSize(1);
    assertThat(latestUsd()).isEqualTo(2560.0);

    // TZS/USD 0.0004 (1/2500) the same day: refused, not saved, the provider's rate stays in use.
    Response inverse =
        manager.post(
            "/api/v1/fx/rates",
            "{\"base\":\"TZS\",\"quote\":\"USD\",\"rate\":0.0004,\"effectiveOn\":\"%s\"}"
                .formatted(today));
    assertThat(inverse.expect(422).string("$.reason")).isEqualTo("rate_direction");
    assertThat(inverse.string("$.field")).isEqualTo("base");
    assertThat(inverse.string("$.expectedBase")).isEqualTo("USD");
    assertThat(inverse.string("$.expectedQuote")).isEqualTo("TZS");
    assertThat(latestUsd()).isEqualTo(2560.0);
    List<String> bases =
        admin
            .get("/api/v1/fx/rates?quote=USD&limit=50")
            .expect(200)
            .read("$.data.items[*].base", List.class);
    assertThat(bases).isNotEmpty().containsOnly("USD");

    // The same rate the way the refresh stores it is recorded and, decided last, in use.
    manager
        .post(
            "/api/v1/fx/rates",
            "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":2500,\"effectiveOn\":\"%s\"}"
                .formatted(today))
        .expect(201);
    assertThat(latestUsd()).isEqualTo(2500.0);
    // The inverse lookup still answers from the one row.
    assertThat(
            admin
                .get("/api/v1/fx/rates/latest?base=TZS&quote=USD")
                .expect(200)
                .read("$.data.rate", Double.class))
        .isEqualTo(0.0004);
  }

  // ------------------------------------------------------------------ helpers

  private static void feed(String tzsPerUsd) {
    USD_PER_TZS.set(BigDecimal.ONE.divide(new BigDecimal(tzsPerUsd)));
  }

  private static List<?> refresh(Api at) {
    return at.post("/api/v1/fx/rates/refresh", "{}").expect(200).read("$.data", List.class);
  }

  private double latestUsd() {
    return admin
        .get("/api/v1/fx/rates/latest?base=USD&quote=TZS")
        .expect(200)
        .read("$.data.rate", Double.class);
  }

  private static long heldNotices(Api at) {
    List<String> titles =
        at.get("/api/v1/notifications?limit=100")
            .expect(200)
            .read("$.data.items[*].title", List.class);
    return titles.stream().filter("Exchange rate held: USD/TZS"::equals).count();
  }

  private Api member(Api anonymous, String tenant, String name, String role, String branch) {
    Staff.Login login = Staff.login(admin, anonymous, name, role, STAFF_PASSWORD, branch);
    return anonymous.as(anonymous.signIn(login.signIn(), STAFF_PASSWORD)).in(tenant, branch);
  }
}
