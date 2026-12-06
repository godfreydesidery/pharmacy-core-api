package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * The defects of 29 Nov 2026 that need production's limits rather than the test suite's: the
 * per-address sign-in budget (QA-AUTH-6) and the subscription lifecycle's real date (QA-BILL-1 to
 * QA-BILL-3).
 */
@TestPropertySource(
    properties = {
      "pharmacy.edge.auth-requests-per-minute=5",
      "pharmacy.subscriptions.future-runs=false",
      // Small, so an upload over the limit is read whole (as a proxy in front would) and answered.
      "spring.servlet.multipart.max-file-size=64KB",
      "spring.servlet.multipart.max-request-size=96KB"
    })
class QaRegressionLimitsTest extends IntegrationTest {

  @Autowired DataSource dataSource;

  @Test
  @DisplayName("QA-AUTH-6: the app's activity pings do not use up an address's sign-in budget")
  void activityPingsDoNotUseTheSignInBudget() {
    Api anonymous = api();
    Response signedIn =
        anonymous
            .post(
                "/api/v1/auth/sign-in",
                "{\"email\":\"root@test.local\",\"password\":\"Root#Test2026\"}",
                "X-Real-IP",
                "41.59.30.30")
            .expect(201);
    Api tab = anonymous.as(signedIn.string("$.data.token"));
    for (int i = 0; i < 12; i++) {
      Response ping = tab.post("/api/v1/auth/activity", "{}", "X-Real-IP", "41.59.30.30");
      assertThat(ping.status()).as("ping " + i).isLessThan(300);
    }
    // A colleague at the same connection still signs in.
    anonymous
        .post(
            "/api/v1/auth/sign-in",
            "{\"email\":\"root@test.local\",\"password\":\"Root#Test2026\"}",
            "X-Real-IP",
            "41.59.30.30")
        .expect(201);
  }

  @Test
  @DisplayName(
      "QA-AUTH-10 (#124): behind a trusted proxy (loopback is one by default) the client is the"
          + " address it names, each with its own budget")
  void trustedProxyNamesTheClient() {
    Api anonymous = api();
    String prefix = "41.61." + (int) (Math.random() * 200 + 1) + ".";
    String body = "{\"email\":\"nobody-proxy@example.com\"}";
    // Five a minute per address: eight addresses send one each, and none is limited.
    for (int i = 1; i <= 8; i++) {
      assertThat(
              anonymous.post("/api/v1/auth/password-reset", body, "X-Real-IP", prefix + i).status())
          .as("address " + i)
          .isEqualTo(202);
    }
    // One address: its sixth in the minute is refused.
    String one = prefix + "100";
    for (int i = 0; i < 5; i++) {
      anonymous.post("/api/v1/auth/password-reset", body, "X-Real-IP", one).expect(202);
    }
    anonymous.post("/api/v1/auth/password-reset", body, "X-Real-IP", one).expect(429);
    // Without X-Real-IP, X-Forwarded-For read from the right: a hop the client wrote on the left
    // changes nothing, the address our edge appended is the one counted.
    assertThat(
            anonymous
                .post("/api/v1/auth/password-reset", body, "X-Forwarded-For", "8.8.8.8, " + one)
                .status())
        .isEqualTo(429);
  }

  @Test
  @DisplayName("QA-FILES-1: an upload over the size limit is 413 file_too_large, not a 500")
  void uploadOverTheLimitIs413() {
    Api anonymous = api();
    Api root =
        anonymous.as(
            anonymous
                .post(
                    "/api/v1/auth/sign-in",
                    "{\"email\":\"root@test.local\",\"password\":\"Root#Test2026\"}",
                    "X-Real-IP",
                    "41.59.50.50")
                .expect(201)
                .string("$.data.token"));
    byte[] big = new byte[200 * 1024];
    byte[] pdf = "%PDF-1.4\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(pdf, 0, big, 0, pdf.length);
    Response tooLarge =
        root.upload("/api/v1/files?ownerType=PLATFORM", "big.pdf", "application/pdf", big);
    assertThat(tooLarge.expect(413).string("$.reason")).isEqualTo("file_too_large");
  }

  @Test
  @DisplayName("QA-BILL-1 to 3: the lifecycle runs as of today; a payment states its amount")
  void subscriptionRunsAndPaymentsAreChecked() {
    Api anonymous = api();
    String rootToken =
        anonymous
            .post(
                "/api/v1/auth/sign-in",
                "{\"email\":\"root@test.local\",\"password\":\"Root#Test2026\"}",
                "X-Real-IP",
                "41.59.40.40")
            .expect(201)
            .string("$.data.token");
    Api root = anonymous.as(rootToken);
    String code = "QB" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Billing %s","legalName":"Billing %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s@test.local","password":"Admin#2026x-strong"}}
                """
                    .formatted(code, code, code, code.toLowerCase()))
            .expect(201)
            .string("$.data.uid");

    // A run as of a future day is refused: it would invoice early and suspend pharmacies.
    Response future =
        root.post(
            "/api/v1/platform/subscriptions/run",
            "{\"asOf\":\"%s\",\"tenantUid\":\"%s\"}"
                .formatted(LocalDate.now().plusYears(5), tenant));
    assertThat(future.expect(422).string("$.reason")).isEqualTo("as_of_in_future");

    // The trial ends in three days: today's run issues the invoice.
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.execute(
        (org.springframework.jdbc.core.ConnectionCallback<Void>)
            connection -> {
              try (var scope =
                  connection.prepareStatement(
                      "select set_config('pharmacy.tenant_uid', ?, false)")) {
                scope.setString(1, tenant);
                scope.execute();
              }
              try (var update =
                  connection.prepareStatement(
                      "update tenancy.subscriptions set trial_ends = current_date + 3,"
                          + " period_end = current_date + 3"
                          + " where tenant_uid = ?::uuid")) {
                update.setString(1, tenant);
                assertThat(update.executeUpdate()).isEqualTo(1);
              }
              try (var reset =
                  connection.prepareStatement(
                      "select set_config('pharmacy.tenant_uid', '', false)")) {
                reset.execute();
              }
              return null;
            });
    root.post("/api/v1/platform/subscriptions/run", "{\"tenantUid\":\"%s\"}".formatted(tenant))
        .expect(200);
    Response sub = root.get("/api/v1/platform/tenants/" + tenant + "/subscription").expect(200);
    String invoice = sub.string("$.data.invoices[0].uid");
    double amount = sub.read("$.data.invoices[0].amount", Double.class);
    String pay = "/api/v1/platform/subscriptions/invoices/" + invoice + "/payments";

    assertThat(
            root.post(pay, "{\"method\":\"BANK\",\"reference\":\"B-1\"}")
                .expect(422)
                .string("$.reason"))
        .isEqualTo("amount_required");
    assertThat(
            root.post(
                    pay,
                    "{\"amount\":%s,\"method\":\"BANK\",\"reference\":\"B-1\",\"paidOn\":\"2099-01-01\"}"
                        .formatted(amount))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("paid_on_in_future");
    assertThat(
            root.post(
                    pay,
                    "{\"amount\":%s,\"method\":\"BANK\",\"reference\":\"B-1\"}"
                        .formatted(amount * 10))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("payment_over");
    root.post(pay, "{\"amount\":%s,\"method\":\"BANK\",\"reference\":\"B-1\"}".formatted(amount))
        .expect(200);
  }
}
