package tz.co.pharmacy.platform.approval;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * The approvals a request carries, set by the edge for the request's thread and cleared when it
 * ends; read by {@link Approvals#require}. {@code X-Approval} is a list header (RFC 9110 §5.6.1):
 * one request may need two approvals, such as a late return of a damaged controlled medicine
 * (LATE_RETURN and CONTROLLED_WRITE_OFF), so it carries {@code X-Approval: pap_a, pap_b}; each
 * {@code require} uses the one that matches its action.
 *
 * <p>A dry run that is always rolled back (an import's check, QA-IMP-2) may instead {@link
 * #collecting collect} what it would need: {@code require} then notes each approval needed and lets
 * the run go on, so the run lists every approval the real one will ask for, not only the first.
 */
public final class ApprovalContext {

  /** More than this many approvals on one request is not a real request. */
  static final int MAX_TOKENS = 4;

  private static final ThreadLocal<List<String>> TOKENS = new ThreadLocal<>();

  private static final ThreadLocal<List<Refusal>> COLLECTED = new ThreadLocal<>();

  private ApprovalContext() {}

  public static void enter(String header) {
    if (header == null || header.isBlank()) {
      TOKENS.remove();
      return;
    }
    List<String> tokens =
        Arrays.stream(header.split(","))
            .map(String::trim)
            .filter(token -> !token.isEmpty())
            .distinct()
            .limit(MAX_TOKENS)
            .toList();
    if (tokens.isEmpty()) {
      TOKENS.remove();
    } else {
      TOKENS.set(tokens);
    }
  }

  public static void leave() {
    TOKENS.remove();
  }

  /** The approvals the request carries, in the order sent; empty when none. */
  public static List<String> tokens() {
    List<String> tokens = TOKENS.get();
    return tokens == null ? List.of() : tokens;
  }

  /**
   * Runs {@code dryRun} noting, instead of refusing, every approval it needs: each {@code require}
   * that would answer {@code 403 approval_required} adds that refusal to {@code needed} and goes on
   * as if approved. Only for work that is always rolled back: nothing it does may be kept.
   */
  public static <T> T collecting(List<Refusal> needed, Supplier<T> dryRun) {
    List<Refusal> previous = COLLECTED.get();
    COLLECTED.set(needed);
    try {
      return dryRun.get();
    } finally {
      if (previous == null) {
        COLLECTED.remove();
      } else {
        COLLECTED.set(previous);
      }
    }
  }

  /** Whether a dry run is {@link #collecting} what it needs. */
  static boolean isCollecting() {
    return COLLECTED.get() != null;
  }

  /** Whether {@link #collecting} is on: notes the refusal and answers true; else false. */
  static boolean collected(Refusal needed) {
    List<Refusal> into = COLLECTED.get();
    if (into == null) {
      return false;
    }
    into.add(needed);
    return true;
  }
}
