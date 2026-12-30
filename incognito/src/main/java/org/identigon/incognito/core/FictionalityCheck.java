package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.SqlIdentifiers;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Checks that every column written by a typed generator holds only values that generator can
 * produce, none of which can be real (SPEC §4.3): a {@code DIRECT_ID} with that {@code
 * directIdStrategy}, or a {@code QUASI_ID SYNTHESISE} column carrying the same hint (Appendix B,
 * ADR-0031). {@link TableTransformLoadStage} routes both through the same generator, so both have
 * the same guarantee.
 */
final class FictionalityCheck implements VerificationCheck {

  /** RFC 2606 reserved domains that AlterEgo uses for fictional emails. */
  private static final List<String> RESERVED_EMAIL_DOMAINS =
      List.of("example.com", "example.net", "example.org", "example.co.uk", "example.org.uk");

  /**
   * Matches exactly the domains {@code DomainNameStrategy} (alterego) can produce: one of its three
   * reserved second-level domains, or a freshly-minted subdomain of one of its three reserved TLDs
   * (RFC 2606).
   */
  private static final String RESERVED_DOMAIN_REGEX =
      "^(example\\.com|example\\.net|example\\.org|[a-z]+\\.(test|example|invalid))$";

  /**
   * As {@link #RESERVED_DOMAIN_REGEX}, wrapped in the scheme + optional path {@code UrlStrategy}
   * adds.
   */
  private static final String RESERVED_URL_REGEX =
      "^https?://(example\\.com|example\\.net|example\\.org|"
          + "[a-z]+\\.(test|example|invalid))(/.*)?$";

  /**
   * {@code PostcodeStrategy}'s default (non-{@code realistic}) guarantee (ADR-0005, alterego): the
   * inward code's last letter is drawn only from these - letters Royal Mail never uses there - so
   * the output can never coincide with a real, deliverable postcode.
   */
  private static final List<String> POSTCODE_NEVER_USED_LETTERS =
      List.of("C", "I", "K", "M", "O", "V");

  /**
   * {@code NationalInsuranceNumberStrategy}'s guarantee (alterego): every output starts with the
   * {@code QQ} prefix, which HMRC structurally never allocates - so the output can never coincide
   * with a real National Insurance number (NINO).
   */
  private static final String NINO_RESERVED_PREFIX = "QQ ";

  /**
   * {@code NhsNumberStrategy}'s guarantee (alterego): every output starts with the {@code 999}
   * prefix, reserved for test/synthetic use and never issued to a real patient - so the output can
   * never coincide with a real NHS number.
   */
  private static final String NHS_NUMBER_RESERVED_PREFIX = "999 ";

  /**
   * {@code PassportNumberStrategy}'s guarantee (alterego): every output starts with the {@code ZZ}
   * prefix, structurally impossible on a real UK passport (which must be 9 numeric digits) - so the
   * output can never coincide with a real passport number.
   */
  private static final String PASSPORT_NUMBER_RESERVED_PREFIX = "ZZ";

  /**
   * {@code DrivingLicenceNumberStrategy}'s guarantee (alterego): every output starts with the
   * {@code 99999} surname block, which implies a zero-letter surname and can never occur on a real
   * licence - so the output can never coincide with a real driving licence number.
   */
  private static final String DRIVING_LICENCE_NUMBER_RESERVED_PREFIX = "99999";

  /**
   * {@code PhoneNumberStrategy}'s guarantee under its default (non-{@code realistic}) options
   * (alterego, {@code GB/phone-ranges.txt}, sourced from Ofcom's drama-number table): every
   * digit-only output starts with one of these 8-digit area-coded prefixes, followed by exactly 3
   * free digits - never a connectable number. Unlike QQ/999/ZZ/99999 above (fixed by the algorithm
   * itself), this list mirrors a loaded dictionary file rather than an algorithmic constant, so it
   * must be kept in sync with that file by hand if it ever changes.
   */
  private static final List<String> PHONE_RESERVED_PREFIXES =
      List.of(
          "01134960",
          "01144960",
          "01154960",
          "01164960",
          "01174960",
          "01184960",
          "01214960",
          "01314960",
          "01414960",
          "01514960",
          "01614960",
          "01632960",
          "01914980",
          "02079460",
          "02896496",
          "02920180",
          "03069990",
          "07700900",
          "08081570",
          "09098790");

  /**
   * The values one of alterego's typed generators can produce, none of which can be real.
   *
   * @param condition gives the SQL that is true of a value in the space, for a quoted column name
   * @param problem what a value outside the space is, for the message after a count of them
   */
  private record ReservedSpace(UnaryOperator<String> condition, String problem) {}

  /**
   * Every strategy with a typed fictionality check. Any other strategy has no guarantee to verify,
   * so its columns get the source-value survival check instead (SPEC §4.3).
   */
  private static final Map<DirectIdStrategy, ReservedSpace> RESERVED_SPACES =
      Map.of(
          DirectIdStrategy.ALTEREGO_EMAIL,
          new ReservedSpace(
              column -> anyOf(RESERVED_EMAIL_DOMAINS, d -> column + " LIKE '%@" + d + "'"),
              "email(s) not using RFC 2606 reserved domains"),
          DirectIdStrategy.ALTEREGO_POSTCODE,
          new ReservedSpace(
              column ->
                  anyOf(POSTCODE_NEVER_USED_LETTERS, l -> "RIGHT(" + column + ", 1) = '" + l + "'"),
              "postcode(s) not using the guaranteed-fictional inward-code letter"),
          DirectIdStrategy.ALTEREGO_DOMAIN,
          new ReservedSpace(
              column -> column + " ~ '" + RESERVED_DOMAIN_REGEX + "'",
              "domain(s) not using RFC 2606 reserved domains/TLDs"),
          DirectIdStrategy.ALTEREGO_URL,
          new ReservedSpace(
              column -> column + " ~ '" + RESERVED_URL_REGEX + "'",
              "URL(s) not using a reserved scheme/domain"),
          DirectIdStrategy.ALTEREGO_PHONE,
          new ReservedSpace(
              FictionalityCheck::isReservedPhoneNumber,
              "phone number(s) not using a reserved Ofcom drama-number range"),
          DirectIdStrategy.ALTEREGO_NINO,
          startingWith(
              NINO_RESERVED_PREFIX, "NINO(s) not using the guaranteed-fictional QQ prefix"),
          DirectIdStrategy.ALTEREGO_NHS_NUMBER,
          startingWith(
              NHS_NUMBER_RESERVED_PREFIX,
              "NHS number(s) not using the reserved 999 test-range prefix"),
          DirectIdStrategy.ALTEREGO_PASSPORT_NUMBER,
          startingWith(
              PASSPORT_NUMBER_RESERVED_PREFIX,
              "passport number(s) not using the structurally-impossible ZZ prefix"),
          DirectIdStrategy.ALTEREGO_DRIVING_LICENCE_NUMBER,
          startingWith(
              DRIVING_LICENCE_NUMBER_RESERVED_PREFIX,
              "driving licence number(s) not using the zero-letter-surname 99999 block"));

  /** Whether columns with this strategy, which may be null, get this check. */
  static boolean covers(DirectIdStrategy strategy) {
    return strategy != null && RESERVED_SPACES.containsKey(strategy);
  }

  @Override
  public void check(
      PipelineContext context,
      List<String> tables,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      VerificationFindings findings) {
    try (SchemaConnection target = SchemaConnection.target(context)) {
      for (String tableName : tables) {
        TablePolicy tablePolicy = context.policy().table(tableName).orElse(null);
        if (tablePolicy == null) {
          continue;
        }
        for (ColumnPolicy colPolicy : tablePolicy.columns().values()) {
          // A column with no typed check, such as ALTEREGO_GENERIC, has no guarantee to verify. It
          // is not recorded as verified, so that the DPIA report does not overstate it.
          if (usesGenerator(colPolicy)
              && covers(colPolicy.directIdStrategy())
              && verifyFictionality(
                  target,
                  tableName,
                  colPolicy.columnName(),
                  RESERVED_SPACES.get(colPolicy.directIdStrategy()),
                  findings)) {
            findings.fictionalityVerifiedColumns().add(tableName + "." + colPolicy.columnName());
          }
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Verification failed", e);
    }
  }

  private static boolean usesGenerator(ColumnPolicy colPolicy) {
    return colPolicy.role() == ColumnRole.DIRECT_ID
        || (colPolicy.role() == ColumnRole.QUASI_ID
            && (colPolicy.quasiIdStrategy() == null
                || colPolicy.quasiIdStrategy() == QuasiIdStrategy.SYNTHESISE));
  }

  private static ReservedSpace startingWith(String prefix, String problem) {
    return new ReservedSpace(column -> column + " LIKE '" + prefix + "%'", problem);
  }

  /** Compares digits only, so that spaces or a leading + never cause a false failure. */
  private static String isReservedPhoneNumber(String column) {
    String digits = "REGEXP_REPLACE(" + column + ", '[^0-9]', '', 'g')";
    return anyOf(PHONE_RESERVED_PREFIXES, prefix -> digits + " LIKE '" + prefix + "___'");
  }

  private static String anyOf(List<String> values, UnaryOperator<String> condition) {
    return values.stream().map(condition).collect(Collectors.joining(" OR "));
  }

  /**
   * Records a failure if any value of a column is outside the reserved space of its generator.
   *
   * @return whether every value is inside it
   */
  private static boolean verifyFictionality(
      SchemaConnection conn,
      String tableName,
      String columnName,
      ReservedSpace reserved,
      VerificationFindings findings)
      throws SQLException {
    String column = SqlIdentifiers.quote(columnName);
    String sql =
        "SELECT COUNT(*) FROM "
            + conn.table(tableName)
            + " WHERE "
            + column
            + " IS NOT NULL AND NOT ("
            + reserved.condition().apply(column)
            + ")";

    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      rs.next();
      long outside = rs.getLong(1);
      if (outside == 0) {
        return true;
      }
      findings.fail(
          tableName,
          "Fictionality violation: "
              + tableName
              + "."
              + columnName
              + " has "
              + outside
              + " "
              + reserved.problem());
      return false;
    }
  }
}
