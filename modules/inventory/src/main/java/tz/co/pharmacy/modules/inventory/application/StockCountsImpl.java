package tz.co.pharmacy.modules.inventory.application;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.inventory.domain.Batch;
import tz.co.pharmacy.modules.inventory.domain.ProductRecord;
import tz.co.pharmacy.modules.inventory.domain.StockCount;
import tz.co.pharmacy.modules.inventory.domain.StockCountLine;
import tz.co.pharmacy.modules.inventory.domain.StockLevel;
import tz.co.pharmacy.modules.inventory.persistence.BatchRepository;
import tz.co.pharmacy.modules.inventory.persistence.ProductRecordRepository;
import tz.co.pharmacy.modules.inventory.persistence.StockCountRepository;
import tz.co.pharmacy.modules.inventory.persistence.StockLevelRepository;
import tz.co.pharmacy.modules.inventory.ports.inbound.AdjustStockCommand;
import tz.co.pharmacy.modules.inventory.ports.inbound.AdjustmentReason;
import tz.co.pharmacy.modules.inventory.ports.inbound.StockCounts;
import tz.co.pharmacy.modules.inventory.ports.inbound.StockService;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.DocumentNumbers;
import tz.co.pharmacy.platform.persistence.Keyset;
import tz.co.pharmacy.platform.persistence.Specs;

@Service
@RequiredArgsConstructor
class StockCountsImpl implements StockCounts {

  private final StockCountRepository counts;
  private final StockLevelRepository levels;
  private final ProductRecordRepository products;
  private final StockService stock;
  private final BatchRepository batches;
  private final DocumentNumbers documentNumbers;
  private final Clock clock;
  private final StockControls controls;

  @Override
  @Transactional
  public StockCountView start(String note) {
    UUID branch = ExecutionContext.requireBranch();
    StockCount count =
        new StockCount(
            documentNumbers.format("CNT", 6), branch, Checks.optionalText(note, "note", 500));
    Map<UUID, ProductRecord> byUid =
        products.findAll().stream()
            .collect(
                Collectors.toMap(ProductRecord::getProductUid, Function.identity(), (a, b) -> a));
    // The sheet's order, the same in every view: product name, then earliest expiry, then batch.
    List<StockLevel> onHand = new ArrayList<>(levels.allOnHand(branch));
    onHand.sort(
        java.util.Comparator.comparing(
                (StockLevel l) ->
                    byUid.containsKey(l.getProductUid())
                        ? byUid.get(l.getProductUid()).getName()
                        : "",
                String.CASE_INSENSITIVE_ORDER)
            .thenComparing(
                l -> l.getBatch().getExpiryDate(),
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
            .thenComparing(l -> l.getBatch().getBatchNumber()));
    for (StockLevel level : onHand) {
      ProductRecord product = byUid.get(level.getProductUid());
      if (product == null || product.serialTracked()) {
        continue;
      }
      count.addLine(
          new StockCountLine(
              product.getProductUid(),
              product.getName(),
              level.getBatch().getUid(),
              level.getBatch().getBatchNumber(),
              level.getBatch().getExpiryDate(),
              level.getBatch().getUnitCost(),
              level.getQuantity()));
    }
    return view(counts.save(count), true, true);
  }

  @Override
  @Transactional(readOnly = true)
  public Page<StockCountView> list(PageQuery query) {
    UUID branch = ExecutionContext.requireBranch();
    Map<UUID, Integer> now = levelsNow(branch);
    return Keyset.page(
        counts,
        Specs.equal("branchUid", branch),
        query,
        c -> view(c, false, "OPEN".equals(c.getStatus()) ? now : null, blind(c, false)));
  }

  @Override
  @Transactional(readOnly = true)
  public StockCountView get(UUID uid) {
    StockCount count = count(uid);
    return view(count, true, blind(count, false));
  }

  @Override
  @Transactional(readOnly = true)
  public StockCountView review(UUID uid) {
    return view(count(uid), true, false);
  }

  @Override
  @Transactional
  public StockCountView record(UUID uid, List<CountEntry> entries) {
    StockCount count = open(uid);
    Map<UUID, StockCountLine> lines =
        count.getLines().stream().collect(Collectors.toMap(StockCountLine::getUid, l -> l));
    List<CountEntry> given = entries == null ? List.of() : entries;
    for (int i = 0; i < given.size(); i++) {
      CountEntry entry = given.get(i);
      StockCountLine line = lines.get(entry.lineUid());
      if (line == null) {
        throw Refusal.invalid(
            "line_not_found", "The line is not on this count.", "entries[" + i + "]");
      }
      if (entry.counted() != null && entry.counted() < 0) {
        throw Refusal.invalid(
            "invalid_quantity", "A count cannot be negative.", "entries[" + i + "].counted");
      }
      line.counted(entry.counted());
    }
    return view(count, true, true);
  }

  /**
   * MON-6: the stock kept moving while the sheet was being counted (sales, receipts, transfers), so
   * each counted line is set against the book quantity now, expected + what moved since the sheet:
   * correction = counted − (expected + moved). Ten sold during the count and counted ten fewer
   * posts nothing; a batch sold out meanwhile and counted 0 stays postable. Each level is read
   * under the product's lock, as every stock write takes it, products in a fixed order.
   */
  @Override
  @Transactional
  public StockCountView post(UUID uid) {
    StockCount count = open(uid);
    UUID branch = count.getBranchUid();
    List<StockCountLine> counted =
        count.getLines().stream()
            .filter(line -> line.getCounted() != null)
            .sorted(
                java.util.Comparator.comparing(StockCountLine::getProductUid)
                    .thenComparing(StockCountLine::getBatchUid))
            .toList();
    Map<StockCountLine, Batch> batchOf = new java.util.HashMap<>();
    BigDecimal loss = BigDecimal.ZERO;
    BigDecimal gain = BigDecimal.ZERO;
    boolean controlledLoss = false;
    boolean controlledGain = false;
    for (StockCountLine line : counted) {
      products.lockSnapshot(line.getProductUid());
      Batch batch =
          batches
              .findByUid(line.getBatchUid())
              .orElseThrow(() -> Refusal.invalid("batch_not_found", "No such batch."));
      batchOf.put(line, batch);
      int now = levels.lockAt(branch, batch).map(StockLevel::getQuantity).orElse(0);
      line.moved(now - line.getExpected());
      int difference = line.getCounted() - now;
      if (difference < 0) {
        loss = loss.add(controls.approvalValue(batch, difference));
      } else if (difference > 0) {
        gain = gain.add(controls.approvalValue(batch, difference));
      }
      if (difference != 0 && controls.controlled(line.getProductUid())) {
        controlledLoss |= difference < 0;
        controlledGain |= difference > 0;
      }
    }
    // FRD-12 and QA-STOCK-1: the count is approved once for the whole document, its losses and its
    // gains at cost (a batch whose cost cannot value them at the product's reference cost,
    // QA-STOCK-2), each judged against the limit on its own (a gain never nets a loss away): a
    // controlled medicine counted different either way always. Stock found inflates the register
    // and the books as much as stock lost.
    // A controlled medicine found (counted over) needs CONTROLLED_ADJUSTMENT, one counted short
    // CONTROLLED_WRITE_OFF (owner's decision of 6 Dec 2026): a count with both needs both.
    if (loss.signum() > 0 || gain.signum() > 0) {
      String reference = countReference(count, loss, gain);
      if (controlledGain) {
        controls.approveChange(true, true, loss.max(gain), reference);
      }
      if (controlledLoss || !controlledGain) {
        controls.approveWriteOff(controlledLoss, loss.max(gain), reference);
      }
    }
    controls.covered(
        () -> {
          for (StockCountLine line : counted) {
            int difference = line.getCounted() - (line.getExpected() + line.getMoved());
            if (difference != 0) {
              stock.adjust(
                  new AdjustStockCommand(
                      line.getProductUid(),
                      batchOf.get(line).getUid(),
                      difference,
                      AdjustmentReason.COUNT_CORRECTION,
                      "Stock-take " + count.getNumber(),
                      null));
            }
          }
          return null;
        });
    count.posted(clock.instant(), ExecutionContext.actor().reference());
    return view(count, true, false);
  }

  /**
   * What a count's approval is for: its number when it only loses stock (as before gains were
   * approved), else also the losses and gains it posts, so an approval names the gains it covers
   * and one given for other figures (a losses-only count recounted with gains) is refused.
   */
  private static String countReference(StockCount count, BigDecimal loss, BigDecimal gain) {
    if (gain.signum() == 0) {
      return count.getNumber();
    }
    return count.getNumber()
        + " (losses "
        + Amounts.money(loss).toPlainString()
        + ", gains "
        + Amounts.money(gain).toPlainString()
        + ")";
  }

  private StockCount open(UUID uid) {
    StockCount count = count(uid);
    if (!"OPEN".equals(count.getStatus())) {
      throw Refusal.invalid("count_posted", "This stock-take has already been posted.");
    }
    return count;
  }

  private StockCount count(UUID uid) {
    StockCount count =
        counts
            .findByUid(uid)
            .orElseThrow(() -> Refusal.notFound("count_not_found", "No such stock-take."));
    if (!count.getBranchUid().equals(ExecutionContext.requireBranch())) {
      throw Refusal.notFound("count_not_found", "No such stock-take.");
    }
    return count;
  }

  /** Product name (any case), then earliest expiry, then batch number. */
  private static final java.util.Comparator<StockCountLine> SHEET_ORDER =
      java.util.Comparator.comparing(StockCountLine::getProductName, String.CASE_INSENSITIVE_ORDER)
          .thenComparing(
              StockCountLine::getExpiryDate,
              java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
          .thenComparing(StockCountLine::getBatchNumber);

  /** An OPEN count is blind unless it is being reviewed for posting. */
  private static boolean blind(StockCount c, boolean reviewing) {
    return !reviewing && "OPEN".equals(c.getStatus());
  }

  private StockCountView view(StockCount c, boolean withLines, boolean blind) {
    return view(
        c,
        withLines,
        "OPEN".equals(c.getStatus()) ? levelsNow(c.getBranchUid()) : null,
        blind && "OPEN".equals(c.getStatus()));
  }

  /** The branch's stock per batch now, to show an open count's variance as posting would. */
  private Map<UUID, Integer> levelsNow(UUID branch) {
    Map<UUID, Integer> now = new java.util.HashMap<>();
    for (Object[] row : levels.quantitiesByBatch(branch)) {
      now.put((UUID) row[0], ((Number) row[1]).intValue());
    }
    return now;
  }

  /** What moved since the sheet: recorded at posting, or the book quantity now less expected. */
  private static int moved(StockCount c, StockCountLine l, Map<UUID, Integer> now) {
    if (l.getMoved() != null) {
      return l.getMoved();
    }
    if (now == null) {
      return 0;
    }
    return now.getOrDefault(l.getBatchUid(), 0) - l.getExpected();
  }

  private static StockCountView view(
      StockCount c, boolean withLines, Map<UUID, Integer> now, boolean blind) {
    BigDecimal value = BigDecimal.ZERO;
    BigDecimal loss = BigDecimal.ZERO;
    int counted = 0;
    List<LineView> items = new ArrayList<>();
    List<StockCountLine> ordered = new ArrayList<>(c.getLines());
    ordered.sort(SHEET_ORDER);
    for (StockCountLine l : ordered) {
      Integer variance =
          l.getCounted() == null ? null : l.getCounted() - (l.getExpected() + moved(c, l, now));
      BigDecimal lineValue =
          variance == null
              ? null
              : Amounts.money(l.getUnitCost().multiply(BigDecimal.valueOf(variance)));
      if (variance != null) {
        counted++;
        value = value.add(lineValue);
        if (variance < 0) {
          loss = loss.subtract(lineValue);
        }
      }
      if (withLines) {
        items.add(
            new LineView(
                l.getUid(),
                l.getProductUid(),
                l.getProductName(),
                l.getBatchNumber(),
                l.getExpiryDate(),
                blind ? null : l.getExpected(),
                l.getCounted(),
                blind ? null : variance,
                blind ? null : lineValue));
      }
    }
    return new StockCountView(
        c.getUid(),
        c.getNumber(),
        c.getStatus(),
        c.getNote(),
        c.getLines().size(),
        counted,
        blind ? null : Amounts.money(value),
        blind ? null : Amounts.money(loss),
        blind,
        c.getCreatedAt(),
        c.getCreatedBy(),
        c.getPostedAt(),
        c.getPostedBy(),
        items);
  }
}
