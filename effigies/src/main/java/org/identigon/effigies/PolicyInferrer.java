package org.identigon.effigies;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;

/** Suggests a column's role from its name. Only ever a suggestion: nothing here assigns a role. */
class PolicyInferrer {

  /**
   * What a column name can look like, tried in declaration order. Patterns are anchored to the end
   * of the name where the unanchored form would match a column that only describes the value, such
   * as the booleans {@code email_verified} and {@code phone_confirmed}.
   */
  enum Heuristic {
    EMAIL(
        ".*e[-_]?mail(_?address)?$",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_EMAIL,
        "an email address"),
    PHONE(
        ".*(phone|mobile|fax)(_?number)?$",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_PHONE,
        "a phone number"),
    FIRST_NAME(
        ".*first_?name.*",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_FIRST_NAME,
        "a person's first name"),
    LAST_NAME(
        ".*(last_?name|surname).*",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_LAST_NAME,
        "a person's last name"),
    FULL_NAME(
        ".*full_?name.*",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_NAME,
        "a person's full name"),
    NHS_NUMBER(
        ".*nhs_?num.*",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_NHS_NUMBER,
        "an NHS number"),
    NATIONAL_INSURANCE_NUMBER(
        ".*(nino|national_?insurance).*",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_NINO,
        "a UK National Insurance number"),
    /** No strategy: there is no generator for a social security or tax number. */
    OTHER_NATIONAL_ID(
        ".*(ssn|social_?security|tax_?id).*",
        ColumnRole.DIRECT_ID,
        null,
        "a social security or tax number"),
    PASSPORT(
        ".*passport(_?number|_?no)?$",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_PASSPORT_NUMBER,
        "a passport number"),
    DRIVING_LICENCE(
        ".*driv(ing|er)_?licen[cs]e(_?number|_?no)?$",
        ColumnRole.DIRECT_ID,
        DirectIdStrategy.ALTEREGO_DRIVING_LICENCE_NUMBER,
        "a driving licence number"),
    /** SENSITIVE, because a card number is conventionally redacted rather than fabricated. */
    CARD_NUMBER(
        ".*(credit_?card|card_?number|cc_?number)$",
        ColumnRole.SENSITIVE,
        null,
        "a payment card number"),
    /** QUASI_ID: a postcode covers several addresses, so it does not identify a person alone. */
    POSTCODE(
        ".*(post_?code|postal_?code|zip_?code|zip)$",
        ColumnRole.QUASI_ID,
        DirectIdStrategy.ALTEREGO_POSTCODE,
        "a postcode"),
    DATE_OF_BIRTH(
        ".*(dob|birth_?date|date_of_birth).*", ColumnRole.QUASI_ID, null, "a date of birth");

    private final Pattern pattern;
    private final ColumnRole role;
    private final DirectIdStrategy strategy;
    private final String looksLike;

    Heuristic(String regex, ColumnRole role, DirectIdStrategy strategy, String looksLike) {
      this.pattern = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
      this.role = role;
      this.strategy = strategy;
      this.looksLike = looksLike;
    }

    /** The suggested role. */
    ColumnRole role() {
      return role;
    }

    /** The generator that fits, or empty if none does and the author has to choose. */
    Optional<DirectIdStrategy> strategy() {
      return Optional.ofNullable(strategy);
    }

    /** What the column seems to hold, completing "the name looks like ...". */
    String looksLike() {
      return looksLike;
    }
  }

  Optional<Heuristic> infer(String columnName) {
    return Arrays.stream(Heuristic.values())
        .filter(h -> h.pattern.matcher(columnName).matches())
        .findFirst();
  }
}
