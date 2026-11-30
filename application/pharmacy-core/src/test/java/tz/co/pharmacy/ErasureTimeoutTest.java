package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Roots;

/**
 * api #92: erasing a pharmacy whose erasure takes longer than the ordinary statement limit. Here
 * the limit is 1 second and a test trigger makes deleting a customer named "SLOW …" take 1.5 s,
 * standing in for a pharmacy with a quarter's data. The erasure has its own limit (4 s here; 15
 * minutes by default): one slow customer is erased; three (4.5 s) fail cleanly, nothing erased, and
 * the answer carries no database text.
 */
@TestPropertySource(
    properties = {
      "pharmacy.database.statement-timeout=1s",
      "pharmacy.tenancy.erasure-timeout=PT4S"
    })
class ErasureTimeoutTest extends IntegrationTest {

  @Autowired DataSource dataSource;
  @Autowired Environment environment;

  private Api root;

  @BeforeEach
  void slowCustomers() throws SQLException {
    Api anonymous = api();
    root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    Roots.second(root, anonymous);
    // As the owner role (the application role may not create triggers).
    try (Connection c = owner();
        Statement s = c.createStatement()) {
      s.execute(
          "create or replace function partners.qa_slow_delete() returns trigger language plpgsql"
              + " as $$ begin if old.name like 'SLOW %' then perform pg_sleep(1.5); end if;"
              + " return old; end $$");
      s.execute("drop trigger if exists qa_slow_delete on partners.customers");
      s.execute(
          "create trigger qa_slow_delete before delete on partners.customers for each row"
              + " execute function partners.qa_slow_delete()");
    }
  }

  @AfterEach
  void normalCustomers() throws SQLException {
    try (Connection c = owner();
        Statement s = c.createStatement()) {
      s.execute("drop trigger if exists qa_slow_delete on partners.customers");
      s.execute("drop function if exists partners.qa_slow_delete()");
    }
  }

  private Connection owner() throws SQLException {
    return DriverManager.getConnection(
        environment.getProperty("spring.datasource.url"),
        environment.getProperty("pharmacy.database.owner-username"),
        environment.getProperty("pharmacy.database.owner-password"));
  }

  @Test
  @DisplayName("api #92: an erasure longer than the ordinary statement limit completes")
  void longErasureCompletes() {
    String[] p = closedPharmacy("ET", 1);
    Api.Response erased = Roots.twoRoots(root, api(), "ERASE_TENANT", p[0], p[1]);
    assertThat(erased.expect(200).string("$.data.tenant.status")).isEqualTo("ERASED");
  }

  @Test
  @DisplayName(
      "api #92: an erasure over its own limit fails cleanly: 503 erase_failed, no SQL text")
  void tooLongErasureFailsCleanly() {
    String[] p = closedPharmacy("EF", 3);
    Api.Response failed = Roots.twoRoots(root, api(), "ERASE_TENANT", p[0], p[1]);
    assertThat(failed.status()).isEqualTo(503);
    assertThat(failed.string("$.reason")).isEqualTo("erase_failed");
    assertThat(failed.body()).doesNotContain("ERROR:").doesNotContain("statement timeout");
    assertThat(failed.string("$.correlationId")).isNotBlank();
    // Nothing was erased: the pharmacy is still there, closed.
    assertThat(root.get("/api/v1/platform/tenants/" + p[0]).expect(200).string("$.data.status"))
        .isEqualTo("CLOSED");
  }

  /** A pharmacy with {@code slow} slow-to-delete customers, closed, its cooling-off over. */
  private String[] closedPharmacy(String prefix, int slow) {
    Api anonymous = api();
    String code = prefix + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Timeout %s","legalName":"Timeout %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s","password":"Admin#2026x-strong"}}
                """
                    .formatted(code, code, code, email))
            .expect(201)
            .string("$.data.uid");
    Api admin = anonymous.as(anonymous.signIn(email, "Admin#2026x-strong")).in(tenant, null);
    for (int i = 0; i < slow; i++) {
      admin
          .post(
              "/api/v1/customers",
              "{\"name\":\"SLOW %d\",\"phone\":\"+2557001%05d\"}"
                  .formatted(i, Math.abs(UUID.randomUUID().hashCode()) % 100000))
          .expect(201);
    }
    root.post("/api/v1/platform/tenants/" + tenant + "/close", "{\"reason\":\"Test\"}").expect(200);
    try (Connection c = dataSource.getConnection();
        PreparedStatement s =
            c.prepareStatement(
                "update tenancy.tenants set erase_after = now() - interval '1 minute' where uid ="
                    + " ?::uuid")) {
      s.setString(1, tenant);
      assertThat(s.executeUpdate()).isOne();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return new String[] {tenant, code};
  }
}
