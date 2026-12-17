package tz.co.pharmacy.modules.tenancy.application;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * The rule for a new pharmacy's code. The code is part of every staff login ({@code juma@dawa}) and
 * never changes, so it is kept easy to read out and type: 3 to 12 letters A to Z, no digits (no 0
 * for O or 1 for I mix-ups), spaces or symbols. It is stored in capitals ({@code DAWA}); logins use
 * it in lower case. Words in {@code tenancy/blocked-pharmacy-codes.txt} (the platform's own words,
 * offensive words, other people's brands) are refused. Pharmacies registered before this rule keep
 * their codes.
 */
final class PharmacyCodes {

  private static final Pattern LETTERS = Pattern.compile("^[A-Z]{3,12}$");
  private static final String BLOCKED = "/tenancy/blocked-pharmacy-codes.txt";

  /** Refused when they are the whole code. */
  private static final Set<String> WHOLE = new HashSet<>();

  /** Refused anywhere in the code. */
  private static final Set<String> ANYWHERE = new HashSet<>();

  static {
    for (String line : lines()) {
      String word = line.strip();
      if (word.isEmpty() || word.startsWith("#")) {
        continue;
      }
      boolean anywhere = word.startsWith("*");
      word = (anywhere ? word.substring(1) : word).toUpperCase(Locale.ROOT);
      if (!word.matches("[A-Z]+")) {
        throw new IllegalStateException(BLOCKED + " holds a word that is not letters: " + line);
      }
      (anywhere ? ANYWHERE : WHOLE).add(word);
    }
  }

  private PharmacyCodes() {}

  static String forNewPharmacy(String value) {
    String code = Checks.text(value, "code", 40).toUpperCase(Locale.ROOT);
    if (!LETTERS.matcher(code).matches()) {
      throw Refusal.invalid(
          "invalid_pharmacy_code",
          "The pharmacy code must be 3 to 12 letters (A to Z), with no digits, spaces or symbols.",
          "code");
    }
    if (blocked(code)) {
      throw Refusal.invalid(
          "blocked_pharmacy_code",
          "This pharmacy code cannot be used: it is offensive, someone else's brand or one of the"
              + " platform's own words. Choose another.",
          "code");
    }
    return code;
  }

  static boolean blocked(String code) {
    if (WHOLE.contains(code)) {
      return true;
    }
    for (String word : ANYWHERE) {
      if (code.contains(word)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> lines() {
    try (InputStream in = PharmacyCodes.class.getResourceAsStream(BLOCKED)) {
      if (in == null) {
        throw new IllegalStateException(BLOCKED + " is missing from the build.");
      }
      return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
