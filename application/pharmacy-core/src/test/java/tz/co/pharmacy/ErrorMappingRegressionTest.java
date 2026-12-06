package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tz.co.pharmacy.delivery.edge.ProblemAdvice;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * QA-API-3 (api #117): a request of the wrong content type is a client's mistake (415 or 406, never
 * a 500 logged at ERROR), and a value the database cannot store is refused at validation (400 or
 * 422, never a 409 conflict).
 */
class ErrorMappingRegressionTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Mnazi#2026x-strong";
  private static final String NUL = "\\u0000";

  private final Logger adviceLog = (Logger) LoggerFactory.getLogger(ProblemAdvice.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  private Api anonymous;
  private Api admin;
  private Api hq;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "EM" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Errors %s","legalName":"Errors %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, email, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(email, ADMIN_PASSWORD)).in(tenant, null);
    String branch =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    hq = admin.in(tenant, branch);
    logged.start();
    adviceLog.addAppender(logged);
  }

  @AfterEach
  void stopListening() {
    adviceLog.detachAppender(logged);
  }

  private long errorLines() {
    return logged.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
  }

  @Test
  @DisplayName("QA-API-3: an import sent as JSON is 415; a multipart without its file is 400")
  void importAsJsonIs415() {
    List<String> routes =
        List.of(
            "/api/v1/products/import",
            "/api/v1/products/import/check",
            "/api/v1/customers/import",
            "/api/v1/customers/import/check",
            "/api/v1/suppliers/import",
            "/api/v1/suppliers/import/check",
            "/api/v1/stock/opening/import",
            "/api/v1/stock/opening/import/check",
            "/api/v1/price-lists/" + UUID.randomUUID() + "/import",
            "/api/v1/price-lists/" + UUID.randomUUID() + "/import/check");
    for (String route : routes) {
      Response json = hq.post(route, "{}");
      assertThat(json.status()).as(route).isEqualTo(415);
      assertThat(json.string("$.reason")).as(route).isEqualTo("unsupported_media_type");
      assertThat(json.header("Content-Type")).startsWith("application/problem+json");
    }

    String boundary = "----pharmacyNoFile";
    byte[] noFile =
        ("--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"lang\"\r\n\r\nen\r\n--"
                + boundary
                + "--\r\n")
            .getBytes(StandardCharsets.UTF_8);
    Response missing =
        hq.postRaw(
            "/api/v1/products/import/check", "multipart/form-data; boundary=" + boundary, noFile);
    assertThat(missing.expect(400).string("$.reason")).isEqualTo("missing_part");
    assertThat(missing.string("$.field")).isEqualTo("file");

    // Signed out, the route still asks for a sign-in first.
    assertThat(anonymous.post("/api/v1/products/import", "{}").status()).isEqualTo(401);
    assertThat(errorLines()).isZero();
  }

  @Test
  @DisplayName("QA-API-3: the live stream asked for as application/json is 406, never a 500")
  void streamAsJsonIs406() {
    Response signedOut =
        anonymous.get("/api/v1/notifications/stream", "Accept", "application/json");
    assertThat(signedOut.status()).isEqualTo(406);
    assertThat(signedOut.string("$.reason")).isEqualTo("not_acceptable");

    Response signedIn = hq.get("/api/v1/notifications/stream", "Accept", "application/json");
    assertThat(signedIn.status()).isEqualTo(406);
    assertThat(signedIn.string("$.reason")).isEqualTo("not_acceptable");
    assertThat(errorLines()).isZero();
  }

  @Test
  @DisplayName("QA-API-3: a NUL character in a product or customer name is 422, not 409")
  void nulInANameIs422() {
    Response customer =
        hq.post("/api/v1/customers", "{\"name\":\"SEED A" + NUL + "B\",\"creditLimit\":0}");
    assertThat(customer.expect(422).string("$.reason")).isEqualTo("invalid_name");
    assertThat(customer.string("$.field")).isEqualTo("name");

    Response product =
        hq.post(
            "/api/v1/products",
            """
            {"name":"Para%sceta","genericName":"Paracetamol","dosageForm":"TABLET","schedule":"OTC",
             "sellingPrice":500,"costPrice":300,"taxRatePercent":0}
            """
                .formatted(NUL));
    assertThat(product.expect(422).string("$.reason")).isEqualTo("invalid_name");
    assertThat(product.string("$.field")).isEqualTo("name");

    // A trailing NUL is not trimmed away into a different name either.
    hq.post("/api/v1/customers", "{\"name\":\"Asha" + NUL + "\",\"creditLimit\":0}").expect(422);
    // The same names without it are fine.
    hq.post("/api/v1/customers", "{\"name\":\"SEED AB\",\"creditLimit\":0}").expect(201);
    assertThat(errorLines()).isZero();
  }

  @Test
  @DisplayName("QA-API-3: a voucher of 0.001 TZS is 422 invalid_amount_precision, not 409")
  void voucherOfATenthOfACentIs422() {
    Response tiny = hq.post("/api/v1/vouchers", "{\"value\":0.001,\"paidBy\":\"CASH\"}");
    assertThat(tiny.expect(422).string("$.reason")).isEqualTo("invalid_amount_precision");
    assertThat(tiny.string("$.field")).isEqualTo("value");

    hq.post("/api/v1/vouchers", "{\"value\":10.005,\"paidBy\":\"CASH\"}").expect(422);
    // Trailing zeros are not extra decimals.
    hq.post("/api/v1/vouchers", "{\"value\":10.500,\"paidBy\":\"CASH\"}").expect(201);
    assertThat(errorLines()).isZero();
  }
}
