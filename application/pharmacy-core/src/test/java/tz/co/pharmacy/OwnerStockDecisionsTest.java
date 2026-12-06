package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * The owner's stock decisions of 6 Dec 2026: receipts never round a batch's cost (an inexact
 * average is refused), cost-0 receipt lines are allowed and flagged, a pack opens into at most
 * 10,000 units and every pack-link change is audited, a controlled medicine's increase is its own
 * approval (CONTROLLED_ADJUSTMENT), and opening stock is booked as it is recorded (FRD-11).
 */
class OwnerStockDecisionsTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String MANAGER_PASSWORD = "Manager#2026x-strong";

  @Autowired DataSource dataSource;

  private Api anonymous;
  private Api admin;
  private Api hq;
  private String tenantUid;
  private String branch;
  private String supplier;
  private String adminEmail;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "OD" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenantUid =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Decisions %s","legalName":"Decisions %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(adminEmail, ADMIN_PASSWORD)).in(tenantUid, null);
    branch =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    hq = admin.in(tenantUid, branch);
    supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Zone Drugs\",\"paymentTerms\":\"NET_30\"}")
            .expect(201)
            .string("$.data.uid");
  }

  // ------------------------------------------------------------- 1. receipts into a held batch

  @Test
  @DisplayName(
      "Decision 1: a receipt into a held batch takes an exact average or is refused"
          + " (receipt_cost_not_exact); no rounding is ever posted")
  void receiptsNeverRound() {
    String amox = product("Amoxicillin 250mg", "OTC", "BATCH_EXPIRY", 300, 150);
    LocalDate expiry = LocalDate.now().plusYears(1);

    receive(amox, "LOT-A", expiry, 40, "150").expect(201);
    // 40 at 150 and 10 at 151: 7,510 / 50 = 150.20 exactly.
    receive(amox, "LOT-A", expiry, 10, "151").expect(201);
    assertThat(batchCost(amox, "LOT-A")).isEqualTo(150.20);
    // 10 more worth 1,505.10 would average to 150.2516…: refused, naming the batch and product.
    Response refused = receive(amox, "LOT-A", expiry, 10, "150.51").expect(422);
    assertThat(refused.string("$.reason")).isEqualTo("receipt_cost_not_exact");
    assertThat(refused.string("$.field")).isEqualTo("lines[0].batchNumber");
    assertThat(refused.string("$.batch")).isEqualTo("LOT-A");
    assertThat(refused.string("$.product")).isEqualTo("Amoxicillin 250mg");
    assertThat(refused.string("$.detail")).contains("another batch number");
    // Nothing moved: no receipt, no stock.
    assertThat(onHand(amox)).isEqualTo(50);
    assertThat(
            hq.get("/api/v1/goods-receipts")
                .expect(200)
                .read("$.data.items.length()", Integer.class))
        .isEqualTo(2);
    // The same cost is always accepted, and under another batch number the 10 come in.
    receive(amox, "LOT-A", expiry, 3, "150.20").expect(201);
    receive(amox, "LOT-B", expiry, 10, "150.51").expect(201);
    assertThat(batchCost(amox, "LOT-A")).isEqualTo(150.20);
    assertThat(batchCost(amox, "LOT-B")).isEqualTo(150.51);
    // A huge cheap batch: 1 more at 1,500 into 100,000 held at 0.01 cannot average exactly.
    String gauze = product("Gauze swab", "OTC", "BATCH_EXPIRY", 1, 0);
    receive(gauze, "GZ-1", expiry, 100_000, "0.01").expect(201);
    assertThat(receive(gauze, "GZ-1", expiry, 1, "1500").expect(422).string("$.reason"))
        .isEqualTo("receipt_cost_not_exact");

    booksMatch("receipts at several costs");
    // No receipt posted a cost-averaging adjustment.
    assertThat(entries("STOCK_ADJUSTMENT")).isZero();
  }

  @Test
  @DisplayName(
      "Decision 1: a foreign line that does not share evenly goes into two batches one cent apart;"
          + " a product without batches goes to a batch of its own; nothing is posted")
  void foreignAndImplicitBatches() {
    admin.put("/api/v1/settings", "{\"acceptedCurrencies\":[\"TZS\",\"USD\"]}").expect(200);
    admin
        .post(
            "/api/v1/fx/rates",
            "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":2650,\"effectiveOn\":\"%s\"}"
                .formatted(LocalDate.now()))
        .expect(201);
    String metformin = product("Metformin 500mg", "OTC", "BATCH_EXPIRY", 1_500, 900);
    LocalDate expiry = LocalDate.now().plusYears(1);
    // 7 at USD 0.37, rate 2,650.1234: the line is worth 6,863.82, which 7 do not share evenly.
    receiveForeign(metformin, "USD-1", expiry, 7, "0.37", "2650.1234").expect(201);
    assertThat(batchCost(metformin, "USD-1")).isEqualTo(980.55);
    assertThat(batchQuantity(metformin, "USD-1")).isEqualTo(4);
    assertThat(batchCost(metformin, "USD-1-R")).isEqualTo(980.54);
    assertThat(batchQuantity(metformin, "USD-1-R")).isEqualTo(3);
    booksMatch("a dollar receipt shared over two batches");

    // A product counted by quantity only (one implicit batch): a cost that does not average goes
    // into a batch named after its receipt.
    String strips = product("Glucose strips", "OTC", "QUANTITY", 500, 100);
    receive(strips, null, null, 3, "100").expect(201);
    Response odd = receive(strips, null, null, 4, "101").expect(201);
    String number = odd.string("$.data.number");
    assertThat(batchQuantity(strips, "-")).isEqualTo(3);
    assertThat(batchQuantity(strips, number)).isEqualTo(4);
    assertThat(batchCost(strips, number)).isEqualTo(101.0);
    booksMatch("a product without batches");
    assertThat(entries("STOCK_ADJUSTMENT")).isZero();
  }

  // ------------------------------------------------------------- 2. cost-0 lines

  @Test
  @DisplayName(
      "Decision 2: a cost-0 receipt line is allowed and flagged on the receipt, the stock summary"
          + " and the stock valuation")
  void noCostLinesAreFlagged() {
    String amox = product("Amoxicillin 250mg", "OTC", "BATCH_EXPIRY", 300, 150);
    String zinc = product("Zinc 20mg", "OTC", "BATCH_EXPIRY", 200, 80);
    LocalDate expiry = LocalDate.now().plusYears(1);
    Response receipt =
        hq.post(
                "/api/v1/goods-receipts",
                """
                {"supplierUid":"%s","supplierInvoiceNumber":"INV-BONUS","lines":[
                  {"productUid":"%s","batchNumber":"AM-1","expiryDate":"%s","quantity":20,"unitCost":150},
                  {"productUid":"%s","batchNumber":"ZN-BONUS","expiryDate":"%s","quantity":6,"unitCost":0}]}
                """
                    .formatted(supplier, amox, expiry, zinc, expiry))
            .expect(201);
    assertThat(receipt.read("$.data.lines[0].noCost", Boolean.class)).isFalse();
    assertThat(receipt.read("$.data.lines[1].noCost", Boolean.class)).isTrue();
    assertThat(receipt.read("$.data.noCostLines", Integer.class)).isEqualTo(1);
    assertThat(receipt.read("$.data.noCostQuantity", Integer.class)).isEqualTo(6);
    Response listed = hq.get("/api/v1/goods-receipts").expect(200);
    assertThat(listed.read("$.data.items[0].noCostLines", Integer.class)).isEqualTo(1);
    assertThat(listed.read("$.data.items[0].lines[1].noCost", Boolean.class)).isTrue();

    Response summary = hq.get("/api/v1/stock/summary").expect(200);
    assertThat(summary.read("$.data.noCostBatches", Integer.class)).isEqualTo(1);
    assertThat(summary.read("$.data.noCostQuantity", Integer.class)).isEqualTo(6);
    assertThat(money(summary, "$.data.costValue")).isEqualTo(3_000.0);
    Response valuation = admin.get("/api/v1/reports/stock-valuation").expect(200);
    assertThat(valuation.read("$.data[0].noCostQuantity", Integer.class)).isEqualTo(6);
    assertThat(valuation.read("$.data[0].noCostBatches", Integer.class)).isEqualTo(1);
    booksMatch("a bonus line");
  }

  // ------------------------------------------------------------- 3. pack links

  @Test
  @DisplayName(
      "Decision 3: a pack opens into at most 10,000 units; every pack-link change is audited with"
          + " who, before and after")
  void packLinksAreCappedAndAudited() {
    String pack = product("Paracetamol box", "OTC", "BATCH_EXPIRY", 10_000, 5_000);
    String unit = product("Paracetamol strip", "OTC", "BATCH_EXPIRY", 1_000, 0);
    String other = product("Paracetamol carton", "OTC", "BATCH_EXPIRY", 90_000, 45_000);
    Response tooMany = packLink(pack, unit, 10_001).expect(422);
    assertThat(tooMany.string("$.reason")).isEqualTo("units_per_pack_too_large");
    assertThat(tooMany.string("$.field")).isEqualTo("unitsPerPack");
    assertThat(tooMany.read("$.maxUnitsPerPack", Integer.class)).isEqualTo(10_000);
    assertThat(packLink(pack, unit, 8_000_000).expect(422).string("$.reason"))
        .isEqualTo("units_per_pack_too_large");
    packLink(pack, unit, 10_000).expect(200);
    packLink(pack, unit, 10).expect(200);
    packLink(other, unit, 100).expect(200);
    // The same link saved again changes nothing and is not audited again.
    packLink(other, unit, 100).expect(200);
    admin.delete("/api/v1/pack-links/" + unit).expect(200);

    List<Map<String, Object>> changes =
        admin
            .get("/api/v1/audit?action=PACK_LINK_CHANGED&limit=50")
            .expect(200)
            .json()
            .read("$.data.items");
    // Newest first: 10 → 100 with another pack, 10,000 → 10, none → 10,000.
    assertThat(changes).hasSize(3);
    assertThat(changes.get(2).get("before")).isNull();
    assertThat(after(changes.get(2)).get("unitsPerPack")).isEqualTo(10_000);
    assertThat(before(changes.get(1)).get("unitsPerPack")).isEqualTo(10_000);
    assertThat(after(changes.get(1)).get("unitsPerPack")).isEqualTo(10);
    assertThat(before(changes.get(0)).get("packProduct").toString())
        .startsWith("Paracetamol box (");
    assertThat(after(changes.get(0)).get("packProduct").toString())
        .startsWith("Paracetamol carton (");
    assertThat(after(changes.get(0)).get("unitProduct").toString())
        .startsWith("Paracetamol strip (");
    assertThat(changes.get(0).get("actor")).isEqualTo(adminEmail);
    Response removed = admin.get("/api/v1/audit?action=PACK_LINK_REMOVED").expect(200);
    assertThat(removed.read("$.data.items[0].before.unitsPerPack", Integer.class)).isEqualTo(100);
    assertThat(removed.string("$.data.items[0].actor")).isEqualTo(adminEmail);
  }

  // ------------------------------------------------------------- 4. controlled increases

  @Test
  @DisplayName(
      "Decision 4: a stock-take finding a controlled medicine over needs CONTROLLED_ADJUSTMENT,"
          + " one short CONTROLLED_WRITE_OFF; a count with both needs both")
  void controlledCountNeedsBoth() {
    String login =
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", MANAGER_PASSWORD).signIn();
    Api manager = anonymous.as(anonymous.signIn(login, MANAGER_PASSWORD)).in(tenantUid, branch);
    String morphine = product("Morphine 10mg", "CONTROLLED", "BATCH_EXPIRY", 200, 100);
    String pethidine = product("Pethidine 50mg", "CONTROLLED", "BATCH_EXPIRY", 400, 200);
    opening(manager, morphine, "MOR-1", 20, 100);
    opening(manager, pethidine, "PET-1", 10, 200);

    Response sheet = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, sheet, "MOR-1", 21);
    counted(manager, sheet, "PET-1", 9);
    String post = "/api/v1/stock-counts/" + sheet.string("$.data.uid") + "/post";
    Response gain = manager.post(post, "{}").expect(403);
    assertThat(gain.string("$.action")).isEqualTo("CONTROLLED_ADJUSTMENT");
    String forGain = approveFor(manager, gain);
    Response loss = manager.post(post, "{}", "X-Approval", forGain).expect(403);
    assertThat(loss.string("$.reason")).isEqualTo("approval_required");
    assertThat(loss.string("$.action")).isEqualTo("CONTROLLED_WRITE_OFF");
    // Both approvals together post the count (the first was not used by the refused attempt).
    String forLoss = approveFor(manager, loss);
    manager.post(post, "{}", "X-Approval", approveFor(manager, gain) + ", " + forLoss).expect(200);
    assertThat(onHand(morphine)).isEqualTo(21);
    assertThat(onHand(pethidine)).isEqualTo(9);
  }

  // ------------------------------------------------------------- 5. opening stock in the books

  @Test
  @DisplayName(
      "Decision 5 (FRD-11): opening stock posts Dr 1200 / Cr 3050 at batch cost, one line or an"
          + " import; the opening balances clear 3050 into owner's equity, never 1200 twice")
  void openingStockIsBooked() {
    String amox = product("Amoxicillin 250mg", "OTC", "BATCH_EXPIRY", 300, 150);
    String zinc = product("Zinc 20mg", "OTC", "BATCH_EXPIRY", 200, 80);
    Response line = opening(hq, amox, "AM-1", 10, 1_500);
    String movement = line.string("$.data.uid");
    eventually(() -> entries("OPENING_STOCK") == 1);
    Map<String, Object> entry = entry("OPENING_STOCK");
    assertThat(entry.get("sourceReference")).isEqualTo("OPN-" + movement.toUpperCase());
    assertThat(entry.get("description").toString()).startsWith("Opening stock: Amoxicillin 250mg");
    assertThat(lines(entry)).containsExactlyInAnyOrder("1200 Dr 15000.00", "3050 Cr 15000.00");
    // At cost 0 nothing is posted.
    opening(hq, zinc, "ZN-0", 5, 0);
    // An import: one entry per line worth something.
    String expiry = LocalDate.now().plusYears(1).toString();
    byte[] file =
        ("Code,Batch number,Expiry date,Quantity,Unit cost\r\n"
                + sku(amox)
                + ",AM-2,"
                + expiry
                + ",4,1500\r\n"
                + sku(zinc)
                + ",ZN-1,"
                + expiry
                + ",20,80\r\n")
            .getBytes(StandardCharsets.UTF_8);
    hq.upload("/api/v1/stock/opening/import", "stock.csv", file).expect(200);
    eventually(() -> entries("OPENING_STOCK") == 3);
    booksMatch("opening stock");
    assertThat(account("3050")).isEqualTo(15_000.0 + 6_000.0 + 1_600.0);

    // The opening balances, inventory defaulting to the stock at cost: 3050 is cleared into 3000,
    // and 1200 is not debited again.
    Response balances = admin.post("/api/v1/opening-balances", "{\"cash\":100000}").expect(201);
    assertThat(money(balances, "$.data.inventory")).isEqualTo(22_600.0);
    eventually(() -> entries("OPENING_BALANCE") == 1);
    assertThat(lines(entry("OPENING_BALANCE")))
        .containsExactlyInAnyOrder("1000 Dr 100000.00", "3050 Dr 22600.00", "3000 Cr 122600.00");
    assertThat(account("3050")).isZero();
    assertThat(account("3000")).isEqualTo(122_600.0);
    booksMatch("the opening balances");

    // Nothing reported unposted.
    Response unposted = admin.get("/api/v1/finance/reconciliation?days=30").expect(200);
    assertThat(unposted.json().<List<Object>>read("$.data[?(@.sourceType == 'OPENING_STOCK')]"))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Decision 5: opening stock recorded before 6 Dec 2026 stays unposted (no backfill); the"
          + " owner's read-only query measures each pharmacy's gap")
  void historicOpeningStockStaysAKnownGap() {
    String amox = product("Amoxicillin 250mg", "OTC", "BATCH_EXPIRY", 300, 150);
    // Opening stock as a pharmacy recorded it before the change (30 days ago, never posted):
    // 5 at 2,000.
    historicOpening(amox, "OLD-1", 5, "2000.00");
    // And some today, which is posted.
    opening(hq, amox, "NEW-1", 2, 1_500);
    eventually(() -> entries("OPENING_STOCK") == 1);
    eventually(() -> drift().compareTo(new BigDecimal("-10000.00")) == 0);
    // The known gap: GL 1200 is the stock at cost less the 10,000 never booked.
    assertThat(drift()).isEqualByComparingTo("-10000.00");

    Map<String, Object> gap = ownerGapQuery();
    assertThat(((Number) gap.get("unposted_opening_lines")).intValue()).isEqualTo(1);
    assertThat(new BigDecimal(gap.get("unposted_opening_value").toString()))
        .isEqualByComparingTo("10000.00");
    assertThat(new BigDecimal(gap.get("gl_less_stock").toString()))
        .isEqualByComparingTo("-10000.00");
    assertThat(gap.get("opening_balance_inventory")).isNull();
    // The historic movement is not reported unposted: it predates the first posted one.
    Response unposted = admin.get("/api/v1/finance/reconciliation?days=60").expect(200);
    assertThat(unposted.json().<List<Object>>read("$.data[?(@.sourceType == 'OPENING_STOCK')]"))
        .isEmpty();

    // Posting the opening balances later (inventory = all stock at cost, 13,000) books the
    // historic part in 1200 and clears the 3,000 already booked from 3050: the gap closes.
    admin.post("/api/v1/opening-balances", "{}").expect(201);
    eventually(() -> entries("OPENING_BALANCE") == 1);
    assertThat(lines(entry("OPENING_BALANCE")))
        .containsExactlyInAnyOrder("1200 Dr 10000.00", "3050 Dr 3000.00", "3000 Cr 13000.00");
    booksMatch("the opening balances of a pharmacy from before the change");
  }

  // ------------------------------------------------------------- helpers

  /**
   * The read-only query proposed to the owner (run as a role that bypasses row-level security, it
   * lists every pharmacy); here under this pharmacy's row-level security, so it sees only it.
   */
  static final String OWNER_GAP_QUERY =
      """
      with opening as (
        select m.tenant_uid, count(*) as unposted_opening_lines,
               sum(m.quantity_change * coalesce(m.unit_cost, b.unit_cost)) as unposted_opening_value
          from inventory.movements m join inventory.batches b on b.uid = m.batch_uid
         where m.type = 'OPENING'
           and not exists (select 1 from finance.journal_entries e
                            where e.tenant_uid = m.tenant_uid and e.source_type = 'OPENING_STOCK'
                              and e.source_uid = m.uid)
         group by m.tenant_uid),
      shelves as (
        select sl.tenant_uid, sum(sl.quantity * b.unit_cost) as value
          from inventory.stock_levels sl join inventory.batches b on b.id = sl.batch_id
         group by sl.tenant_uid),
      transit as (
        select t.tenant_uid, sum(l.quantity * b.unit_cost) as value
          from inventory.transfer_lines l join inventory.transfers t on t.id = l.transfer_id
          join inventory.batches b on b.uid = l.batch_uid
         where t.status = 'IN_TRANSIT' group by t.tenant_uid),
      ledger as (
        select tenant_uid, sum(debit) - sum(credit) as value
          from finance.account_daily_balances where account_code = '1200' group by tenant_uid)
      select t.code, t.name,
             coalesce(o.unposted_opening_lines, 0) as unposted_opening_lines,
             coalesce(o.unposted_opening_value, 0) as unposted_opening_value,
             ob.inventory as opening_balance_inventory, ob.as_of as opening_balances_as_of,
             coalesce(s.value, 0) + coalesce(tr.value, 0) as stock_at_cost,
             coalesce(g.value, 0) as gl_1200,
             coalesce(g.value, 0) - coalesce(s.value, 0) - coalesce(tr.value, 0) as gl_less_stock
        from tenancy.tenants t
        left join opening o on o.tenant_uid = t.uid
        left join finance.opening_balances ob on ob.tenant_uid = t.uid
        left join shelves s on s.tenant_uid = t.uid
        left join transit tr on tr.tenant_uid = t.uid
        left join ledger g on g.tenant_uid = t.uid
       order by t.code
      """;

  private Map<String, Object> ownerGapQuery() {
    try (Connection connection = scoped()) {
      try (PreparedStatement query =
              connection.prepareStatement(
                  "select * from ("
                      + OWNER_GAP_QUERY
                      + ") q where q.code = (select code from"
                      + " tenancy.tenants where uid = cast(? as uuid))");
          ResultSet rows = setAndRun(query, tenantUid)) {
        rows.next();
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
          row.put(rows.getMetaData().getColumnLabel(i), rows.getObject(i));
        }
        connection.rollback();
        return row;
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ResultSet setAndRun(PreparedStatement query, String value) throws SQLException {
    query.setString(1, value);
    return query.executeQuery();
  }

  /** Writes a batch, its stock and an OPENING movement 30 days old, as before the change. */
  private void historicOpening(String product, String batch, int quantity, String cost) {
    try (Connection connection = scoped()) {
      UUID batchUid = UUID.randomUUID();
      try (PreparedStatement insert =
          connection.prepareStatement(
              "insert into inventory.batches (uid, tenant_uid, created_at, created_by, product_uid,"
                  + " batch_number, expiry_date, unit_cost)"
                  + " values (?, cast(? as uuid), now() - interval '30 days', 'history',"
                  + " cast(? as uuid), ?, current_date + 365, cast(? as numeric))")) {
        insert.setObject(1, batchUid);
        insert.setString(2, tenantUid);
        insert.setString(3, product);
        insert.setString(4, batch);
        insert.setString(5, cost);
        insert.executeUpdate();
      }
      try (PreparedStatement insert =
          connection.prepareStatement(
              "insert into inventory.stock_levels (uid, tenant_uid, created_at, created_by,"
                  + " branch_uid, batch_id, product_uid, quantity)"
                  + " select ?, cast(? as uuid), now() - interval '30 days', 'history',"
                  + " cast(? as uuid), id, product_uid, ? from inventory.batches where uid = ?")) {
        insert.setObject(1, UUID.randomUUID());
        insert.setString(2, tenantUid);
        insert.setString(3, branch);
        insert.setInt(4, quantity);
        insert.setObject(5, batchUid);
        insert.executeUpdate();
      }
      try (PreparedStatement insert =
          connection.prepareStatement(
              "insert into inventory.movements (uid, tenant_uid, created_at, created_by, branch_uid,"
                  + " product_uid, product_name, batch_uid, batch_number, type, quantity_change,"
                  + " balance_after, reference, unit_cost)"
                  + " values (?, cast(? as uuid), now() - interval '30 days', 'history',"
                  + " cast(? as uuid), cast(? as uuid), 'Amoxicillin 250mg', ?, ?, 'OPENING', ?, ?,"
                  + " 'OPENING', cast(? as numeric))")) {
        insert.setObject(1, UUID.randomUUID());
        insert.setString(2, tenantUid);
        insert.setString(3, branch);
        insert.setString(4, product);
        insert.setObject(5, batchUid);
        insert.setString(6, batch);
        insert.setInt(7, quantity);
        insert.setInt(8, quantity);
        insert.setString(9, cost);
        insert.executeUpdate();
      }
      connection.commit();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A connection in one transaction scoped to this pharmacy (forced RLS), as the app runs. */
  private Connection scoped() throws SQLException {
    Connection connection = dataSource.getConnection();
    connection.setAutoCommit(false);
    try (PreparedStatement scope =
        connection.prepareStatement("select set_config('pharmacy.tenant_uid', ?, true)")) {
      scope.setString(1, tenantUid);
      scope.execute();
    }
    return connection;
  }

  private String product(String name, String schedule, String tracking, int price, int cost) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"%s",
             "productType":"MEDICINE","trackingMode":"%s","sellingPrice":%d,"costPrice":%d,
             "taxRatePercent":0}
            """
                .formatted(name, name, schedule, tracking, price, cost))
        .expect(201)
        .string("$.data.uid");
  }

  private String sku(String product) {
    return admin.get("/api/v1/products/" + product).expect(200).string("$.data.sku");
  }

  private Response receive(
      String product, String batch, LocalDate expiry, int quantity, String cost) {
    return hq.post(
        "/api/v1/goods-receipts",
        """
        {"supplierUid":"%s","supplierInvoiceNumber":"%s","lines":[
          {"productUid":"%s","batchNumber":%s,"expiryDate":%s,"quantity":%d,"unitCost":%s}]}
        """
            .formatted(
                supplier,
                "INV-" + UUID.randomUUID().toString().substring(0, 8),
                product,
                batch == null ? "null" : "\"" + batch + "\"",
                expiry == null ? "null" : "\"" + expiry + "\"",
                quantity,
                cost));
  }

  private Response receiveForeign(
      String product, String batch, LocalDate expiry, int quantity, String cost, String rate) {
    return hq.post(
        "/api/v1/goods-receipts",
        """
        {"supplierUid":"%s","supplierInvoiceNumber":"%s","currency":"USD","exchangeRate":%s,
         "lines":[{"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":%d,
         "unitCost":%s}]}
        """
            .formatted(
                supplier,
                "INV-" + UUID.randomUUID().toString().substring(0, 8),
                rate,
                product,
                batch,
                expiry,
                quantity,
                cost));
  }

  private static Response opening(Api at, String product, String batch, int quantity, int cost) {
    return at.post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":%d,"unitCost":%d}
            """
                .formatted(product, batch, LocalDate.now().plusYears(1), quantity, cost))
        .expect(201);
  }

  private Response packLink(String pack, String unit, int units) {
    return admin.put(
        "/api/v1/pack-links",
        "{\"packProductUid\":\"%s\",\"unitProductUid\":\"%s\",\"unitsPerPack\":%d}"
            .formatted(pack, unit, units));
  }

  private static void counted(Api at, Response sheet, String batch, int counted) {
    List<String> uids = sheet.json().read("$.data.items[?(@.batchNumber == '" + batch + "')].uid");
    at.put(
            "/api/v1/stock-counts/" + sheet.string("$.data.uid") + "/counts",
            "[{\"lineUid\":\"%s\",\"counted\":%d}]".formatted(uids.getFirst(), counted))
        .expect(200);
  }

  /** The owner approves what the refusal names, on the requester's screen. */
  private String approveFor(Api at, Response refused) {
    String amount = refused.optional("$.amount");
    String reference = refused.optional("$.reference");
    return at.post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":%s,\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(
                    refused.string("$.action"),
                    amount == null ? "null" : amount,
                    reference == null ? "null" : "\"" + reference + "\"",
                    adminEmail,
                    ADMIN_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> before(Map<String, Object> entry) {
    return (Map<String, Object>) entry.get("before");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> after(Map<String, Object> entry) {
    return (Map<String, Object>) entry.get("after");
  }

  private int onHand(String product) {
    List<Object> quantities =
        hq.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[*].quantity");
    return quantities.stream().mapToInt(q -> ((Number) q).intValue()).sum();
  }

  private double batchCost(String product, String batch) {
    List<Object> costs =
        hq.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[?(@.batchNumber == '" + batch + "')].unitCost");
    return Double.parseDouble(costs.getFirst().toString());
  }

  private int batchQuantity(String product, String batch) {
    List<Object> quantities =
        hq.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[?(@.batchNumber == '" + batch + "')].quantity");
    return quantities.isEmpty() ? 0 : ((Number) quantities.getFirst()).intValue();
  }

  private int entries(String sourceType) {
    List<Object> found =
        admin
            .get("/api/v1/journal?limit=100")
            .expect(200)
            .json()
            .read("$.data.items[?(@.sourceType == '" + sourceType + "')]");
    return found.size();
  }

  private Map<String, Object> entry(String sourceType) {
    List<Map<String, Object>> found =
        admin
            .get("/api/v1/journal?limit=100")
            .expect(200)
            .json()
            .read("$.data.items[?(@.sourceType == '" + sourceType + "')]");
    return found.getFirst();
  }

  /** Each line of an entry as "account Dr|Cr amount". */
  @SuppressWarnings("unchecked")
  private static List<String> lines(Map<String, Object> entry) {
    return ((List<Map<String, Object>>) entry.get("lines"))
        .stream()
            .map(
                line -> {
                  BigDecimal debit = new BigDecimal(line.get("debit").toString());
                  BigDecimal credit = new BigDecimal(line.get("credit").toString());
                  return debit.signum() > 0
                      ? line.get("accountCode") + " Dr " + debit.setScale(2)
                      : line.get("accountCode") + " Cr " + credit.setScale(2);
                })
            .toList();
  }

  private double account(String code) {
    List<Object> balance =
        admin
            .get("/api/v1/accounts")
            .expect(200)
            .json()
            .read("$.data[?(@.code == '" + code + "')].balance");
    return balance.isEmpty() ? 0.0 : Double.parseDouble(balance.getFirst().toString());
  }

  /** Ledger 1200 = stock at cost (shelves and transit), once posted. */
  private void booksMatch(String step) {
    try {
      eventually(() -> drift().signum() == 0);
    } catch (AssertionError notYet) {
      // Reported below with the figures.
    }
    assertThat(drift())
        .as("ledger 1200 less stock at cost, after " + step)
        .isEqualByComparingTo("0");
  }

  private BigDecimal drift() {
    BigDecimal ledger = BigDecimal.valueOf(account("1200"));
    return ledger
        .subtract(
            sum(
                "select coalesce(sum(s.quantity * b.unit_cost), 0) from inventory.stock_levels s"
                    + " join inventory.batches b on b.id = s.batch_id"))
        .subtract(
            sum(
                "select coalesce(sum(l.quantity * b.unit_cost), 0) from inventory.transfer_lines l"
                    + " join inventory.transfers t on t.id = l.transfer_id"
                    + " join inventory.batches b on b.uid = l.batch_uid"
                    + " where t.status = 'IN_TRANSIT'"));
  }

  private BigDecimal sum(String sql) {
    try (Connection connection = scoped();
        PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      rows.next();
      BigDecimal value = rows.getBigDecimal(1);
      connection.rollback();
      return value;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static double money(Response response, String path) {
    Object value = response.json().read(path);
    return value instanceof Number number
        ? number.doubleValue()
        : Double.parseDouble((String) value);
  }
}
