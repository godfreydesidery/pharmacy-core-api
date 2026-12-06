package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * The owner's decision of 6 Dec 2026 (round 6): the built-in Pharmacist may transfer stock between
 * branches. New pharmacies get it from the preset; access V27 gives it to an existing pharmacy's
 * Pharmacist only where the role is still exactly the preset before (not edited), and running it
 * again changes nothing.
 */
class PharmacistTransferPresetTest extends IntegrationTest {

  /** The Pharmacist preset before round 6. */
  private static final List<String> OLD_PRESET =
      List.of(
          "dashboard.view",
          "sales.sell",
          "sales.view",
          "sales.discount",
          "sales.credit",
          "inventory.view",
          "catalogue.view",
          "partners.view",
          "partners.manage",
          "purchasing.view",
          "purchasing.receive",
          "reports.view",
          "sales.dispense_rx",
          "health.view",
          "adr.report",
          "partners.create_at_till",
          "inventory.cost");

  @Value("${spring.datasource.url}")
  String url;

  @Value("${pharmacy.database.owner-username}")
  String owner;

  @Value("${pharmacy.database.owner-password}")
  String ownerPassword;

  private Api anonymous;
  private Api root;

  @BeforeEach
  void signIn() {
    anonymous = api();
    root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
  }

  @Test
  @DisplayName("a new pharmacy's Pharmacist may transfer stock, and no recommended-roles notice")
  void newPharmacyPreset() {
    Api admin = pharmacy("PT");
    assertThat(permissions(admin, "PHARMACIST"))
        .contains("inventory.transfer")
        .containsAll(OLD_PRESET)
        .hasSize(OLD_PRESET.size() + 1);
    assertThat(
            admin
                .get("/api/v1/roles/recommendations")
                .expect(200)
                .read("$.data.showNotice", Boolean.class))
        .isFalse();
  }

  @Test
  @DisplayName(
      "access V27 gives inventory.transfer to an unedited Pharmacist only; an edited one keeps its"
          + " own; running it again changes nothing")
  void backfillSkipsEditedRoles() throws Exception {
    Api unedited = pharmacy("PU");
    Api edited = pharmacy("PE");
    Api trimmed = pharmacy("PR");
    String uneditedTenant = tenantOf(unedited);
    String editedTenant = tenantOf(edited);
    String trimmedTenant = tenantOf(trimmed);
    // As before round 6: each Pharmacist without the transfer; one edited (refunds added), one
    // edited (credit sales taken off).
    owner(
        "delete from access.role_permissions p using access.roles r where r.id = p.role_id"
            + " and r.code = 'PHARMACIST' and p.permission = 'inventory.transfer'"
            + " and r.tenant_uid in ('"
            + uneditedTenant
            + "', '"
            + editedTenant
            + "', '"
            + trimmedTenant
            + "');"
            + " insert into access.role_permissions (role_id, permission) select r.id,"
            + " 'sales.refund' from access.roles r where r.code = 'PHARMACIST' and r.tenant_uid = '"
            + editedTenant
            + "';"
            + " delete from access.role_permissions p using access.roles r where r.id = p.role_id"
            + " and r.code = 'PHARMACIST' and p.permission = 'sales.credit' and r.tenant_uid = '"
            + trimmedTenant
            + "';");
    assertThat(permissions(unedited, "PHARMACIST")).containsExactlyInAnyOrderElementsOf(OLD_PRESET);

    String migration;
    try (java.io.InputStream sql =
        getClass().getResourceAsStream("/db/migration/access/V27__pharmacist_transfers.sql")) {
      migration = new String(sql.readAllBytes(), StandardCharsets.UTF_8);
    }
    owner(migration);
    owner(migration);

    assertThat(permissions(unedited, "PHARMACIST"))
        .contains("inventory.transfer")
        .hasSize(OLD_PRESET.size() + 1);
    assertThat(permissions(edited, "PHARMACIST"))
        .doesNotContain("inventory.transfer")
        .contains("sales.refund");
    assertThat(permissions(trimmed, "PHARMACIST"))
        .doesNotContain("inventory.transfer", "sales.credit");
    // Other roles are untouched: the Cashier still may not transfer.
    assertThat(permissions(unedited, "CASHIER")).doesNotContain("inventory.transfer");
  }

  private Api pharmacy(String prefix) {
    String code = prefix + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Transfers %s","legalName":"Transfers %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"Mnazi#2026x-strong"}}
                """
                    .formatted(code, code, code, email))
            .expect(201)
            .string("$.data.uid");
    return anonymous.as(anonymous.signIn(email, "Mnazi#2026x-strong")).in(tenant, null);
  }

  private static String tenantOf(Api admin) {
    return admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].tenantUid");
  }

  private void owner(String sql) throws java.sql.SQLException {
    try (java.sql.Connection connection =
            java.sql.DriverManager.getConnection(url, owner, ownerPassword);
        java.sql.Statement statement = connection.createStatement()) {
      statement.execute(
          "alter table access.roles no force row level security;"
              + " alter table access.role_permissions no force row level security;");
      try {
        statement.execute(sql);
      } finally {
        statement.execute(
            "alter table access.role_permissions force row level security;"
                + " alter table access.roles force row level security;");
      }
    }
  }

  private static List<String> permissions(Api admin, String code) {
    List<String> found =
        admin
            .get("/api/v1/roles")
            .expect(200)
            .json()
            .read("$.data[?(@.code == '" + code + "')].permissions[*]", List.class);
    return new ArrayList<>(found);
  }
}
