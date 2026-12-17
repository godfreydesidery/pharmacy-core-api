package tz.co.pharmacy;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Random letters for test codes. A pharmacy code must be letters only and must not hold a blocked
 * word (tenancy/blocked-pharmacy-codes.txt). Every word refused anywhere in a code has a vowel, R,
 * H or F, so these consonants never spell one and a random code never makes a test flaky.
 */
public final class TestCodes {

  private static final String SAFE = "BCDGJKLMNPQSTVWXZ";

  private TestCodes() {}

  public static String letters(int length) {
    StringBuilder text = new StringBuilder(length);
    ThreadLocalRandom random = ThreadLocalRandom.current();
    for (int i = 0; i < length; i++) {
      text.append(SAFE.charAt(random.nextInt(SAFE.length())));
    }
    return text.toString();
  }
}
