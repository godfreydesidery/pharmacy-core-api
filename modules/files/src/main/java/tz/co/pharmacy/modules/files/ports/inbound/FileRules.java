package tz.co.pharmacy.modules.files.ports.inbound;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.RefusalKind;

/**
 * What may be stored and where: the accepted types and size, the owner types and purposes, and the
 * object key layout {@code tenants/{tenantUid}/{yyyy}/{mm}/{fileUid}}.
 */
public final class FileRules {

  public static final long MAX_SIZE = 10L * 1024 * 1024;

  public static final Set<String> CONTENT_TYPES =
      Set.of("image/png", "image/jpeg", "image/webp", "application/pdf");

  public static final Set<String> OWNER_TYPES =
      Set.of(
          "TENANT",
          "SALE",
          "PURCHASE_ORDER",
          "GOODS_RECEIPT",
          "PRODUCT",
          "CUSTOMER",
          "SUPPLIER",
          "EXPENSE",
          "OTHER");

  public static final Set<String> PURPOSES =
      Set.of("LOGO", "PRESCRIPTION", "INVOICE", "PHOTO", "ATTACHMENT");

  private FileRules() {}

  /** The accepted content type, normalised, or 415 unsupported_type. */
  public static String contentType(String contentType) {
    String type =
        contentType == null
            ? ""
            : contentType
                .split(";")[0]
                .trim()
                .toLowerCase(Locale.ROOT)
                .replace("image/jpg", "image/jpeg");
    if (!CONTENT_TYPES.contains(type)) {
      throw new Refusal(
          RefusalKind.UNSUPPORTED_MEDIA_TYPE,
          "unsupported_type",
          "Only PNG, JPEG, WebP images and PDF documents may be uploaded.",
          "contentType");
    }
    return type;
  }

  /** How many first bytes {@link #matches} needs. */
  public static final int SIGNATURE_LENGTH = 12;

  /**
   * Whether the file's first bytes are those of {@code contentType} (QA-FILES-2, OWASP ASVS 5.0
   * V5.2.2): PNG {@code 89 50 4E 47 0D 0A 1A 0A}, JPEG {@code FF D8 FF}, WebP {@code RIFF....WEBP},
   * PDF {@code %PDF-}. A file whose bytes are something else (an HTML page named .png) is refused.
   */
  public static boolean matches(String contentType, byte[] head, int length) {
    if (head == null) {
      return false;
    }
    return switch (contentType) {
      case "image/png" -> starts(head, length, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A);
      case "image/jpeg" -> starts(head, length, 0xFF, 0xD8, 0xFF);
      case "image/webp" ->
          starts(head, length, 'R', 'I', 'F', 'F')
              && length >= 12
              && head[8] == 'W'
              && head[9] == 'E'
              && head[10] == 'B'
              && head[11] == 'P';
      case "application/pdf" -> starts(head, length, '%', 'P', 'D', 'F', '-');
      default -> false;
    };
  }

  /** 415 content_mismatch: the bytes are not the declared type. */
  public static Refusal mismatch() {
    return new Refusal(
        RefusalKind.UNSUPPORTED_MEDIA_TYPE,
        "content_mismatch",
        "The file's content is not the type it claims to be (PNG, JPEG, WebP or PDF).",
        "file");
  }

  private static boolean starts(byte[] head, int length, int... signature) {
    if (length < signature.length) {
      return false;
    }
    for (int i = 0; i < signature.length; i++) {
      if ((head[i] & 0xFF) != signature[i]) {
        return false;
      }
    }
    return true;
  }

  /** The size, or 413 file_too_large / 422 invalid_size. */
  public static long size(long size) {
    if (size <= 0) {
      throw Refusal.invalid("invalid_size", "size must be more than zero.", "size");
    }
    if (size > MAX_SIZE) {
      throw new Refusal(
          RefusalKind.PAYLOAD_TOO_LARGE, "file_too_large", "A file may be at most 10 MB.", "size");
    }
    return size;
  }

  public static String ownerType(String ownerType) {
    String type = Checks.text(ownerType, "ownerType", 32).toUpperCase(Locale.ROOT);
    if (!OWNER_TYPES.contains(type)) {
      throw Refusal.invalid(
          "invalid_owner_type", "ownerType is not one of the accepted values.", "ownerType");
    }
    return type;
  }

  public static String purpose(String purpose) {
    if (purpose == null || purpose.isBlank()) {
      return "ATTACHMENT";
    }
    String value = purpose.trim().toUpperCase(Locale.ROOT);
    if (!PURPOSES.contains(value)) {
      throw Refusal.invalid(
          "invalid_purpose", "purpose is not one of the accepted values.", "purpose");
    }
    return value;
  }

  /** A display name without path parts or control characters, at most 200 characters. */
  public static String name(String name) {
    String base = Checks.text(name, "name", 500).replace('\\', '/');
    base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\"]", "").trim();
    if (base.isEmpty()) {
      throw Refusal.invalid("invalid_name", "name is required.", "name");
    }
    return base.length() > 200 ? base.substring(base.length() - 200) : base;
  }

  /**
   * A Content-Disposition (RFC 6266) for a download of {@code name}: {@code inline} (shown in the
   * browser, as an image or a PDF is) or {@code attachment} (saved), with an ASCII {@code filename}
   * and the exact name as RFC 5987 {@code filename*}.
   */
  public static String disposition(boolean attachment, String name) {
    String exact = name == null || name.isBlank() ? "file" : name;
    String ascii = exact.replaceAll("[^\\x20-\\x7E]", "_").replace('"', '_').replace('\\', '_');
    String encoded =
        URLEncoder.encode(exact, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A");
    return (attachment ? "attachment" : "inline")
        + "; filename=\""
        + ascii
        + "\"; filename*=UTF-8''"
        + encoded;
  }

  /** {@code tenants/{tenantUid}/{yyyy}/{mm}/{fileUid}}. */
  public static String key(UUID tenantUid, Instant at, UUID fileUid) {
    var date = at.atZone(ZoneOffset.UTC);
    return "tenants/%s/%04d/%02d/%s"
        .formatted(tenantUid, date.getYear(), date.getMonthValue(), fileUid);
  }

  /**
   * {@code tenants/{tenantUid}/exports/{fileUid}/{name}}: an archive's key ends in its file name,
   * so a browser following the link saves it under that name.
   */
  public static String archiveKey(UUID tenantUid, UUID fileUid, String name) {
    String safe = name == null ? "" : name.replaceAll("[^A-Za-z0-9._-]", "_");
    if (safe.isBlank() || safe.startsWith(".")) {
      safe = "archive" + safe;
    }
    return "tenants/%s/exports/%s/%s".formatted(tenantUid, fileUid, safe);
  }
}
