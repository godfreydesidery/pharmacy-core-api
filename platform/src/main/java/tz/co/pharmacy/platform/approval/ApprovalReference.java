package tz.co.pharmacy.platform.approval;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * The reference of an approval that covers several things at once, such as the rows of an import
 * (QA-IMP-2): it names the first of them and how many more, and ends with a digest of all of them,
 * so an approval given for one set cannot be used for another that merely starts the same way.
 *
 * <p>Such as {@code 2 controlled: Morphine 10mg (P00003): CONTROLLED → OTC and 1 more #Xb3k…}. It
 * always fits {@link #MAX}, the longest reference {@code POST /approvals} takes.
 */
public final class ApprovalReference {

  /** The longest reference an approval takes ({@code POST /approvals}). */
  public static final int MAX = 200;

  /** The most items an {@code approval_required} problem lists ({@code items}); it counts all. */
  public static final int ITEMS_SHOWN = 50;

  /** Bytes of SHA-256 kept in the digest: 128 bits, as base64url without padding (22 chars). */
  private static final int DIGEST_BYTES = 16;

  /** The longest product name a reference or an item quotes. */
  private static final int NAME = 120;

  private ApprovalReference() {}

  /**
   * {@code head}, then the first of {@code items}, then "and N more" when there are others, then
   * {@code #} and the digest of {@code content} (what the approval binds: every item's full
   * details, one line each). The first item is cut to fit {@link #MAX}.
   */
  public static String of(String head, List<String> items, List<String> content) {
    if (items.isEmpty()) {
      throw new IllegalArgumentException("an approval covers at least one item");
    }
    return of(head, items.getFirst(), items.size(), content);
  }

  /**
   * As {@link #of(String, List, List)}, naming {@code first} for the {@code count} things covered
   * (such as the deepest of several prices, named as a single save names it).
   */
  public static String of(String head, String first, int count, List<String> content) {
    String more = count > 1 ? " and " + (count - 1) + " more" : "";
    String tail = more + " #" + digest(content);
    return head + fit(first, MAX - head.length() - tail.length()) + tail;
  }

  /** A product as items and references name it: {@code Morphine 10mg (P00003)}. */
  public static String product(String name, String code) {
    String shown = name == null ? "?" : name.strip();
    if (shown.length() > NAME) {
      shown = shown.substring(0, NAME);
    }
    return code == null || code.isBlank() ? shown : shown + " (" + code + ")";
  }

  /**
   * A short digest of {@code lines}, in order: base64url of the first {@value #DIGEST_BYTES} bytes
   * of their SHA-256. Long enough that nobody can make two different sets with the same one.
   */
  public static String digest(List<String> lines) {
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      for (String line : lines) {
        sha.update((line == null ? "" : line).getBytes(StandardCharsets.UTF_8));
        sha.update((byte) '\n');
      }
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(Arrays.copyOf(sha.digest(), DIGEST_BYTES));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** {@code text} cut to at most {@code max} characters, ending in "…" when cut. */
  public static String fit(String text, int max) {
    if (text.length() <= max) {
      return text;
    }
    return max <= 1 ? text.substring(0, Math.max(max, 0)) : text.substring(0, max - 1) + "…";
  }

  /** At most {@link #ITEMS_SHOWN} of {@code items}, for a problem's {@code items} member. */
  public static List<String> shown(List<String> items) {
    return items.size() > ITEMS_SHOWN ? List.copyOf(items.subList(0, ITEMS_SHOWN)) : items;
  }
}
