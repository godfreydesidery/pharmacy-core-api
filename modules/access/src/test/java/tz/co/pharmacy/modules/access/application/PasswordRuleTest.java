package tz.co.pharmacy.modules.access.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;

class PasswordRuleTest {

  @Test
  @DisplayName("common, repeated, sequential and own-name passwords are refused (NIST 800-63B)")
  void refusesGuessable() {
    for (String weak :
        new String[] {"Password123", "12345678", "87654321", "abcdefgh", "zzzzzzzz", "tanzania1"}) {
      assertThatThrownBy(() -> Passwords.acceptable(weak, "password", null, true))
          .as(weak)
          .isInstanceOf(Refusal.class)
          .hasMessageContaining("too easy");
    }
    assertThatThrownBy(() -> Passwords.acceptable("Juma.2026!-strong", "password", "juma@dawa"))
        .isInstanceOf(Refusal.class)
        .extracting(refusal -> ((Refusal) refusal).reason())
        .isEqualTo("common_password");
    // The breach list still applies to a long one made of a common word repeated.
    assertThatThrownBy(() -> Passwords.acceptable("aaaaaaaaaaaaaaaa", "password"))
        .isInstanceOf(Refusal.class)
        .hasMessageContaining("too easy");
  }

  @Test
  @DisplayName(
      "QA-AUTH-9: long passwords that are still common are refused: a repeated word, a common word"
          + " padded with digits, keyboard walks, runs")
  void refusesLongCommonPasswords() {
    for (String weak :
        new String[] {
          "passwordpassword",
          "Password1234567",
          "123456789012345",
          "qwertyuiopasdfgh",
          "iloveyouiloveyou",
          "pharmacypharmacy",
          "P@ssw0rd-2026-2026!",
          "Welcome2026202620",
          "tanzania20262026!",
          "1qaz2wsx3edc4rfv",
          "zaq12wsxcde34rfv",
          "asdfghjklqwertyu",
          "abcabcabcabcabcabc",
          "dragon-dragon-dragon",
          "mnbvcxzlkjhgfdsa",
          "SunshinePrincess2026",
          "letmein!letmein!",
          "qwertyuiop12345",
          // QA-AUTH-9b: a common word with a year, repeated.
          "Welcome2026Welcome",
          "welcome-2026-welcome-2026",
          "Password1990Password",
          "Simba2026Yanga2026"
        }) {
      assertThatThrownBy(() -> Passwords.acceptable(weak, "newPassword"))
          .as(weak)
          .isInstanceOf(Refusal.class)
          .extracting(refusal -> ((Refusal) refusal).reason())
          .isEqualTo("common_password");
    }
    // The same rules for an account with a second factor (eight characters).
    for (String weak : new String[] {"abcdabcd", "Monkey12345", "qwerasdf"}) {
      assertThatThrownBy(() -> Passwords.acceptable(weak, "password", null, true))
          .as(weak)
          .isInstanceOf(Refusal.class);
    }
  }

  @Test
  @DisplayName("QA-AUTH-9: passphrases and mixed passwords of any words still pass")
  void longUncommonPasswordsPass() {
    for (String fine :
        new String[] {
          "korosho na chai tamu",
          "mwembe-mrefu-77-x",
          "Admin#2026x-strong",
          "Root2#Test2026-strong",
          "World#2026pass-kilimanjaro",
          "password manager is handy 9",
          "Dawa Bora Kariakoo 1987 ndizi",
          "correct horse battery staple",
          "Kq7#mZ2!vR9@tL4w"
        }) {
      assertThatCode(() -> Passwords.acceptable(fine, "password", "neema@example.com"))
          .as(fine)
          .doesNotThrowAnyException();
    }
    assertThat(Passwords.patterned("qwertyuiopasdfgh")).isTrue();
    assertThat(Passwords.patterned("pass2026word-kilimanjaro")).isFalse();
  }

  /** The person and pharmacy of the QA-AUTH-9b report. */
  private static final Passwords.Owner SEED_CASHIER =
      new Passwords.Owner(
          "SEED Cashier ARU",
          List.of("SEED Other Pharmacy QA", "SEED Other Pharmacy QA Ltd", "SEEDOTH"));

  @Test
  @DisplayName(
      "QA-AUTH-9b: the person's display name, a word of it, and their pharmacy's name or code are"
          + " refused")
  void refusesOwnAndPharmacyNames() {
    // The five passwords of the report.
    for (String weak :
        new String[] {
          "SEED Other Pharmacy QA",
          "seed other pharmacy qa",
          "SEED Cashier ARU",
          "SEED Cashier ARU 2026",
          "Welcome2026Welcome"
        }) {
      assertThatThrownBy(
              () ->
                  Passwords.acceptable(
                      weak, "newPassword", "cashier@seed.test", false, SEED_CASHIER))
          .as(weak)
          .isInstanceOf(Refusal.class)
          .extracting(refusal -> ((Refusal) refusal).reason())
          .isEqualTo("common_password");
    }
    Passwords.Owner juma =
        new Passwords.Owner("Juma Ali", List.of("Dawa Bora Pharmacy", "Dawa Bora Ltd", "DBPHARM"));
    for (String weak :
        new String[] {
          // A word of the display name of 4 letters or more, anywhere, in any case.
          "Juma#2026xyz-strong",
          "kilimanjaro-JUMA-77",
          "J-u-m-a mwembe mrefu 77",
          // Look-alike characters read as letters.
          "Jum4-kilimanjaro-77",
          // The whole display name, its short words joined.
          "jumaali-kilimanjaro",
          // The pharmacy's name, legal name or code, spaces and punctuation removed.
          "dawa bora pharmacy 2026",
          "DawaBoraPharmacy!!",
          "dawa.bora.ltd-kilimanjaro",
          "dbpharm-mwembe-mrefu-77"
        }) {
      assertThatThrownBy(() -> Passwords.acceptable(weak, "password", null, false, juma))
          .as(weak)
          .isInstanceOf(Refusal.class)
          .extracting(refusal -> ((Refusal) refusal).reason())
          .isEqualTo("common_password");
    }
    // The same with a second factor (eight characters).
    assertThatThrownBy(() -> Passwords.acceptable("Juma2026", "password", null, true, juma))
        .isInstanceOf(Refusal.class);
    // A name only of the request (an account being made): the display name alone.
    assertThatThrownBy(
            () ->
                Passwords.acceptable(
                    "Rehema-mwembe-77!", "password", null, false, Passwords.Owner.person("Rehema")))
        .isInstanceOf(Refusal.class);
  }

  @Test
  @DisplayName(
      "QA-AUTH-9b: strong passwords still pass with the owner known; short words and single words"
          + " of a pharmacy's name are not names")
  void strongPasswordsPassWithOwnerKnown() {
    Passwords.Owner juma =
        new Passwords.Owner("Juma Ali", List.of("Dawa Bora Pharmacy", "Dawa Bora Ltd", "DBPHARM"));
    for (String fine :
        new String[] {
          "korosho na chai tamu",
          "mwembe-mrefu-77-x",
          "Mnazi#2026x-strong",
          "World#2026pass-kilimanjaro",
          "correct horse battery staple",
          "Kq7#mZ2!vR9@tL4w",
          // "Ali" has 3 letters: not a name by itself.
          "Ali-mwembe-mrefu-77",
          // One word of the pharmacy's name is not its name.
          "Bora#2026-kilimanjaro",
          "Dawa Bora Kariakoo 1987 ndizi"
        }) {
      assertThatCode(() -> Passwords.acceptable(fine, "password", "juma@example.com", false, juma))
          .as(fine)
          .doesNotThrowAnyException();
    }
    assertThatCode(
            () ->
                Passwords.acceptable(
                    "Mnazi#2026x-strong", "newPassword", null, false, SEED_CASHIER))
        .doesNotThrowAnyException();
    // Nothing known, as before.
    assertThatCode(
            () ->
                Passwords.acceptable(
                    "SEED Cashier ARU 2026", "newPassword", null, false, Passwords.Owner.NONE))
        .doesNotThrowAnyException();
    assertThatCode(
            () -> Passwords.acceptable("SEED Cashier ARU 2026", "newPassword", null, false, null))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName("ordinary passwords pass, counted in characters, with no composition rules")
  void acceptsOrdinary() {
    for (String fine :
        new String[] {
          "Admin#2026x-strong", "korosho na chai tamu", "Kariakoo#2026-strong", "mwembe-mrefu-77-x"
        }) {
      assertThatCode(() -> Passwords.acceptable(fine, "password", "neema@example.com"))
          .as(fine)
          .doesNotThrowAnyException();
    }
    // Eight characters, four of them outside the Basic Multilingual Plane: still eight, which an
    // account with a second factor may use.
    assertThatCode(() -> Passwords.acceptable("ab😀😀😀😀cd", "password", null, true))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> Passwords.acceptable("short", "password", null, true))
        .isInstanceOf(Refusal.class);
  }

  @Test
  @DisplayName("STD-21: 15 characters when the password stands alone, 8 with a second factor")
  void lengthFollowsTheFactors() {
    Refusal alone =
        (Refusal)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> Passwords.acceptable("Admin#2026x", "newPassword"));
    assertThat(alone.reason()).isEqualTo("password_too_short");
    assertThat(alone.extras()).containsEntry("minLength", 15).containsEntry("twoFactor", false);
    assertThat(alone.field()).isEqualTo("newPassword");
    // Fourteen characters are one short; fifteen pass.
    assertThatThrownBy(() -> Passwords.acceptable("mwembe-mrefu-7", "password"))
        .isInstanceOf(Refusal.class);
    assertThatCode(() -> Passwords.acceptable("mwembe-mrefu-77", "password"))
        .doesNotThrowAnyException();
    // With an authenticator app or a passkey, eight are enough.
    assertThatCode(() -> Passwords.acceptable("Admin#2026x", "password", null, true))
        .doesNotThrowAnyException();
    Refusal withFactor =
        (Refusal)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> Passwords.acceptable("Ab#2026", "password", null, true));
    assertThat(withFactor.extras()).containsEntry("minLength", 8).containsEntry("twoFactor", true);
    // Above 128 stays weak_password.
    assertThatThrownBy(() -> Passwords.acceptable("x7".repeat(65), "password"))
        .isInstanceOf(Refusal.class)
        .extracting(refusal -> ((Refusal) refusal).reason())
        .isEqualTo("weak_password");
    assertThat(Passwords.longEnoughAlone("mwembe-mrefu-77")).isTrue();
    assertThat(Passwords.longEnoughAlone("mwembe-mrefu-7")).isFalse();
    assertThat(Passwords.longEnoughAlone(null)).isFalse();
  }

  @Test
  @DisplayName("operator-configured passwords (root bootstrap, demo seed) need 8; others 15")
  void operatorPasswords() {
    ExecutionContext.callAs(
        ExecutionContext.Frame.service("bootstrap", null, null),
        () -> {
          assertThatCode(() -> Passwords.acceptable("Root#Test2026", "password"))
              .doesNotThrowAnyException();
          return null;
        });
    ExecutionContext.callAs(
        ExecutionContext.Frame.service("payments-job", null, null),
        () -> {
          assertThatThrownBy(() -> Passwords.acceptable("Root#Test2026", "password"))
              .isInstanceOf(Refusal.class);
          return null;
        });
  }

  @Test
  @DisplayName(
      "QA-AUTH-9b: operator-configured passwords (the demo seed's) are not checked against names")
  void operatorPasswordsSkipNames() {
    Passwords.Owner afya =
        new Passwords.Owner("Amina Hassan", List.of("Afya Pharmacy", "Afya Pharmacy Ltd", "AFYA"));
    ExecutionContext.callAs(
        ExecutionContext.Frame.service("demo-seed", null, null),
        () -> {
          assertThatCode(
                  () ->
                      Passwords.acceptable(
                          "Afya#2026", "admin.password", "admin@afya.co.tz", false, afya))
              .doesNotThrowAnyException();
          return null;
        });
    assertThatThrownBy(
            () -> Passwords.acceptable("Afya#2026-kilimanjaro", "password", null, false, afya))
        .isInstanceOf(Refusal.class);
  }

  @Test
  @DisplayName("temporary passwords have 16 characters, enough to stand alone")
  void temporaryPasswordsAreLongEnough() {
    String temporary = TemporaryPasswords.next();
    assertThat(temporary).matches("[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}");
    assertThatCode(() -> Passwords.acceptable(temporary, "password")).doesNotThrowAnyException();
  }
}
