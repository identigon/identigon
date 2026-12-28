package org.identigon.effigies;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SurrogateStrategy;

/**
 * The plain-language explanation of a policy that heads every scaffolded draft. Values come from
 * the policy model's own enums, and each switch below is exhaustive, so a role or strategy cannot
 * be added without being explained here.
 */
final class PolicyGuide {

  private PolicyGuide() {}

  /** The order roles are explained in: the ones an author chooses between come first. */
  static final List<ColumnRole> USABLE_ROLES =
      List.of(
          ColumnRole.DIRECT_ID,
          ColumnRole.QUASI_ID,
          ColumnRole.SENSITIVE,
          ColumnRole.PAYLOAD,
          ColumnRole.PRIMARY_KEY,
          ColumnRole.FOREIGN_KEY,
          ColumnRole.UNIQUE_CANDIDATE_KEY,
          ColumnRole.INHERITED_ATTRIBUTE);

  private static final String INTRODUCTION =
      """
      Draft Identigon policy: what happens to each column when the database is copied.

      What to do:
        1. Give every column a role. Suggestions are guesses from column names and keys, so
           check each one. For help choosing, see https://identigon.org/classify-columns
        2. Fill in the settings that role needs. They are listed under "Roles" below.
        3. Run the "validate" command. It lists everything still missing or wrong.
        4. When it passes, use the "run" command to make the copy.

      Nothing is copied while any column listed here has no role. To leave a whole table out,
      delete it from this file, unless a table you are copying has a foreign key to it.

      Roles
      """;

  private static final String COLUMN_TYPES =
      """

      Column types shown below are JDBC's own names, which can differ from the database's:
      PostgreSQL's BOOLEAN appears as BIT, and TEXT as VARCHAR.
      """;

  /** The whole explanation, as YAML comment lines. */
  static String header() {
    String roles =
        USABLE_ROLES.stream()
            .map(role -> "\n  " + role + " - " + describe(role) + "\n")
            .collect(Collectors.joining());
    return (INTRODUCTION + roles + COLUMN_TYPES)
        .lines()
        .map(line -> line.isEmpty() ? "#\n" : "# " + line + "\n")
        .collect(Collectors.joining());
  }

  private static String describe(ColumnRole role) {
    return switch (role) {
      case DIRECT_ID ->
          """
          identifies a person on its own: a name, an email address, an NHS number.
              Replaced with a fictional value.
              directIdStrategy (required) - the kind of value to generate:
          """
              + options(
                  DirectIdStrategy.values(), DirectIdStrategy::policyName, PolicyGuide::describe);
      case QUASI_ID ->
          """
          helps to identify a person when combined with other columns: a date of
              birth, a postcode. Always replaced.
              quasiIdStrategy (SYNTHESISE if left out):
          """
              + options(QuasiIdStrategy.values(), PolicyGuide::describe)
              + """

                  directIdStrategy (required for SYNTHESISE, except on a date or timestamp) -
                  the kind of value to generate, from the DIRECT_ID list.
                  jitterDays (optional, JITTER_DAYS only) - most days to move by; 14 if left out.
                  coherenceGroup (optional, JITTER_DAYS only) - any name. Dates sharing it move
                  by the same amount, so the gaps between them are kept. Give them the same
                  jitterDays.\
              """;
      case SENSITIVE ->
          """
          private, but not an identifier: a health flag, free-text notes.
              distinguishing (required) - could the value alone point to one person?
                false - no, many people share it. The real value is kept.
                true  - yes. Also give a redactionStrategy (or a quasiIdStrategy, as above):
          """
              + options(RedactionStrategy.values(), PolicyGuide::describe)
              + """

                  redactionConstant (optional, CONSTANT on a text column only) - the text to write.\
              """;
      case PAYLOAD ->
          """
          ordinary data that says nothing about who a person is: an order status, a
              price. THE REAL VALUE IS KEPT.\
          """;
      case PRIMARY_KEY ->
          """
          the table's own key.
              surrogateStrategy (SEQUENTIAL_LONG if left out):
          """
              + options(SurrogateStrategy.values(), PolicyGuide::describe);
      case FOREIGN_KEY ->
          """
          points to a row in another table. Rewritten to match that row's new key.
              references (required, unless the key spans several columns) - the table and column it
              points to, for example { table: customers, column: id }\
          """;
      case UNIQUE_CANDIDATE_KEY ->
          """
          identifies a person or record, and no two rows may share a value: an
              account number. Replaced with a value that is also unique.
              directIdStrategy (optional) - from the DIRECT_ID list.\
          """;
      case INHERITED_ATTRIBUTE ->
          """
          a copy of a value held in a parent table. Given the same replacement as
              the original.
              derivedFrom (required) - where the original is, for example
              { table: customers, column: full_name }\
          """;
      case GENERATED_COLUMN,
          BIOMETRIC_MEDIA,
          SPATIAL_GEOMETRY,
          ARRAY_ELEMENT,
          NETWORK_INET,
          JSON_DOCUMENT ->
          throw new IllegalArgumentException("not a role an author assigns: " + role);
    };
  }

  private static String describe(DirectIdStrategy strategy) {
    return switch (strategy) {
      case ALTEREGO_NAME -> "full name";
      case ALTEREGO_FIRST_NAME -> "first name";
      case ALTEREGO_LAST_NAME -> "last name";
      case ALTEREGO_ORGANISATION -> "company or organisation name";
      case ALTEREGO_CITY -> "UK town or city";
      case ALTEREGO_STREET_ADDRESS -> "street address";
      case ALTEREGO_POSTCODE -> "UK postcode";
      case ALTEREGO_EMAIL -> "email address that can never be delivered";
      case ALTEREGO_PHONE -> "UK phone number reserved for fiction";
      case ALTEREGO_DOMAIN -> "internet domain name";
      case ALTEREGO_URL -> "web address";
      case ALTEREGO_NINO -> "UK National Insurance number";
      case ALTEREGO_NHS_NUMBER -> "NHS number";
      case ALTEREGO_PASSPORT_NUMBER -> "UK passport number";
      case ALTEREGO_DRIVING_LICENCE_NUMBER -> "GB driving licence number";
      case ALTEREGO_GENERIC -> "random, in the original's shape; MAY LOOK REAL";
    };
  }

  private static String describe(QuasiIdStrategy strategy) {
    return switch (strategy) {
      case SYNTHESISE -> "new value; a date moves by up to five years";
      case JITTER_WITHIN_MONTH -> "date moves within its own month";
      case JITTER_WITHIN_YEAR -> "date moves within its own year; not for a date of birth";
      case JITTER_DAYS -> "date moves by a few days, set by jitterDays";
    };
  }

  private static String describe(RedactionStrategy strategy) {
    return switch (strategy) {
      case CLEAR -> "empty it (the column must allow nulls)";
      case MASK -> "replace every character with *";
      case CONSTANT -> "write the same placeholder in every row";
    };
  }

  private static String describe(SurrogateStrategy strategy) {
    return switch (strategy) {
      case SEQUENTIAL_LONG -> "new numbers: 1, 2, 3, ...";
      case UUID_V4 -> "new random UUIDs";
      case PASSTHROUGH_SURROGATE -> "KEEPS THE REAL KEY; only if it identifies nobody";
    };
  }

  /** One indented line per value, with the descriptions lined up. */
  private static <E extends Enum<E>> String options(E[] values, Function<E, String> describe) {
    return options(values, E::name, describe);
  }

  private static <E> String options(
      E[] values, Function<E, String> nameOf, Function<E, String> describe) {
    int width = Arrays.stream(values).mapToInt(v -> nameOf.apply(v).length()).max().orElse(0);
    return Arrays.stream(values)
        .map(v -> {
          String name = nameOf.apply(v);
          return "      " + name + " ".repeat(width - name.length()) + " - " + describe.apply(v);
        })
        .collect(Collectors.joining("\n"));
  }

  /** The values of {@code values}, as shown beside a setting: {@code A | B | C}. */
  static <E extends Enum<E>> String choices(E[] values) {
    return Arrays.stream(values).map(E::name).collect(Collectors.joining(" | "));
  }
}
