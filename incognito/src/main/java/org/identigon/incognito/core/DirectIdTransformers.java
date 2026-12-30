package org.identigon.incognito.core;

import java.sql.Types;
import java.util.Locale;
import org.identigon.alterego.AlterEgo;
import org.identigon.alterego.AlterEgoCollisionException;
import org.identigon.alterego.Randomness;
import org.identigon.alterego.Transformation;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.ColumnPolicy;

/**
 * Makes the transformers for {@code DIRECT_ID} and {@code UNIQUE_CANDIDATE_KEY} columns, and for a
 * {@code QUASI_ID} column that names a typed generator.
 */
final class DirectIdTransformers {

  private DirectIdTransformers() {}

  static ColumnTransformer buildDirectIdTransformer(
      ColumnPolicy colPolicy, AlterEgo alterEgo, SchemaInspector.TableMetadata tableMeta) {
    String tableName = tableMeta.tableName();
    DirectIdStrategy strategy = colPolicy.directIdStrategy();
    // Only reachable null for UNIQUE_CANDIDATE_KEY, which shares this method: a DIRECT_ID
    // column with a null strategy fails closed in SchemaDiscoveryStage.validateTablePolicy
    // (ADR-0029) before TableTransformLoadStage ever runs.
    if (strategy == null) {
      strategy = DirectIdStrategy.ALTEREGO_GENERIC;
    }

    String domain = "incognito:" + tableName + ":" + colPolicy.columnName();
    // A unique constraint needs distinct values whatever the role, or the load fails part-way.
    boolean isUnique =
        colPolicy.role() == ColumnRole.UNIQUE_CANDIDATE_KEY
            || tableMeta.uniqueCandidateKeys().contains(colPolicy.columnName());

    Transformation<String> transformation =
        switch (strategy) {
          case ALTEREGO_NAME -> alterEgo.fullName();
          case ALTEREGO_FIRST_NAME -> alterEgo.firstName();
          case ALTEREGO_LAST_NAME -> alterEgo.lastName();
          case ALTEREGO_ORGANISATION -> alterEgo.organisationName();
          case ALTEREGO_CITY -> alterEgo.city();
          case ALTEREGO_STREET_ADDRESS -> alterEgo.streetAddress();
          case ALTEREGO_POSTCODE -> alterEgo.postcode();
          case ALTEREGO_EMAIL -> alterEgo.emailAddress();
          case ALTEREGO_PHONE -> alterEgo.phoneNumber();
          case ALTEREGO_DOMAIN -> alterEgo.domainName();
          case ALTEREGO_URL -> alterEgo.url();
          case ALTEREGO_NINO -> alterEgo.nationalInsuranceNumber();
          case ALTEREGO_NHS_NUMBER -> alterEgo.nhsNumber();
          case ALTEREGO_PASSPORT_NUMBER -> alterEgo.passportNumber();
          case ALTEREGO_DRIVING_LICENCE_NUMBER -> alterEgo.drivingLicenceNumber();
          case ALTEREGO_GENERIC ->
              alterEgo.bind(domain, (input, ctx) -> fabricateShapePreserving(input, ctx.random()));
        };

    Transformation<String> finalTransformation =
        isUnique ? transformation.unique() : transformation;

    return (value, sqlType, row) -> {
      if (value == null) {
        return null;
      }
      // Routed through the row's RecordScope, not called bare: it's a no-op for every
      // strategy above except CITY/POSTCODE/PHONE, which is exactly the point - those three
      // (and only those three) cohere on the same UK region within one row when more than
      // one is present (alterego SPEC §6.3). Every other strategy's output is unaffected,
      // since only those three ever consult record-scoped attributes at all.
      if (!isUnique) {
        return row.scope().apply(finalTransformation, value.toString());
      }
      try {
        return row.scope().apply(finalTransformation, value.toString());
      } catch (AlterEgoCollisionException e) {
        long seq = row.counter().getAndIncrement();
        if (sqlType == Types.INTEGER
            || sqlType == Types.BIGINT
            || sqlType == Types.NUMERIC
            || sqlType == Types.DECIMAL) {
          return seq;
        }
        return uniquenessFallback(row.scope().apply(transformation, value.toString()), seq);
      }
    };
  }

  /**
   * Length-preserving uniqueness fallback for a string {@code UNIQUE_CANDIDATE_KEY} once AlterEgo's
   * {@code unique()} retry budget is exhausted: overlays a zero-padded sequence onto the TAIL of
   * the fabricated value, keeping the exact original length so a fixed-width / CHECK constraint
   * still holds (Goal 1). Interim - full format-preserving generation is the deferred alterego
   * delegation (see PLAN).
   */
  static String uniquenessFallback(String base, long seq) {
    int n = base.length();
    if (n == 0) {
      return base;
    }
    int width = Math.min(n, 6);
    long mod = 1L;
    for (int i = 0; i < width; i++) {
      mod *= 10L;
    }
    String digits = String.format(Locale.ROOT, "%0" + width + "d", Math.floorMod(seq, mod));
    return base.substring(0, n - width) + digits;
  }

  /**
   * Salt-keyed, shape/length-preserving fabrication: each character is replaced by a random one of
   * the same class (digit/upper/lower) drawn from AlterEgo's HMAC-SHA256 stream; other characters
   * are kept so length and format survive (helps satisfy CHECK/length constraints - Goal 1).
   *
   * <p>This is a caller-supplied strategy bound via {@code alterEgo.bind(domain, ...)}: the random
   * characters come from AlterEgo's salt-keyed stream ({@code ctx.random()}) and it inherits
   * determinism / {@code unique()} / record-coherence parity from the bind, so only the
   * character-class walk is local. Running on AlterEgo's extension API, this is not a SPEC §1.4
   * violation, and by decision it stays here (no migration to a core built-in is planned). It
   * carries <em>no</em> fictionality guarantee - unattainable for an arbitrary shape (a guarantee
   * needs a reserved space, hence a known format); that guarantee is delivered only by the typed
   * generators ({@code emailAddress()}, {@code phoneNumber()}, the identifier built-ins).
   */
  static String fabricateShapePreserving(String input, Randomness r) {
    StringBuilder sb = new StringBuilder(input.length());
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      if (Character.isDigit(c)) {
        sb.append(r.digit());
      } else if (c >= 'A' && c <= 'Z') {
        sb.append(r.letterUpper());
      } else if (c >= 'a' && c <= 'z') {
        sb.append(r.letterLower());
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }
}
