package tz.co.pharmacy.modules.access.application;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * Argon2id password hashes and the password rule (NIST SP 800-63B §3.1.1.2, OWASP Password Storage
 * Cheat Sheet).
 *
 * <ul>
 *   <li>At least 15 characters when the password is the account's only factor, and 8 when the
 *       account has a second factor (an authenticator app or a passkey): NIST SP 800-63B-4
 *       §3.1.1.2, the owner's decision of 24 Nov 2026 (STD-21). At most 128. Counted as characters
 *       (code points), any characters allowed, no composition rules. A new account has no second
 *       factor yet, so it starts with 15. Existing passwords keep working: the rule applies when a
 *       password is set. Passwords from operator configuration (the first root administrator, who
 *       must then enrol a second factor, and the local demonstration seed) need 8.
 *   <li>Not a commonly used or easily guessed password: a blocklist of the most common ones, one
 *       character repeated, a run like {@code 12345678} or {@code abcdefgh}, the account's own
 *       email name, or, whatever the length (QA-AUTH-9), a short piece repeated, or only common
 *       words, years and keyboard walks padded with digits ({@code passwordpassword}, {@code
 *       Password1234567}, {@code qwertyuiopasdfgh}, {@code Welcome2026Welcome}): see {@link
 *       #patterned}. Nor may it contain the person's display name or a word of it, or the name or
 *       code of a pharmacy they belong to (QA-AUTH-9b): see {@link Owner}.
 *   <li>Argon2id with 19 MiB, 2 iterations, 1 lane (OWASP's minimum). Hashes made with the older
 *       settings still verify: the settings are stored in each hash.
 *   <li>At most a few hashes at once per server, so a burst of sign-ins or password changes cannot
 *       use up the memory and CPU every pharmacy shares (adversarial review AUTH-6). This is a
 *       per-instance guard on local resources, not shared state, so it holds with several instances
 *       too.
 * </ul>
 */
@Component
class Passwords {

  /** The minimum when the password is the only factor (NIST SP 800-63B-4). */
  static final int MIN_LENGTH_ALONE = 15;

  /** The minimum when the account also has a second factor. */
  static final int MIN_LENGTH_WITH_SECOND_FACTOR = 8;

  private static final int MAX_LENGTH = 128;

  /**
   * Services whose passwords come from operator configuration, not from a person choosing one: the
   * root administrator bootstrap (two-factor is required of root administrators) and the local
   * demonstration seed, whose passwords are published in the README.
   */
  private static final Set<String> OPERATOR_SERVICES = Set.of("bootstrap", "demo-seed");

  /** Among the most used passwords in breach corpora, lower case. */
  static final Set<String> COMMON =
      Set.of(
          "password",
          "password1",
          "password12",
          "password123",
          "passw0rd",
          "p@ssw0rd",
          "p@ssword",
          "pa$$word",
          "12345678",
          "123456789",
          "1234567890",
          "0987654321",
          "11111111",
          "00000000",
          "88888888",
          "12341234",
          "87654321",
          "qwertyui",
          "qwerty123",
          "qwertyuiop",
          "1q2w3e4r",
          "1qaz2wsx",
          "zaq12wsx",
          "asdfghjk",
          "asdfghjkl",
          "zxcvbnm1",
          "iloveyou",
          "iloveyou1",
          "sunshine",
          "princess",
          "football",
          "baseball",
          "welcome1",
          "welcome123",
          "admin123",
          "administrator",
          "letmein1",
          "trustno1",
          "superman",
          "batman123",
          "monkey123",
          "dragon12",
          "master12",
          "computer",
          "internet",
          "whatever",
          "starwars",
          "abc12345",
          "abcd1234",
          "aa123456",
          "123qwe123",
          "changeme",
          "changeme1",
          "default1",
          "secret12",
          "test1234",
          "testtest",
          "pharmacy",
          "pharmacy1",
          "pharmacy123",
          "pharmacist",
          "dawa1234",
          "duka1234",
          "tanzania",
          "tanzania1",
          "tanzania123",
          "bongo123",
          "karibu123",
          "jambo123",
          "mungu123",
          "yesu1234",
          "allah123",
          "nakupenda",
          "mpenzi123",
          "simba123",
          "yanga123",
          "123456aa",
          "q1w2e3r4",
          "a1b2c3d4",
          "password!",
          "welcome!",
          "Passw0rd!".toLowerCase());

  private final Argon2PasswordEncoder encoder = new Argon2PasswordEncoder(16, 32, 1, 19_456, 2);

  /**
   * Hashes running at once on this server; more wait briefly, then are told to try again. Kept per
   * instance on purpose, also with several instances: it protects this instance's own CPU and
   * memory (each Argon2 hash takes 19 MiB), which no other instance shares.
   */
  private final Semaphore slots =
      new Semaphore(Math.max(2, Runtime.getRuntime().availableProcessors()));

  /** A hash to compare against when no user matches, so a miss takes as long as a hit. */
  private final String decoy = encoder.encode("decoy-password-for-timing");

  /**
   * The hash of a new password for an account without a second factor (15 characters), refused if
   * the password breaks the rule.
   */
  String hash(String password, String field) {
    return hash(password, field, null);
  }

  /** The same, also refusing a password made of the account's email name ({@code email}). */
  String hash(String password, String field, String email) {
    return hash(password, field, email, false);
  }

  /** The same for an account that has ({@code secondFactor}) or lacks a second factor. */
  String hash(String password, String field, String email, boolean secondFactor) {
    return hash(password, field, email, secondFactor, Owner.NONE);
  }

  /** The same, also refusing a password made of the names of its {@code owner}. */
  String hash(String password, String field, String email, boolean secondFactor, Owner owner) {
    String accepted = acceptable(password, field, email, secondFactor, owner);
    return limited(() -> encoder.encode(accepted));
  }

  /** Whether a password may be the account's only factor: 15 characters or more. */
  static boolean longEnoughAlone(String password) {
    return password != null && password.codePointCount(0, password.length()) >= MIN_LENGTH_ALONE;
  }

  /** The minimum length for an account with or without a second factor. */
  static int minimum(boolean secondFactor) {
    if (secondFactor || operatorService()) {
      return MIN_LENGTH_WITH_SECOND_FACTOR;
    }
    return MIN_LENGTH_ALONE;
  }

  private static boolean operatorService() {
    return tz.co.pharmacy.platform.kernel.ExecutionContext.current()
        .map(frame -> frame.actor())
        .filter(
            actor ->
                actor.type() == tz.co.pharmacy.platform.kernel.Actor.ActorType.PLATFORM_SERVICE)
        .map(actor -> OPERATOR_SERVICES.contains(actor.name()))
        .orElse(false);
  }

  boolean matches(String password, String hash) {
    if (password == null) {
      return false;
    }
    return limited(() -> encoder.matches(password, hash == null ? decoy : hash));
  }

  static String acceptable(String password, String field) {
    return acceptable(password, field, null);
  }

  static String acceptable(String password, String field, String email) {
    return acceptable(password, field, email, false);
  }

  /**
   * The password if it keeps the rule: 422 password_too_short (with {@code minLength} and {@code
   * twoFactor}) below the minimum for the account's factors, weak_password above 128 characters,
   * common_password for a guessable one.
   */
  static String acceptable(String password, String field, String email, boolean secondFactor) {
    return acceptable(password, field, email, secondFactor, Owner.NONE);
  }

  /**
   * The same, also refusing (common_password) a password that contains the display name of its
   * {@code owner}, a word of it, or the name or code of one of their pharmacies (QA-AUTH-9b).
   */
  static String acceptable(
      String password, String field, String email, boolean secondFactor, Owner owner) {
    int length = password == null ? 0 : password.codePointCount(0, password.length());
    int minimum = minimum(secondFactor);
    if (length < minimum) {
      throw Refusal.invalid(
              "password_too_short",
              secondFactor
                  ? "The password must have at least " + minimum + " characters."
                  : "The password must have at least "
                      + minimum
                      + " characters (8 once the account has two-factor or a passkey).",
              field)
          .with("minLength", minimum)
          .with("twoFactor", secondFactor);
    }
    if (length > MAX_LENGTH) {
      throw Refusal.invalid(
              "weak_password", "The password must be at most " + MAX_LENGTH + " characters.", field)
          .with("maxLength", MAX_LENGTH);
    }
    String lower = password.toLowerCase(Locale.ROOT);
    if (COMMON.contains(lower)
        || repeated(lower)
        || run(lower)
        || ownName(lower, email)
        || patterned(lower)
        || named(lower, owner)) {
      throw Refusal.invalid(
          "common_password",
          "That password is too easy to guess; choose one that is not a common word, a run of"
              + " keys, your own name or your pharmacy's name.",
          field);
    }
    return password;
  }

  /**
   * Base words of common passwords (QA-AUTH-9): what people pad, repeat or join to reach a length.
   * Four letters or more, lower case, in their plain spelling (a {@code p@ssw0rd} is read as {@code
   * password} first).
   */
  static final Set<String> COMMON_WORDS =
      Set.of(
          "password",
          "passwd",
          "qwerty",
          "azerty",
          "iloveyou",
          "loveyou",
          "sunshine",
          "princess",
          "football",
          "baseball",
          "soccer",
          "welcome",
          "admin",
          "administrator",
          "letmein",
          "trustno",
          "superman",
          "batman",
          "monkey",
          "dragon",
          "master",
          "computer",
          "internet",
          "whatever",
          "starwars",
          "changeme",
          "default",
          "secret",
          "hello",
          "shadow",
          "freedom",
          "blessed",
          "jesus",
          "christ",
          "michael",
          "summer",
          "winter",
          "money",
          "login",
          "test",
          "testing",
          "pharmacy",
          "pharmacist",
          "chemist",
          "medicine",
          "hospital",
          "clinic",
          "doctor",
          "health",
          "dawa",
          "duka",
          "tanzania",
          "bongo",
          "karibu",
          "jambo",
          "habari",
          "asante",
          "mungu",
          "yesu",
          "allah",
          "nakupenda",
          "mpenzi",
          "simba",
          "yanga",
          "mpesa",
          "pesa");

  /** Rows, columns and runs of the keyboard and the alphabet, walked either way (QA-AUTH-9). */
  private static final List<String> WALKS =
      walks(
          "qwertyuiop",
          "asdfghjkl",
          "zxcvbnm",
          "1234567890",
          "abcdefghijklmnopqrstuvwxyz",
          "1qaz2wsx3edc4rfv5tgb6yhn7ujm8ik9ol0p",
          "qazwsxedcrfvtgbyhnujmikolp",
          "zaq1xsw2cde3vfr4bgt5nhy6mju7ki8lo9p0");

  /** The shortest piece of a walk taken as one. */
  private static final int WALK_PIECE = 3;

  private static List<String> walks(String... lines) {
    List<String> all = new java.util.ArrayList<>();
    for (String line : lines) {
      all.add(line);
      all.add(new StringBuilder(line).reverse().toString());
    }
    return List.copyOf(all);
  }

  /**
   * QA-AUTH-9: a long password that is still a common one, whatever its length. The password is
   * read in lower case without spaces and punctuation, and again with look-alike characters read as
   * letters ({@code p@ssw0rd} as {@code password}); digits padding either end are set aside. It is
   * refused when what is left:
   *
   * <ul>
   *   <li>is one piece repeated, shorter than the length a password must have alone ({@code
   *       passwordpassword}, {@code abcabcabcabcabc});
   *   <li>is made only of common words, years, keyboard walks and runs ({@code Password1234567},
   *       {@code qwertyuiopasdfgh}, {@code iloveyouiloveyou}, {@code 123456789012345}, {@code
   *       Welcome2026Welcome}).
   * </ul>
   */
  static boolean patterned(String lower) {
    // Only ASCII spaces and punctuation are dropped: any other character (an emoji, a symbol of
    // another script) is something a guesser must find too.
    String compact = lower.replaceAll("[\\p{Punct}\\s]", "");
    for (String form : List.of(compact, plain(lower))) {
      if (form.isEmpty()) {
        continue;
      }
      String core = form.replaceAll("^[^\\p{L}]+|[^\\p{L}]+$", "");
      if (repeatedPiece(form) || repeatedPiece(core)) {
        return true;
      }
      if (core.isEmpty() ? common(form) : common(core)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The password without the digits and symbols padding its ends, its look-alike characters read as
   * the letters they stand for, ASCII spaces and punctuation dropped: {@code P@ssw0rd-2026!} is
   * {@code password}.
   */
  private static String plain(String lower) {
    String middle = lower.replaceAll("^[^\\p{L}]+|[^\\p{L}]+$", "");
    StringBuilder plain = new StringBuilder();
    for (int i = 0; i < middle.length(); i++) {
      char letter =
          switch (middle.charAt(i)) {
            case '0' -> 'o';
            case '1', '!', '|' -> 'i';
            case '3' -> 'e';
            case '4', '@' -> 'a';
            case '5', '$' -> 's';
            case '7', '+' -> 't';
            case '8' -> 'b';
            default -> middle.charAt(i);
          };
      boolean asciiPunctuation =
          letter < 128 && (Character.isWhitespace(letter) || !Character.isLetterOrDigit(letter));
      if (!asciiPunctuation) {
        plain.append(letter);
      }
    }
    return plain.toString();
  }

  /** One piece over and over, the piece shorter than a password that stands alone. */
  private static boolean repeatedPiece(String text) {
    int length = text.length();
    for (int piece = 1; piece <= length / 2; piece++) {
      if (length % piece == 0
          && piece < MIN_LENGTH_ALONE
          && text.equals(text.substring(0, piece).repeat(length / piece))) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code text} is made only of common words, years and keyboard or alphabet walks. */
  private static boolean common(String text) {
    int length = text.length();
    boolean[] reachable = new boolean[length + 1];
    reachable[0] = true;
    for (int i = 0; i < length; i++) {
      if (!reachable[i]) {
        continue;
      }
      for (int end = i + WALK_PIECE; end <= length; end++) {
        String piece = text.substring(i, end);
        if (COMMON_WORDS.contains(piece) || walked(piece) || year(piece)) {
          reachable[end] = true;
        }
      }
    }
    return reachable[length];
  }

  /** A year people put in passwords, 1900 to 2099: {@code Welcome2026Welcome}. */
  private static boolean year(String piece) {
    return piece.length() == 4 && piece.matches("(19|20)[0-9]{2}");
  }

  private static boolean walked(String piece) {
    for (String walk : WALKS) {
      if (walk.contains(piece)) {
        return true;
      }
    }
    return false;
  }

  /** One character over and over: {@code aaaaaaaa}. */
  private static boolean repeated(String lower) {
    return lower.chars().distinct().count() == 1;
  }

  /** Each character one up or one down from the last: {@code 12345678}, {@code hgfedcba}. */
  private static boolean run(String lower) {
    int step = lower.charAt(1) - lower.charAt(0);
    if (Math.abs(step) != 1) {
      return false;
    }
    for (int i = 2; i < lower.length(); i++) {
      if (lower.charAt(i) - lower.charAt(i - 1) != step) {
        return false;
      }
    }
    return true;
  }

  /**
   * The part of the email before the @ (or the staff username), when it is 4 letters or more. Not
   * for operator-configured passwords, as {@link #named}.
   */
  private static boolean ownName(String lower, String email) {
    if (email == null || operatorService()) {
      return false;
    }
    String name = email.toLowerCase(Locale.ROOT).split("@")[0].replaceAll("[^a-z0-9]", "");
    return name.length() >= 4 && lower.replaceAll("[^a-z0-9]", "").contains(name);
  }

  /** The shortest name, word of a name or pharmacy code a password may not contain. */
  private static final int NAME_PIECE = 4;

  /**
   * Whose password it is (QA-AUTH-9b): the person's display name ({@code name}, null when unknown)
   * and the names and codes of the pharmacies they belong to or are being added to. For a person
   * who has no account yet, the names given in the request.
   */
  record Owner(String name, List<String> pharmacies) {

    /** Nothing known. */
    static final Owner NONE = new Owner(null, List.of());

    Owner {
      pharmacies =
          pharmacies == null
              ? List.of()
              : pharmacies.stream().filter(java.util.Objects::nonNull).toList();
    }

    /** A person with no pharmacy known. */
    static Owner person(String name) {
      return new Owner(name, List.of());
    }

    /** The same person, also in {@code more} pharmacies (names and codes). */
    Owner with(Collection<String> more) {
      List<String> all = new java.util.ArrayList<>(pharmacies);
      all.addAll(more);
      return new Owner(name, all);
    }
  }

  /**
   * QA-AUTH-9b: whether the password, read without case, spaces and punctuation (and again with
   * look-alike characters read as letters), contains the owner's display name or a word of it of
   * {@value #NAME_PIECE} letters or more ({@code SEED Cashier ARU 2026}, {@code Juma#2026-strong}
   * for Juma Ali), or the whole name or code of one of their pharmacies ({@code seed other pharmacy
   * qa}). Not for operator-configured passwords (the root bootstrap and the demonstration seed),
   * whose values the operator chose and publishes.
   */
  static boolean named(String lower, Owner owner) {
    if (owner == null || operatorService()) {
      return false;
    }
    List<String> forms = List.of(letters(lower), letters(plain(lower)));
    if (owner.name() != null) {
      String person = owner.name().toLowerCase(Locale.ROOT);
      if (contains(forms, letters(person))) {
        return true;
      }
      for (String word : person.split("[^\\p{L}\\p{N}]+")) {
        if (word.codePoints().filter(Character::isLetter).count() >= NAME_PIECE
            && contains(forms, word)) {
          return true;
        }
      }
    }
    for (String pharmacy : owner.pharmacies()) {
      if (contains(forms, letters(pharmacy.toLowerCase(Locale.ROOT)))) {
        return true;
      }
    }
    return false;
  }

  /** Letters and digits only: spaces, punctuation and symbols dropped. */
  private static String letters(String text) {
    return text.replaceAll("[^\\p{L}\\p{N}]", "");
  }

  /** Whether one of the forms contains {@code piece}, when it has 4 characters or more. */
  private static boolean contains(List<String> forms, String piece) {
    if (piece.codePointCount(0, piece.length()) < NAME_PIECE) {
      return false;
    }
    for (String form : forms) {
      if (form.contains(piece)) {
        return true;
      }
    }
    return false;
  }

  private <T> T limited(java.util.function.Supplier<T> work) {
    boolean acquired;
    try {
      acquired = slots.tryAcquire(10, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      acquired = false;
    }
    if (!acquired) {
      throw Refusal.tooManyRequests(
          "The server is busy checking passwords; try again in a moment.", 5);
    }
    try {
      return work.get();
    } finally {
      slots.release();
    }
  }
}
