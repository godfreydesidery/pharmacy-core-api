package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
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
 * The owner's stock and catalogue controls of 23 Nov 2026 (Batch 4; FRD-2, 5, 6, 11, 12, 15):
 * write-offs say why and a manager approves controlled medicines always and other stock above the
 * pharmacy's limit; stock-takes are counted blind; opening stock belongs to setting up; repacks
 * follow their recipe and never lower a medicine's class; a class change needs a manager and the
 * register keeps every product ever controlled; a transfer is received by someone else, line by
 * line, and what never arrived is the sender's loss.
 */
class ControlsStockTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String MANAGER_PASSWORD = "Manager#2026x-strong";

  @Autowired DataSource dataSource;

  private Api anonymous;
  private Api admin;
  private Api adminHq;
  private Api manager;
  private String tenant;
  private String hq;
  private String adminEmail;
  private String managerLogin;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "CS" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Controls %s","legalName":"Controls %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(adminEmail, ADMIN_PASSWORD)).in(tenant, null);
    hq = admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    adminHq = admin.in(tenant, hq);
    managerLogin =
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", MANAGER_PASSWORD).signIn();
    manager = anonymous.as(anonymous.signIn(managerLogin, MANAGER_PASSWORD)).in(tenant, hq);
  }

  // ------------------------------------------------------------------ FRD-5 write-offs

  @Test
  @DisplayName(
      "FRD-5: a write-off needs a note, a manager above the limit, and always for a controlled"
          + " medicine")
  void writeOffs() {
    String paracetamol = product("Paracetamol 500mg", "OTC", 1_000);
    String morphine = product("Morphine 10mg", "CONTROLLED", 100);
    String para = opening(manager, paracetamol, "PCM-1", 200, 1_000).string("$.data.batchUid");
    String mor = opening(manager, morphine, "MOR-1", 20, 100).string("$.data.batchUid");

    // A reduction without a note is refused; with one, below the limit, it goes through.
    assertThat(
            manager
                .post("/api/v1/stock/adjustments", adjustment(paracetamol, para, -1, null))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("note_required");
    manager
        .post("/api/v1/stock/adjustments", adjustment(paracetamol, para, -1, "Dropped"))
        .expect(201);

    // 60 at 1,000 is above the 50,000 limit: a manager approves, at cost.
    String big = adjustment(paracetamol, para, -60, "Water damage");
    Response refused = manager.post("/api/v1/stock/adjustments", big).expect(403);
    assertThat(refused.string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(refused.read("$.amount", Double.class)).isEqualTo(60_000.0);
    manager.post("/api/v1/stock/adjustments", big, "X-Approval", approveFor(refused)).expect(201);

    // A controlled medicine always: one tablet of 100.
    String one = adjustment(morphine, mor, -1, "Broken ampoule");
    Response controlled = manager.post("/api/v1/stock/adjustments", one).expect(403);
    assertThat(controlled.string("$.action")).isEqualTo("CONTROLLED_WRITE_OFF");
    assertThat(controlled.read("$.amount", Double.class)).isEqualTo(100.0);
    manager
        .post("/api/v1/stock/adjustments", one, "X-Approval", approveFor(controlled))
        .expect(201);
    // Stock found (an increase) of a controlled medicine is approved too (QA-STOCK-1), as its own
    // action (owner's decision of 6 Dec 2026).
    String found = adjustment(morphine, mor, 1, "COUNT_CORRECTION", "Found behind the shelf");
    Response more = manager.post("/api/v1/stock/adjustments", found).expect(403);
    assertThat(more.string("$.action")).isEqualTo("CONTROLLED_ADJUSTMENT");
    manager.post("/api/v1/stock/adjustments", found, "X-Approval", approveFor(more)).expect(201);

    // A destruction of a controlled medicine: note, then the manager who approves is the witness.
    String destruction =
        """
        {"method":"Incineration","witnessName":%s,"note":%s,
         "lines":[{"batchUid":"%s","quantity":2,"reason":"DAMAGED"}]}
        """;
    assertThat(
            manager
                .post("/api/v1/destructions", destruction.formatted("\"Asha\"", "null", mor))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("note_required");
    String body = destruction.formatted("\"Asha (TMDA)\"", "\"Crushed vials\"", mor);
    Response unapproved = manager.post("/api/v1/destructions", body).expect(403);
    assertThat(unapproved.string("$.action")).isEqualTo("CONTROLLED_WRITE_OFF");
    assertThat(unapproved.read("$.amount", Double.class)).isEqualTo(200.0);
    Response destroyed =
        manager
            .post("/api/v1/destructions", body, "X-Approval", approveFor(unapproved))
            .expect(201);
    assertThat(destroyed.string("$.data.witnessName")).isEqualTo("Neema Owner");
    assertThat(destroyed.read("$.data.witnessApproved", Boolean.class)).isTrue();
    assertThat(destroyed.string("$.data.typedWitnessName")).isEqualTo("Asha (TMDA)");

    // A small destruction of ordinary stock needs no manager; its witness is the one typed.
    Response small =
        manager
            .post(
                "/api/v1/destructions",
                destruction.formatted("\"Asha\"", "\"Torn boxes\"", para).replace("2,", "3,"))
            .expect(201);
    assertThat(small.string("$.data.witnessName")).isEqualTo("Asha");
    assertThat(small.read("$.data.witnessApproved", Boolean.class)).isFalse();
  }

  @Test
  @DisplayName(
      "QA-STOCK-1: an increase says why with a reason that fits, a manager approves it above the"
          + " limit and always for a controlled medicine, and each has its own journal reference")
  void increases() {
    String amoxil = product("Amoxicillin 500mg", "PRESCRIPTION", 1_000);
    String morphine = product("Morphine 10mg", "CONTROLLED", 100);
    String amx = opening(manager, amoxil, "AMX-1", 100, 1_000).string("$.data.batchUid");
    String mor = opening(manager, morphine, "MOR-1", 49, 100).string("$.data.batchUid");

    // +50 morphine: always a manager's approval, at cost, named as an increase.
    String fifty = adjustment(morphine, mor, 50, "COUNT_CORRECTION", "Recount of the safe");
    Response controlled = manager.post("/api/v1/stock/adjustments", fifty).expect(403);
    assertThat(controlled.string("$.reason")).isEqualTo("approval_required");
    assertThat(controlled.string("$.action")).isEqualTo("CONTROLLED_ADJUSTMENT");
    assertThat(controlled.read("$.amount", Double.class)).isEqualTo(5_000.0);
    assertThat(controlled.string("$.reference")).contains("increase");
    assertThat(onHand(manager, morphine)).isEqualTo(49);
    // An approval given for a reduction (4,900, CONTROLLED_WRITE_OFF) does not add stock, even of
    // less value (4,000): an increase needs CONTROLLED_ADJUSTMENT.
    String minus = adjustment(morphine, mor, -49, "COUNT_CORRECTION", "Recount of the safe");
    Response reduction = manager.post("/api/v1/stock/adjustments", minus).expect(403);
    assertThat(reduction.string("$.action")).isEqualTo("CONTROLLED_WRITE_OFF");
    String forReduction = approveFor(reduction);
    String forty = adjustment(morphine, mor, 40, "COUNT_CORRECTION", "Recount of the safe");
    Response notForIncrease =
        manager.post("/api/v1/stock/adjustments", forty, "X-Approval", forReduction).expect(403);
    assertThat(notForIncrease.string("$.reason")).isEqualTo("approval_required");
    assertThat(notForIncrease.string("$.action")).isEqualTo("CONTROLLED_ADJUSTMENT");
    String first =
        manager
            .post("/api/v1/stock/adjustments", fifty, "X-Approval", approveFor(controlled))
            .expect(201)
            .string("$.data.uid");
    assertThat(onHand(manager, morphine)).isEqualTo(99);

    // +1,000,000 amoxicillin (TZS 1bn at cost) is above the 50,000 limit; +5 (5,000) is not.
    String million = adjustment(amoxil, amx, 1_000_000, "COUNT_CORRECTION", "Delivery found");
    Response big = manager.post("/api/v1/stock/adjustments", million).expect(403);
    assertThat(big.string("$.reason")).isEqualTo("approval_required");
    assertThat(big.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(big.read("$.amount", Double.class)).isEqualTo(1_000_000_000.0);
    assertThat(onHand(manager, amoxil)).isEqualTo(100);
    String second =
        manager
            .post(
                "/api/v1/stock/adjustments",
                adjustment(amoxil, amx, 5, "COUNT_CORRECTION", "Box under the counter"))
            .expect(201)
            .string("$.data.uid");
    String third =
        manager
            .post(
                "/api/v1/stock/adjustments",
                adjustment(amoxil, amx, 5, "OTHER", "Second box under the counter"))
            .expect(201)
            .string("$.data.uid");
    assertThat(onHand(manager, amoxil)).isEqualTo(110);

    // Every increase says why: no note is 422, as for a reduction.
    Response unexplained =
        manager
            .post("/api/v1/stock/adjustments", adjustment(amoxil, amx, 1, "COUNT_CORRECTION", null))
            .expect(422);
    assertThat(unexplained.string("$.reason")).isEqualTo("note_required");
    assertThat(unexplained.string("$.field")).isEqualTo("note");

    // A loss reason cannot add stock; it still takes stock off.
    for (String loss : List.of("THEFT_LOSS", "DAMAGE", "EXPIRED_WRITE_OFF")) {
      Response refused =
          manager
              .post(
                  "/api/v1/stock/adjustments",
                  adjustment(amoxil, amx, 5, loss, "Found it after all"))
              .expect(422);
      assertThat(refused.string("$.reason")).isEqualTo("invalid_reason_code");
      assertThat(refused.string("$.field")).isEqualTo("reasonCode");
    }
    manager
        .post("/api/v1/stock/adjustments", adjustment(amoxil, amx, -5, "THEFT_LOSS", "Shoplifted"))
        .expect(201);
    assertThat(onHand(manager, amoxil)).isEqualTo(105);

    // Each adjustment, made seconds apart, has its own journal reference: its whole movement uid.
    List<String> uids = List.of(first, second, third);
    eventually(
        () ->
            admin
                    .get("/api/v1/journal?limit=100")
                    .expect(200)
                    .json()
                    .<List<Object>>read("$.data.items[?(@.sourceType == 'STOCK_ADJUSTMENT')]")
                    .size()
                >= 4);
    List<String> references =
        admin
            .get("/api/v1/journal?limit=100")
            .expect(200)
            .json()
            .read("$.data.items[?(@.sourceType == 'STOCK_ADJUSTMENT')].sourceReference");
    assertThat(references).doesNotHaveDuplicates();
    for (String uid : uids) {
      assertThat(references).contains("ADJ-" + uid.toUpperCase());
    }
  }

  @Test
  @DisplayName(
      "QA-STOCK-2: a batch at cost 0 is approved at what its units are worth at the product's"
          + " reference cost, adjusted or counted; the books still post its own cost")
  void costZeroBatches() {
    String amoxil = product("Amoxicillin 500mg", "PRESCRIPTION", 1_500);
    String zinc = product("Zinc 20mg", "OTC", 500);
    // Never bought at a cost, only opening stock at 0: valued at its Normal price (1,000).
    String freeZinc = opening(manager, zinc, "ZN-0", 10, 0).string("$.data.batchUid");
    Response normal =
        manager
            .post(
                "/api/v1/stock/adjustments",
                adjustment(zinc, freeZinc, 100, "COUNT_CORRECTION", "Found a carton"))
            .expect(403);
    assertThat(normal.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(normal.read("$.amount", Double.class)).isEqualTo(100_000.0);

    // A receipt with a bonus line at cost 0 beside the bought one.
    String supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Drugs\",\"paymentTerms\":\"COD\"}")
            .expect(201)
            .string("$.data.uid");
    manager
        .post(
            "/api/v1/goods-receipts",
            """
            {"supplierUid":"%s","supplierInvoiceNumber":"INV-Z1","lines":[
              {"productUid":"%s","batchNumber":"AMX-1","expiryDate":"%s","quantity":10,"unitCost":1500},
              {"productUid":"%s","batchNumber":"AMX-Z","expiryDate":"%s","quantity":1,"unitCost":0}]}
            """
                .formatted(
                    supplier,
                    amoxil,
                    LocalDate.now().plusYears(1),
                    amoxil,
                    LocalDate.now().plusMonths(3)))
        .expect(201);
    String bonus = batchUid(amoxil, "AMX-Z");
    String bought = batchUid(amoxil, "AMX-1");

    // +100,000 on the bonus batch: approved at the latest receipt cost, 150,000,000, not at 0.
    String found = adjustment(amoxil, bonus, 100_000, "COUNT_CORRECTION", "found");
    Response big = manager.post("/api/v1/stock/adjustments", found).expect(403);
    assertThat(big.string("$.reason")).isEqualTo("approval_required");
    assertThat(big.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(big.read("$.amount", Double.class)).isEqualTo(150_000_000.0);
    assertThat(big.string("$.reference")).contains("increase");
    assertThat(onHand(manager, amoxil)).isEqualTo(11);
    manager.post("/api/v1/stock/adjustments", found, "X-Approval", approveFor(big)).expect(201);
    assertThat(onHand(manager, amoxil)).isEqualTo(100_011);

    // Half of it taken back off: the same.
    String half = adjustment(amoxil, bonus, -50_000, "COUNT_CORRECTION", "Counted twice");
    Response off = manager.post("/api/v1/stock/adjustments", half).expect(403);
    assertThat(off.read("$.amount", Double.class)).isEqualTo(75_000_000.0);
    manager.post("/api/v1/stock/adjustments", half, "X-Approval", approveFor(off)).expect(201);

    // A stock-take line on the bonus batch: 50,000 short is 75,000,000, not 0.
    Response sheet = manager.post("/api/v1/stock-counts", "{}").expect(201);
    String count = sheet.string("$.data.uid");
    manager
        .put(
            "/api/v1/stock-counts/" + count + "/counts",
            "[{\"lineUid\":\"%s\",\"counted\":1}]".formatted(line(sheet, "AMX-Z")))
        .expect(200);
    Response counted = manager.post("/api/v1/stock-counts/" + count + "/post", "{}").expect(403);
    assertThat(counted.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(counted.read("$.amount", Double.class)).isEqualTo(75_000_000.0);
    manager
        .post("/api/v1/stock-counts/" + count + "/post", "{}", "X-Approval", approveFor(counted))
        .expect(200);
    assertThat(onHand(manager, amoxil)).isEqualTo(11);

    // Small changes under the limit still pass: +5 at 1,500 is 7,500, on either batch.
    manager
        .post(
            "/api/v1/stock/adjustments",
            adjustment(amoxil, bonus, 5, "COUNT_CORRECTION", "Box under the counter"))
        .expect(201);
    manager
        .post(
            "/api/v1/stock/adjustments",
            adjustment(amoxil, bought, 5, "COUNT_CORRECTION", "Second box under the counter"))
        .expect(201);
    assertThat(onHand(manager, amoxil)).isEqualTo(21);

    // The books post each change at its batch's own cost: the bonus batch's moved nothing, the
    // bought batch's +5 posted 7,500 on top of the receipt's 15,000.
    eventually(() -> inventoryLedger() == 22_500.0);
    assertThat(inventoryLedger()).isEqualTo(22_500.0);
  }

  private String batchUid(String product, String batch) {
    List<String> uids =
        manager
            .get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[?(@.batchNumber == '" + batch + "')].uid");
    return uids.getFirst();
  }

  private double inventoryLedger() {
    List<Object> balance =
        admin
            .get("/api/v1/accounts")
            .expect(200)
            .json()
            .read("$.data[?(@.code == '1200')].balance");
    return balance.isEmpty() ? 0.0 : Double.parseDouble(balance.getFirst().toString());
  }

  // ------------------------------------------------------------------ FRD-12 stock-takes

  @Test
  @DisplayName(
      "FRD-12: a count is blind until reviewed or posted; its loss needs a manager above the limit"
          + " and always for a controlled medicine")
  void blindCounts() {
    String amoxil = product("Amoxicillin 250mg", "PRESCRIPTION", 1_000);
    String pethidine = product("Pethidine 50mg", "CONTROLLED", 500);
    opening(manager, amoxil, "AMX-1", 100, 1_000);
    opening(manager, pethidine, "PET-1", 10, 500);

    Response sheet = manager.post("/api/v1/stock-counts", "{}").expect(201);
    String count = sheet.string("$.data.uid");
    assertThat(sheet.read("$.data.blind", Boolean.class)).isTrue();
    assertThat(sheet.json().<List<Object>>read("$.data.items[*].expected"))
        .allMatch(expected -> expected == null);
    String amxLine = line(sheet, "AMX-1");

    // Counted 40 short (40,000 at cost): the counter still sees no expected or variance.
    Response recorded =
        manager
            .put(
                "/api/v1/stock-counts/" + count + "/counts",
                "[{\"lineUid\":\"%s\",\"counted\":60}]".formatted(amxLine))
            .expect(200);
    assertThat(recorded.read("$.data.items[?(@.batchNumber == 'AMX-1')].counted", List.class))
        .containsExactly(60);
    assertThat(recorded.read("$.data.items[?(@.batchNumber == 'AMX-1')].variance", List.class))
        .containsExactly((Object) null);
    assertThat(recorded.string("$.data.varianceValue")).isNull();
    Response got = manager.get("/api/v1/stock-counts/" + count).expect(200);
    assertThat(got.read("$.data.items[?(@.batchNumber == 'AMX-1')].expected", List.class))
        .containsExactly((Object) null);
    assertThat(
            manager.get("/api/v1/stock-counts").expect(200).string("$.data.items[0].varianceValue"))
        .isNull();

    // The reviewer sees the expected quantities and the loss.
    Response review = manager.get("/api/v1/stock-counts/" + count + "/review").expect(200);
    assertThat(review.read("$.data.blind", Boolean.class)).isFalse();
    assertThat(review.read("$.data.items[?(@.batchNumber == 'AMX-1')].expected", List.class))
        .containsExactly(100);
    assertThat(review.read("$.data.lossValue", Double.class)).isEqualTo(40_000.0);

    // Below the limit: posted without a manager, and the posted count shows everything.
    Response posted = manager.post("/api/v1/stock-counts/" + count + "/post", "{}").expect(200);
    assertThat(posted.string("$.data.status")).isEqualTo("POSTED");
    assertThat(posted.read("$.data.items[?(@.batchNumber == 'AMX-1')].variance", List.class))
        .containsExactly(-40);
    assertThat(
            manager
                .get("/api/v1/stock-counts/" + count)
                .expect(200)
                .read("$.data.items[?(@.batchNumber == 'AMX-1')].expected", List.class))
        .containsExactly(100);

    // Next count: 55 more short is above the limit; one pethidine short is controlled.
    Response second = manager.post("/api/v1/stock-counts", "{}").expect(201);
    String next = second.string("$.data.uid");
    manager
        .put(
            "/api/v1/stock-counts/" + next + "/counts",
            "[{\"lineUid\":\"%s\",\"counted\":5}]".formatted(line(second, "AMX-1")))
        .expect(200);
    Response above = manager.post("/api/v1/stock-counts/" + next + "/post", "{}").expect(403);
    assertThat(above.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(above.read("$.amount", Double.class)).isEqualTo(55_000.0);
    manager
        .put(
            "/api/v1/stock-counts/" + next + "/counts",
            "[{\"lineUid\":\"%s\",\"counted\":9}]".formatted(line(second, "PET-1")))
        .expect(200);
    Response controlled = manager.post("/api/v1/stock-counts/" + next + "/post", "{}").expect(403);
    assertThat(controlled.string("$.action")).isEqualTo("CONTROLLED_WRITE_OFF");
    assertThat(controlled.read("$.amount", Double.class)).isEqualTo(55_500.0);
    manager
        .post("/api/v1/stock-counts/" + next + "/post", "{}", "X-Approval", approveFor(controlled))
        .expect(200);
    assertThat(onHand(manager, amoxil)).isEqualTo(5);
    assertThat(onHand(manager, pethidine)).isEqualTo(9);
  }

  // ------------------------------------------------------------------ FRD-11 opening stock

  @Test
  @DisplayName(
      "FRD-11: opening stock is free until the branch trades, then needs a manager; it never"
          + " re-costs a batch")
  void openingStockOnlyDuringSetUp() {
    String ors = product("ORS sachet", "OTC", 300);
    opening(manager, ors, "ORS-1", 10, 300);
    // Into the same batch at another cost: refused, not averaged in.
    Response differs =
        manager.post("/api/v1/stock/opening", openingBody(ors, "ORS-1", 5, 350)).expect(422);
    assertThat(differs.string("$.reason")).isEqualTo("batch_cost_differs");
    assertThat(differs.read("$.batchUnitCost", Double.class)).isEqualTo(300.0);
    opening(manager, ors, "ORS-1", 5, 300);

    // The branch receives goods: from now on opening stock needs a manager.
    String supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Drugs\",\"paymentTerms\":\"COD\"}")
            .expect(201)
            .string("$.data.uid");
    manager
        .post(
            "/api/v1/goods-receipts",
            """
            {"supplierUid":"%s","supplierInvoiceNumber":"INV-1","lines":[
              {"productUid":"%s","batchNumber":"ORS-2","expiryDate":"%s","quantity":4,"unitCost":300}]}
            """
                .formatted(supplier, ors, LocalDate.now().plusYears(1)))
        .expect(201);
    String late = openingBody(ors, "ORS-3", 6, 300);
    Response refused = manager.post("/api/v1/stock/opening", late).expect(403);
    assertThat(refused.string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("LATE_OPENING_STOCK");
    manager.post("/api/v1/stock/opening", late, "X-Approval", approveFor(refused)).expect(201);
    assertThat(onHand(manager, ors)).isEqualTo(25);
  }

  // ------------------------------------------------------------------ FRD-2 repacks

  @Test
  @DisplayName(
      "FRD-2: a repack follows its recipe exactly and never makes a controlled input into a"
          + " lower class")
  void repacksFollowTheRecipe() {
    String box = product("Tramadol box of 10 strips", "CONTROLLED", 2_000);
    String strip = product("Tramadol strip", "OTC", 200);
    opening(manager, box, "TR-1", 5, 2_000);
    String breakBulk =
        """
        {"type":"BREAK_BULK","inputs":[{"productUid":"%s","quantity":%d}],
         "output":{"productUid":"%s","quantity":%d}}
        """;
    // No pack link: there is no recipe.
    assertThat(
            manager
                .post("/api/v1/stock/transformations", breakBulk.formatted(box, 1, strip, 10))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("no_recipe");
    admin
        .put(
            "/api/v1/pack-links",
            "{\"packProductUid\":\"%s\",\"unitProductUid\":\"%s\",\"unitsPerPack\":10}"
                .formatted(box, strip))
        .expect(200);
    // One box makes exactly ten strips.
    assertThat(
            manager
                .post("/api/v1/stock/transformations", breakBulk.formatted(box, 1, strip, 12))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("recipe_mismatch");
    assertThat(
            manager
                .post("/api/v1/stock/transformations", breakBulk.formatted(box, 2, strip, 10))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("recipe_mismatch");
    // A controlled box cannot become OTC strips; as controlled strips it can.
    Response downgrade =
        manager
            .post("/api/v1/stock/transformations", breakBulk.formatted(box, 1, strip, 10))
            .expect(422);
    assertThat(downgrade.string("$.reason")).isEqualTo("schedule_downgrade");
    changeSchedule(
            strip,
            "CONTROLLED",
            approveFor(manager.in(tenant, null), changeSchedule(strip, "CONTROLLED", null)))
        .expect(200);
    manager
        .post("/api/v1/stock/transformations", breakBulk.formatted(box, 1, strip, 10))
        .expect(201);
    assertThat(onHand(manager, strip)).isEqualTo(10);
  }

  // ------------------------------------------------------------------ FRD-6 schedule changes

  @Test
  @DisplayName(
      "FRD-6: a class change needs a manager and is audited; the register lists every product"
          + " ever controlled")
  void scheduleChanges() {
    String codeine = product("Codeine 30mg", "CONTROLLED", 150);
    opening(manager, codeine, "COD-1", 10, 150);
    Response refused = changeSchedule(codeine, "OTC", null).expect(403);
    assertThat(refused.string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("SCHEDULE_CHANGE");
    // Asked where the change is made (the catalogue, no branch): an approval is bound to it.
    changeSchedule(codeine, "OTC", approveFor(manager.in(tenant, null), refused)).expect(200);
    assertThat(admin.get("/api/v1/products/" + codeine).expect(200).string("$.data.schedule"))
        .isEqualTo("OTC");

    Response audit =
        admin.get("/api/v1/audit?action=SCHEDULE_CHANGED&entityUid=" + codeine).expect(200);
    assertThat(audit.string("$.data.items[0].before.schedule")).isEqualTo("CONTROLLED");
    assertThat(audit.string("$.data.items[0].after.schedule")).isEqualTo("OTC");

    // Still on the register, with its movements, though OTC now.
    Response register = manager.get("/api/v1/controlled-drugs").expect(200);
    assertThat(
            register.read(
                "$.data.items[?(@.productUid == '" + codeine + "')].controlledNow", List.class))
        .containsExactly(false);
    assertThat(
            manager
                .get("/api/v1/controlled-drugs/" + codeine + "/register")
                .expect(200)
                .read("$.data.items[0].quantityIn", Integer.class))
        .isEqualTo(10);

    // A product import that changes a class is refused without an approval.
    byte[] file =
        ("Code,Name,Type,Generic name,Dosage form,Schedule,Cost,Price\r\n"
                + "%s,Codeine 30mg,MEDICINE,Codeine 30mg,TABLET,CONTROLLED,150,300"
                    .formatted(sku(codeine)))
            .getBytes(StandardCharsets.UTF_8);
    Response imported = admin.upload("/api/v1/products/import", "products.csv", file).expect(200);
    assertThat((Boolean) imported.json().read("$.data.saved")).isFalse();
    assertThat(imported.json().<List<String>>read("$.data.problems[*].reason"))
        .contains("approval_required");
  }

  @Test
  @DisplayName(
      "QA-IMP-2: a product import moving Paracetamol to PRESCRIPTION and Morphine CONTROLLED to OTC"
          + " needs an approval for each class it names, morphine on its own; the first row's"
          + " approval, or the other one alone, is refused; with both it saves both rows")
  void scheduleChangeImport() {
    String paracetamol = product("Paracetamol 500mg", "OTC", 150);
    String morphine = product("Morphine 10mg", "CONTROLLED", 200);
    String para = sku(paracetamol);
    String mor = sku(morphine);
    byte[] file =
        ("Code,Name,Type,Generic name,Dosage form,Schedule,Cost,Price\r\n"
                + "%s,Paracetamol 500mg,MEDICINE,Paracetamol 500mg,TABLET,PRESCRIPTION,150,300\r\n"
                + "%s,Morphine 10mg,MEDICINE,Morphine 10mg,TABLET,OTC,200,400\r\n")
            .formatted(para, mor)
            .getBytes(StandardCharsets.UTF_8);
    // Imported from the catalogue, without a branch: the approvals are asked without one too.
    Api editor = manager.in(tenant, null);

    Response check = editor.upload("/api/v1/products/import/check", "products.csv", file);
    assertThat(check.expect(200).json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_required", "approval_required");
    // Approved for the whole file, not row by row.
    assertThat(check.json().<List<Integer>>read("$.data.problems[*].row"))
        .containsExactly((Integer) null, (Integer) null);
    assertThat(check.json().<List<Object>>read("$.data.approvals")).hasSize(2);
    // The controlled medicine's change has an approval of its own that names it.
    assertThat(check.string("$.data.approvals[0].action")).isEqualTo("SCHEDULE_CHANGE");
    assertThat(check.read("$.data.approvals[0].amount", Double.class)).isZero();
    String controlled = check.string("$.data.approvals[0].reference");
    assertThat(controlled)
        .startsWith("1 controlled: Morphine 10mg (" + mor + "): CONTROLLED → OTC #");
    assertThat(check.json().<List<String>>read("$.data.approvals[0].items"))
        .containsExactly("Morphine 10mg (" + mor + "): CONTROLLED → OTC");
    assertThat(check.read("$.data.approvals[0].itemCount", Integer.class)).isEqualTo(1);
    String others = check.string("$.data.approvals[1].reference");
    assertThat(others).startsWith("Paracetamol 500mg (" + para + "): OTC → PRESCRIPTION #");
    assertThat(check.json().<List<String>>read("$.data.approvals[1].items"))
        .containsExactly("Paracetamol 500mg (" + para + "): OTC → PRESCRIPTION");
    assertThat(check.optional("$.data.approvals[0].branchUid")).isNull();

    // The approval the first row used to name covers nothing of this file: refused, nothing saved.
    String firstRow =
        approval(editor, "SCHEDULE_CHANGE", 0, "Paracetamol 500mg: OTC to PRESCRIPTION");
    // Nor does the paracetamol's approval alone cover the morphine.
    String othersOnly = approval(editor, "SCHEDULE_CHANGE", 0, others);
    for (String wrong : List.of(firstRow, othersOnly)) {
      Response refused =
          editor
              .upload("/api/v1/products/import", "products.csv", file, "X-Approval", wrong)
              .expect(200);
      assertThat(refused.read("$.data.saved", Boolean.class)).isFalse();
      assertThat(refused.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("approval_invalid");
      assertThat(refused.string("$.data.problems[0].approval.reference")).isEqualTo(controlled);
      assertThat(schedule(morphine)).isEqualTo("CONTROLLED");
      assertThat(schedule(paracetamol)).isEqualTo("OTC");
    }

    String forMorphine = approval(editor, "SCHEDULE_CHANGE", 0, controlled);
    Response saved =
        editor
            .upload(
                "/api/v1/products/import",
                "products.csv",
                file,
                "X-Approval",
                forMorphine + ", " + approval(editor, "SCHEDULE_CHANGE", 0, others))
            .expect(200);
    assertThat(saved.read("$.data.saved", Boolean.class)).isTrue();
    assertThat(schedule(paracetamol)).isEqualTo("PRESCRIPTION");
    assertThat(schedule(morphine)).isEqualTo("OTC");
  }

  @Test
  @DisplayName(
      "QA-IMP-2: a class-change file changed after its approval (same first row, another second"
          + " row) is refused and nothing is saved; the file approved still imports")
  void changedFileIsRefused() {
    String codeine = product("Codeine 30mg", "OTC", 150);
    String tramadol = product("Tramadol 50mg", "OTC", 200);
    String aspirin = product("Aspirin 300mg", "OTC", 50);
    String header = "Code,Name,Type,Generic name,Dosage form,Schedule,Cost,Price\r\n";
    String first = "%s,Codeine 30mg,MEDICINE,Codeine 30mg,TABLET,PRESCRIPTION,150,300\r\n";
    byte[] approved =
        (header + first + "%s,Tramadol 50mg,MEDICINE,Tramadol 50mg,TABLET,PRESCRIPTION,200,400\r\n")
            .formatted(sku(codeine), sku(tramadol))
            .getBytes(StandardCharsets.UTF_8);
    byte[] changed =
        (header + first + "%s,Aspirin 300mg,MEDICINE,Aspirin 300mg,TABLET,PRESCRIPTION,50,100\r\n")
            .formatted(sku(codeine), sku(aspirin))
            .getBytes(StandardCharsets.UTF_8);
    Api editor = manager.in(tenant, null);

    Response check = editor.upload("/api/v1/products/import/check", "products.csv", approved);
    String reference = check.expect(200).string("$.data.approvals[0].reference");
    assertThat(reference)
        .startsWith("Codeine 30mg (" + sku(codeine) + "): OTC → PRESCRIPTION and 1 more #");
    assertThat(check.json().<List<String>>read("$.data.approvals[0].items"))
        .containsExactly(
            "Codeine 30mg (" + sku(codeine) + "): OTC → PRESCRIPTION",
            "Tramadol 50mg (" + sku(tramadol) + "): OTC → PRESCRIPTION");
    // The other file starts the same way and counts as many changes, but is another file.
    Response other = editor.upload("/api/v1/products/import/check", "products.csv", changed);
    assertThat(other.expect(200).string("$.data.approvals[0].reference"))
        .startsWith("Codeine 30mg (" + sku(codeine) + "): OTC → PRESCRIPTION and 1 more #")
        .isNotEqualTo(reference);

    String token = approval(editor, "SCHEDULE_CHANGE", 0, reference);
    Response refused =
        editor
            .upload("/api/v1/products/import", "products.csv", changed, "X-Approval", token)
            .expect(200);
    assertThat(refused.read("$.data.saved", Boolean.class)).isFalse();
    assertThat(refused.json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_invalid");
    assertThat(schedule(codeine)).isEqualTo("OTC");
    assertThat(schedule(aspirin)).isEqualTo("OTC");

    // Nothing was saved, so the approval is still unused: the file it was given for imports.
    Response saved =
        editor
            .upload("/api/v1/products/import", "products.csv", approved, "X-Approval", token)
            .expect(200);
    assertThat(saved.read("$.data.saved", Boolean.class)).isTrue();
    assertThat(schedule(codeine)).isEqualTo("PRESCRIPTION");
    assertThat(schedule(tramadol)).isEqualTo("PRESCRIPTION");
    assertThat(schedule(aspirin)).isEqualTo("OTC");
  }

  @Test
  @DisplayName(
      "QA-IMP-2, QA-STOCK-5: late opening stock is approved for what it is worth, a cost-0 line"
          + " valued as a write-off is, naming what it adds; an import for the whole file's total"
          + " and only that file")
  void lateOpeningStockApproval() {
    String paracetamol = product("Paracetamol 500mg", "OTC", 1_000);
    String morphine = product("Morphine 10mg", "CONTROLLED", 3_000);
    String amoxicillin = product("Amoxicillin 500mg", "OTC", 1_500);
    opening(manager, paracetamol, "PCM-1", 10, 1_000);
    // The branch receives goods: from now on opening stock needs a manager.
    String supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Drugs\",\"paymentTerms\":\"COD\"}")
            .expect(201)
            .string("$.data.uid");
    manager
        .post(
            "/api/v1/goods-receipts",
            """
            {"supplierUid":"%s","supplierInvoiceNumber":"INV-1","lines":[
              {"productUid":"%s","batchNumber":"AMX-1","expiryDate":"%s","quantity":4,"unitCost":1500}]}
            """
                .formatted(supplier, amoxicillin, LocalDate.now().plusYears(1)))
        .expect(201);

    // One line at cost 0: valued at the latest receipt cost, 100,000 × 1,500, and named.
    String free = openingBody(amoxicillin, "AMX-2", 100_000, 0);
    Response single = manager.post("/api/v1/stock/opening", free).expect(403);
    assertThat(single.string("$.action")).isEqualTo("LATE_OPENING_STOCK");
    assertThat(single.read("$.amount", Double.class)).isEqualTo(150_000_000.0);
    assertThat(single.string("$.reference"))
        .isEqualTo("Opening stock Amoxicillin 500mg (" + sku(amoxicillin) + ") AMX-2 × 100000");

    String expiry = LocalDate.now().plusYears(1).toString();
    String header = "Code,Batch number,Expiry date,Quantity,Unit cost\r\n";
    String first = sku(paracetamol) + ",PCM-9," + expiry + ",1,1\r\n";
    byte[] file =
        (header
                + first
                + sku(morphine)
                + ",MOR-9,"
                + expiry
                + ",1000,3000\r\n"
                + sku(amoxicillin)
                + ",AMX-9,"
                + expiry
                + ",10,0\r\n")
            .getBytes(StandardCharsets.UTF_8);
    String base = "/api/v1/stock/opening/import";

    // The whole file's value: paracetamol at its average cost (a cost of 1 says nothing of its
    // worth), 1,000 morphine at 3,000, amoxicillin at its receipt cost; one approval, on the file.
    Response check = manager.upload(base + "/check", "stock.csv", file).expect(200);
    assertThat(check.json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_required");
    assertThat(check.json().<List<Integer>>read("$.data.problems[*].row"))
        .containsExactly((Integer) null);
    assertThat(check.json().<List<Object>>read("$.data.approvals")).hasSize(1);
    assertThat(check.string("$.data.approvals[0].action")).isEqualTo("LATE_OPENING_STOCK");
    double total = check.read("$.data.approvals[0].amount", Double.class);
    assertThat(total).isEqualTo(1_000.0 + 3_000_000.0 + 15_000.0);
    String reference = check.string("$.data.approvals[0].reference");
    assertThat(reference)
        .startsWith(
            "Opening stock: Paracetamol 500mg (" + sku(paracetamol) + ") PCM-9 × 1 and 2 more #");
    assertThat(check.json().<List<String>>read("$.data.approvals[0].items"))
        .containsExactly(
            "Paracetamol 500mg (" + sku(paracetamol) + ") PCM-9 × 1 = 1000.00",
            "Morphine 10mg (" + sku(morphine) + ") MOR-9 × 1000 = 3000000.00",
            "Amoxicillin 500mg (" + sku(amoxicillin) + ") AMX-9 × 10 = 15000.00");
    assertThat(check.string("$.data.approvals[0].branchUid")).isEqualTo(hq);

    // The first row's value, or the old generic reference: refused, and no morphine goes in.
    for (String wrong :
        List.of(
            approval(manager, "LATE_OPENING_STOCK", 1, reference),
            approval(manager, "LATE_OPENING_STOCK", 1, "Opening stock IMPORT"))) {
      Response refused = manager.upload(base, "stock.csv", file, "X-Approval", wrong).expect(200);
      assertThat(refused.read("$.data.saved", Boolean.class)).isFalse();
      assertThat(refused.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("approval_invalid");
      assertThat(onHand(manager, morphine)).isZero();
    }

    // The file's approval does not cover another file that starts the same way and has as many
    // rows, though worth less.
    String token = approval(manager, "LATE_OPENING_STOCK", total, reference);
    byte[] changed =
        (header
                + first
                + sku(morphine)
                + ",MOR-9,"
                + expiry
                + ",1,3000\r\n"
                + sku(amoxicillin)
                + ",AMX-9,"
                + expiry
                + ",10,0\r\n")
            .getBytes(StandardCharsets.UTF_8);
    Response otherCheck = manager.upload(base + "/check", "stock.csv", changed).expect(200);
    assertThat(otherCheck.string("$.data.approvals[0].reference"))
        .startsWith(
            "Opening stock: Paracetamol 500mg (" + sku(paracetamol) + ") PCM-9 × 1 and 2 more #")
        .isNotEqualTo(reference);
    assertThat(otherCheck.read("$.data.approvals[0].amount", Double.class)).isLessThan(total);
    Response other = manager.upload(base, "stock.csv", changed, "X-Approval", token).expect(200);
    assertThat(other.read("$.data.saved", Boolean.class)).isFalse();
    assertThat(other.json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_invalid");
    assertThat(onHand(manager, morphine)).isZero();

    // It covers its own file: every row saved.
    Response saved = manager.upload(base, "stock.csv", file, "X-Approval", token).expect(200);
    assertThat(saved.read("$.data.saved", Boolean.class)).isTrue();
    assertThat(onHand(manager, morphine)).isEqualTo(1_000);
    assertThat(onHand(manager, paracetamol)).isEqualTo(11);
    assertThat(onHand(manager, amoxicillin)).isEqualTo(14);
  }

  private String schedule(String product) {
    return admin.get("/api/v1/products/" + product).expect(200).string("$.data.schedule");
  }

  /** The owner's approval, on the screen of {@code at}, of {@code action} for {@code reference}. */
  private String approval(Api at, String action, Number amount, String reference) {
    return at.post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(action, amount, reference, adminEmail, ADMIN_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  // ------------------------------------------------------------------ FRD-15 transfers

  @Test
  @DisplayName(
      "FRD-15: the sender cannot receive; units short are the sender's loss at cost, approved above"
          + " the limit; overdue transfers are listed")
  void transfers() {
    String arusha =
        admin
            .post("/api/v1/branches", "{\"code\":\"AR\",\"name\":\"Arusha\"}")
            .expect(201)
            .string("$.data.uid");
    Api managerArusha = manager.in(tenant, arusha);
    Api adminArusha = admin.in(tenant, arusha);
    String insulin = product("Insulin 10ml", "PRESCRIPTION", 10_000);
    opening(manager, insulin, "INS-1", 20, 10_000);

    String first = dispatch(manager, arusha, insulin, 5);
    // The manager who sent it cannot confirm its arrival, at either end.
    Response self = managerArusha.post("/api/v1/transfers/" + first + "/receive", null).expect(422);
    assertThat(self.string("$.reason")).isEqualTo("receiver_is_sender");

    // Four of five arrive: a note is required; 10,000 short is below the limit.
    String four =
        """
        {"note":%s,"lines":[{"productUid":"%s","receivedQuantity":4}]}
        """;
    assertThat(
            adminArusha
                .post("/api/v1/transfers/" + first + "/receive", four.formatted("null", insulin))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("note_required");
    Response received =
        adminArusha
            .post(
                "/api/v1/transfers/" + first + "/receive",
                four.formatted("\"Box crushed in the bus\"", insulin))
            .expect(200);
    assertThat(received.read("$.data.lines[0].receivedQuantity", Integer.class)).isEqualTo(4);
    assertThat(received.string("$.data.receivedBy")).isEqualTo(adminEmail);
    assertThat(onHand(adminArusha, insulin)).isEqualTo(4);
    // The sender's books: 20 − 5 dispatched; the one short comes back and is written off there.
    assertThat(onHand(manager, insulin)).isEqualTo(15);
    Response losses =
        manager
            .get("/api/v1/stock/movements?productUid=" + insulin + "&type=ADJUSTMENT")
            .expect(200);
    assertThat(losses.read("$.data.items[0].quantityChange", Integer.class)).isEqualTo(-1);
    assertThat(losses.string("$.data.items[0].reasonCode")).isEqualTo("THEFT_LOSS");
    assertThat(losses.string("$.data.items[0].note")).contains("Box crushed");
    // The ledger posts the loss against the sending branch.
    eventually(
        () ->
            admin
                    .get("/api/v1/journal")
                    .expect(200)
                    .json()
                    .<List<Object>>read(
                        "$.data.items[?(@.branchUid == '"
                            + hq
                            + "' && @.description =~ /.*THEFT_LOSS.*/)]")
                    .size()
                == 1);

    // Six short at 10,000 is above the limit: a manager approves the shortfall.
    String second = dispatch(manager, arusha, insulin, 8);
    String twoOfEight =
        "{\"note\":\"Missing on arrival\",\"lines\":[{\"productUid\":\"%s\",\"receivedQuantity\":2}]}"
            .formatted(insulin);
    Response shortfall =
        adminArusha.post("/api/v1/transfers/" + second + "/receive", twoOfEight).expect(403);
    assertThat(shortfall.string("$.action")).isEqualTo("TRANSFER_SHORTFALL");
    assertThat(shortfall.read("$.amount", Double.class)).isEqualTo(60_000.0);
    String token =
        admin
            .in(tenant, arusha)
            .post(
                "/api/v1/approvals",
                "{\"action\":\"TRANSFER_SHORTFALL\",\"amount\":60000,\"reference\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                    .formatted(shortfall.string("$.reference"), managerLogin, MANAGER_PASSWORD))
            .expect(201)
            .string("$.data.token");
    adminArusha
        .post("/api/v1/transfers/" + second + "/receive", twoOfEight, "X-Approval", token)
        .expect(200);
    assertThat(onHand(adminArusha, insulin)).isEqualTo(6);
    assertThat(onHand(manager, insulin)).isEqualTo(7);

    // A transfer in transit for ten days is overdue at a week, not at a month.
    String third = dispatch(manager, arusha, insulin, 1);
    backdate(third, 10);
    Response overdue = manager.get("/api/v1/transfers?overdue=true").expect(200);
    assertThat(overdue.json().<List<String>>read("$.data.items[*].uid")).containsExactly(third);
    assertThat(overdue.read("$.data.items[0].daysInTransit", Integer.class)).isEqualTo(10);
    assertThat(
            adminArusha
                .get("/api/v1/transfers?overdue=true&direction=INCOMING&days=7")
                .expect(200)
                .json()
                .<List<String>>read("$.data.items[*].uid"))
        .containsExactly(third);
    assertThat(
            manager
                .get("/api/v1/transfers?overdue=true&days=30")
                .expect(200)
                .json()
                .<List<String>>read("$.data.items[*].uid"))
        .isEmpty();
    assertThat(manager.get("/api/v1/transfers?overdue=true&days=0").expect(422).string("$.reason"))
        .isEqualTo("invalid_days");
  }

  // ------------------------------------------------------------------ helpers

  /**
   * A manager-approval token from the owner for the manager's request that {@code refused} asked
   * approval for: its action, amount and reference (an approval covers only its request,
   * QA-APPR-1).
   */
  private String approveFor(Response refused) {
    return approveFor(manager, refused);
  }

  private String approveFor(Api at, Response refused) {
    refused.expect(403);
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

  private String product(String name, String schedule, int cost) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"%s",
             "sellingPrice":%d,"costPrice":%d}
            """
                .formatted(name, name, schedule, cost * 2, cost))
        .expect(201)
        .string("$.data.uid");
  }

  private String sku(String product) {
    return admin.get("/api/v1/products/" + product).expect(200).string("$.data.sku");
  }

  /** Changes the product's class through the product form, as the manager would. */
  private Response changeSchedule(String product, String schedule, String approval) {
    Response current = admin.get("/api/v1/products/" + product).expect(200);
    String body =
        """
        {"name":"%s","genericName":"%s","sku":"%s","dosageForm":"TABLET","schedule":"%s",
         "sellingPrice":%s,"costPrice":%s,"active":true,"version":%d}
        """
            .formatted(
                current.string("$.data.name"),
                current.string("$.data.genericName"),
                current.string("$.data.sku"),
                schedule,
                current.read("$.data.sellingPrice", Double.class),
                current.read("$.data.costPrice", Double.class),
                current.read("$.data.version", Integer.class));
    Api editor = manager.in(tenant, null);
    return approval == null
        ? editor.put("/api/v1/products/" + product, body)
        : editor.put("/api/v1/products/" + product, body, "X-Approval", approval);
  }

  private static String openingBody(String product, String batch, int quantity, int cost) {
    return """
        {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":%d,"unitCost":%d}
        """
        .formatted(product, batch, LocalDate.now().plusYears(1), quantity, cost);
  }

  private static Response opening(Api till, String product, String batch, int quantity, int cost) {
    return till.post("/api/v1/stock/opening", openingBody(product, batch, quantity, cost))
        .expect(201);
  }

  private static String adjustment(String product, String batch, int change, String note) {
    return adjustment(product, batch, change, "DAMAGE", note);
  }

  private static String adjustment(
      String product, String batch, int change, String reason, String note) {
    return """
        {"productUid":"%s","batchUid":"%s","quantityChange":%d,"reasonCode":"%s","note":%s}
        """
        .formatted(product, batch, change, reason, note == null ? "null" : "\"" + note + "\"");
  }

  private static String line(Response sheet, String batch) {
    List<String> uids = sheet.json().read("$.data.items[?(@.batchNumber == '" + batch + "')].uid");
    return uids.getFirst();
  }

  private static int onHand(Api till, String product) {
    List<Integer> quantities =
        till.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[*].quantity");
    return quantities.stream().mapToInt(Integer::intValue).sum();
  }

  private static String dispatch(Api from, String to, String product, int quantity) {
    return from.post(
            "/api/v1/transfers",
            "{\"toBranchUid\":\"%s\",\"lines\":[{\"productUid\":\"%s\",\"quantity\":%d}]}"
                .formatted(to, product, quantity))
        .expect(201)
        .string("$.data.uid");
  }

  /** Moves a transfer's dispatch back {@code days} days, as if it had long been on the road. */
  private void backdate(String transfer, int days) {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement scope =
          connection.prepareStatement("select set_config('pharmacy.tenant_uid', ?, true)")) {
        scope.setString(1, tenant);
        scope.execute();
      }
      try (PreparedStatement update =
          connection.prepareStatement(
              "update inventory.transfers set created_at = created_at - make_interval(days => ?)"
                  + " where uid = ?::uuid")) {
        update.setInt(1, days);
        update.setString(2, transfer);
        assertThat(update.executeUpdate()).isEqualTo(1);
      }
      connection.commit();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }
}
