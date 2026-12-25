package org.identigon.effigies;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.identigon.effigies.PolicyInferrer.Heuristic;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.junit.jupiter.api.Test;

class PolicyInferrerTest {

  private final PolicyInferrer inferrer = new PolicyInferrer();

  @Test
  void recognisesColumnNames() {
    Map<Heuristic, List<String>> expected =
        Map.ofEntries(
            Map.entry(
                Heuristic.EMAIL,
                List.of("email", "user_email", "contact_email", "email_address", "e_mail")),
            Map.entry(
                Heuristic.PHONE,
                List.of("phone", "mobile", "fax", "phone_number", "contact_mobile")),
            Map.entry(Heuristic.FIRST_NAME, List.of("first_name", "firstName", "FIRSTNAME")),
            Map.entry(Heuristic.LAST_NAME, List.of("last_name", "surname")),
            Map.entry(Heuristic.FULL_NAME, List.of("full_name")),
            Map.entry(Heuristic.NHS_NUMBER, List.of("nhs_number")),
            Map.entry(
                Heuristic.NATIONAL_INSURANCE_NUMBER, List.of("nino", "national_insurance_number")),
            Map.entry(Heuristic.OTHER_NATIONAL_ID, List.of("ssn", "social_security_no", "tax_id")),
            Map.entry(Heuristic.PASSPORT, List.of("passport", "passport_number", "passport_no")),
            Map.entry(
                Heuristic.DRIVING_LICENCE,
                List.of("driving_licence", "driving_license_number", "driver_license_no")),
            Map.entry(
                Heuristic.CARD_NUMBER,
                List.of("credit_card", "credit_card_number", "card_number", "cc_number")),
            Map.entry(Heuristic.POSTCODE, List.of("postcode", "postal_code", "zip_code", "zip")),
            Map.entry(Heuristic.DATE_OF_BIRTH, List.of("dob", "birth_date", "date_of_birth")));

    assertEquals(Heuristic.values().length, expected.size(), "every heuristic is exercised");
    expected.forEach((heuristic, columns) ->
        columns.forEach(
            column -> assertEquals(Optional.of(heuristic), inferrer.infer(column), column)));
  }

  @Test
  void suggestsNothingForAColumnThatOnlyDescribesTheValue() {
    // A prefix such as "has_email" still matches, since the name does end in "email".
    for (String column : List.of("email_verified", "email_opt_in", "phone_confirmed")) {
      assertEquals(Optional.empty(), inferrer.infer(column), column);
    }
  }

  @Test
  void suggestsNothingForAnUnrecognisedColumnName() {
    assertEquals(Optional.empty(), inferrer.infer("status"));
    assertEquals(Optional.empty(), inferrer.infer("quantity"));
  }

  @Test
  void rolesFollowWhetherTheValueIdentifiesAPersonAlone() {
    for (Heuristic heuristic : Heuristic.values()) {
      ColumnRole expected =
          switch (heuristic) {
            case POSTCODE, DATE_OF_BIRTH -> ColumnRole.QUASI_ID;
            case CARD_NUMBER -> ColumnRole.SENSITIVE;
            default -> ColumnRole.DIRECT_ID;
          };
      assertEquals(expected, heuristic.role(), heuristic.name());
    }
  }

  @Test
  void suggestsAGeneratorOnlyWhereOneFits() {
    assertEquals(Optional.of(DirectIdStrategy.ALTEREGO_EMAIL), Heuristic.EMAIL.strategy());
    assertEquals(Optional.of(DirectIdStrategy.ALTEREGO_PHONE), Heuristic.PHONE.strategy());
    assertEquals(
        Optional.of(DirectIdStrategy.ALTEREGO_FIRST_NAME), Heuristic.FIRST_NAME.strategy());
    assertEquals(Optional.of(DirectIdStrategy.ALTEREGO_LAST_NAME), Heuristic.LAST_NAME.strategy());
    assertEquals(Optional.of(DirectIdStrategy.ALTEREGO_NAME), Heuristic.FULL_NAME.strategy());
    assertEquals(
        Optional.of(DirectIdStrategy.ALTEREGO_NINO),
        Heuristic.NATIONAL_INSURANCE_NUMBER.strategy());
    assertEquals(
        Optional.of(DirectIdStrategy.ALTEREGO_NHS_NUMBER), Heuristic.NHS_NUMBER.strategy());
    assertEquals(
        Optional.of(DirectIdStrategy.ALTEREGO_PASSPORT_NUMBER), Heuristic.PASSPORT.strategy());
    assertEquals(
        Optional.of(DirectIdStrategy.ALTEREGO_DRIVING_LICENCE_NUMBER),
        Heuristic.DRIVING_LICENCE.strategy());
    assertEquals(Optional.empty(), Heuristic.OTHER_NATIONAL_ID.strategy());
    assertEquals(Optional.empty(), Heuristic.CARD_NUMBER.strategy());
  }
}
