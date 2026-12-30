package org.identigon.incognito.core;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.identigon.alterego.AlterEgo;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.policy.ColumnPolicy;

/** Makes the transformers for {@code SENSITIVE} columns with a {@code redactionStrategy}. */
final class RedactionTransformers {

  private RedactionTransformers() {}

  static ColumnTransformer buildRedactionTransformer(
      ColumnPolicy colPolicy, AlterEgo alterEgo, String columnName, int sqlType) {
    RedactionStrategy strategy = colPolicy.redactionStrategy();
    String customConstant = colPolicy.redactionConstant();
    // Checked here, once, at pipeline-build time -- not inside the per-row lambda below (SPEC
    // §7.2: configuration errors are checked immediately, not per element). A custom constant
    // only makes sense for a text column: there's no safe, general way to interpret an
    // arbitrary caller string as e.g. a NUMERIC or DATE without a parsing scheme this project
    // doesn't have a use case for yet.
    if (customConstant != null && strategy == RedactionStrategy.CONSTANT && !isTextType(sqlType)) {
      throw new IncognitoException.ConfigException(
          "redactionConstant on column '"
              + columnName
              + "' requires a text-type column "
              + "(VARCHAR/CHAR/...) - its SQL type does not support a custom text placeholder.");
    }
    return switch (strategy) {
      case CLEAR -> (val, type, row) -> null;
      case CONSTANT ->
          (val, type, row) -> {
            if (val == null) {
              return null;
            }
            if (customConstant != null) {
              return alterEgo.constant(customConstant).apply("");
            }
            return redactedConstant(alterEgo, type);
          };
      case MASK ->
          (val, type, row) -> {
            if (val == null) {
              return null;
            }
            // Masking is defined only over text; a numeric/temporal/opaque column instead gets a
            // type-appropriate redacted constant so the redacted value still fits the column.
            if (isTextType(type)) {
              return alterEgo.mask('*', 0).apply(val.toString());
            }
            return redactedConstant(alterEgo, type);
          };
    };
  }

  private static boolean isTextType(int sqlType) {
    return switch (sqlType) {
      case Types.VARCHAR,
          Types.CHAR,
          Types.NVARCHAR,
          Types.LONGVARCHAR,
          Types.LONGNVARCHAR,
          Types.CLOB ->
          true;
      default -> false;
    };
  }

  /**
   * Whether a redaction writes null in place of a real value: {@code CLEAR} always does, and the
   * others do for a type {@link #redactedConstant} has no placeholder for.
   */
  static boolean redactsToNull(RedactionStrategy strategy, Integer sqlType) {
    return strategy == RedactionStrategy.CLEAR
        || (strategy != null && sqlType != null && !hasRedactedConstant(sqlType));
  }

  /** Whether {@link #redactedConstant} has a placeholder for this type, rather than null. */
  static boolean hasRedactedConstant(int sqlType) {
    return isTextType(sqlType)
        || switch (sqlType) {
          case Types.INTEGER,
              Types.SMALLINT,
              Types.TINYINT,
              Types.BIGINT,
              Types.BOOLEAN,
              Types.BIT,
              Types.DATE,
              Types.TIMESTAMP,
              Types.TIMESTAMP_WITH_TIMEZONE,
              Types.NUMERIC,
              Types.DECIMAL,
              Types.REAL,
              Types.FLOAT,
              Types.DOUBLE ->
              true;
          default -> false;
        };
  }

  /**
   * A type-appropriate redacted constant, produced by alterego ({@code AlterEgo.redact}/ {@code
   * constant}) so a {@code CONSTANT}/{@code MASK} redaction fits a numeric, temporal, boolean or
   * opaque column rather than only text (SPEC §1.4 - value production is AlterEgo's).
   */
  // Package-private so a test can hold it to hasRedactedConstant.
  static Object redactedConstant(AlterEgo alterEgo, int sqlType) {
    return switch (sqlType) {
      case Types.VARCHAR,
          Types.CHAR,
          Types.NVARCHAR,
          Types.LONGVARCHAR,
          Types.LONGNVARCHAR,
          Types.CLOB ->
          alterEgo.constant("REDACTED").apply("");
      case Types.INTEGER, Types.SMALLINT, Types.TINYINT -> alterEgo.redact(Integer.class).apply(0);
      case Types.BIGINT -> alterEgo.redact(Long.class).apply(0L);
      case Types.BOOLEAN, Types.BIT -> alterEgo.redact(Boolean.class).apply(Boolean.FALSE);
      case Types.DATE -> alterEgo.redact(LocalDate.class).apply(LocalDate.EPOCH);
      case Types.TIMESTAMP -> alterEgo.redact(LocalDateTime.class).apply(LocalDateTime.now());
      case Types.TIMESTAMP_WITH_TIMEZONE -> alterEgo.redact(Instant.class).apply(Instant.now());
      case Types.NUMERIC, Types.DECIMAL, Types.REAL, Types.FLOAT, Types.DOUBLE ->
          alterEgo.constant(BigDecimal.ZERO).apply(BigDecimal.ZERO);
      default -> null; // opaque types (bytea/OTHER/ARRAY): valid only if the column is nullable
    };
  }
}
