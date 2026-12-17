package tz.co.pharmacy.modules.tenancy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import tz.co.pharmacy.platform.kernel.Refusal;

class PharmacyCodesTest {

  @Test
  void keepsThreeToTwelveLettersInCapitals() {
    assertThat(PharmacyCodes.forNewPharmacy("dawa")).isEqualTo("DAWA");
    assertThat(PharmacyCodes.forNewPharmacy(" Afya ")).isEqualTo("AFYA");
    assertThat(PharmacyCodes.forNewPharmacy("MSD")).isEqualTo("MSD");
    assertThat(PharmacyCodes.forNewPharmacy("DAWABORAPLUS")).isEqualTo("DAWABORAPLUS");
  }

  @Test
  void refusesDigitsSymbolsSpacesAndWrongLengths() {
    for (String code :
        new String[] {"AFYA2", "DA-WA", "DA WA", "DAWA.", "AB", "DAWABORAPLUSX", ""}) {
      assertThatThrownBy(() -> PharmacyCodes.forNewPharmacy(code))
          .as(code)
          .isInstanceOfSatisfying(
              Refusal.class, refusal -> assertThat(refusal.getMessage()).isNotBlank());
    }
  }

  @Test
  void refusesThePlatformsOwnWordsOffensiveWordsAndBrands() {
    for (String code :
        new String[] {
          "admin", "ROOT", "Support", "FUCKERS", "msenge", "GOOGLE", "GOOGLERX", "MPESADUKA"
        }) {
      assertThatThrownBy(() -> PharmacyCodes.forNewPharmacy(code))
          .as(code)
          .isInstanceOf(Refusal.class)
          .hasMessageContaining("cannot be used");
    }
  }

  @Test
  void shortWordsAreRefusedOnlyAsTheWholeCode() {
    assertThat(PharmacyCodes.blocked("COCK")).isTrue();
    assertThat(PharmacyCodes.blocked("PEACOCK")).isFalse();
    assertThat(PharmacyCodes.blocked("NAZI")).isTrue();
    assertThat(PharmacyCodes.blocked("MNAZI")).isFalse();
    assertThat(PharmacyCodes.blocked("RAPE")).isTrue();
    assertThat(PharmacyCodes.blocked("GRAPE")).isFalse();
    assertThat(PharmacyCodes.blocked("DICKSON")).isFalse();
    assertThat(PharmacyCodes.blocked("VISA")).isTrue();
    assertThat(PharmacyCodes.blocked("VISAKHA")).isFalse();
  }
}
