package org.identigon.incognito.core;

import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.identigon.alterego.AlterEgo;
import org.identigon.alterego.Transformation;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/** Makes the transformers for {@code QUASI_ID} columns. */
final class QuasiIdTransformers {

  private QuasiIdTransformers() {}

  /** SYNTHESISE window for dates: ±5y destroys the identifying year (SPEC Appendix B). */
  private static final int SYNTHESISE_DATE_WINDOW_DAYS = 1825;

  static ColumnTransformer buildQuasiIdTransformer(
      ColumnPolicy colPolicy,
      TablePolicy tablePolicy,
      AlterEgo alterEgo,
      SchemaInspector.TableMetadata tableMeta) {
    String tableName = tableMeta.tableName();
    String columnName = colPolicy.columnName();
    QuasiIdStrategy strategy = colPolicy.quasiIdStrategy();
    if (strategy == null) {
      strategy = QuasiIdStrategy.SYNTHESISE;
    }

    return switch (strategy) {
      case JITTER_WITHIN_MONTH ->
          shifted(
              alterEgo.shiftDate(AlterEgo.DateField.MONTH),
              alterEgo.shiftDateTime(AlterEgo.DateField.MONTH, 0),
              tableName,
              columnName);
      case JITTER_WITHIN_YEAR ->
          shifted(
              alterEgo.shiftDate(AlterEgo.DateField.YEAR),
              alterEgo.shiftDateTime(AlterEgo.DateField.YEAR, 0),
              tableName,
              columnName);
      case JITTER_DAYS -> {
        int days = jitterWindow(colPolicy);
        yield colPolicy.coherenceGroup() == null
            ? shifted(
                alterEgo.shiftDate(days), alterEgo.shiftDateTime(days, 0), tableName, columnName)
            : coherent(colPolicy, tablePolicy, alterEgo, tableMeta, days);
      }
      case SYNTHESISE -> synthesised(colPolicy, alterEgo, tableMeta);
    };
  }

  /** Shifts each date on its own. */
  private static ColumnTransformer shifted(
      Transformation<LocalDate> dateTransform,
      Transformation<LocalDateTime> dateTimeTransform,
      String tableName,
      String columnName) {
    return (value, sqlType, row) ->
        value == null
            ? null
            : shiftTemporal(value, dateTransform, dateTimeTransform, tableName, columnName);
  }

  /** Shifts the dates of a coherence group by one delta, shared along foreign keys (SPEC §4.2). */
  private static ColumnTransformer coherent(
      ColumnPolicy colPolicy,
      TablePolicy tablePolicy,
      AlterEgo alterEgo,
      SchemaInspector.TableMetadata tableMeta,
      int days) {
    String tableName = tableMeta.tableName();
    String group = colPolicy.coherenceGroup();
    List<String> groupColumns = coherentColumns(group, tablePolicy, tableMeta);
    Transformation<String> hmacer =
        alterEgo.bind(
            "incognito:jitterdelta:" + group,
            (input, c) -> {
              long d = c.random().nextLong(2L * days + 1) - days;
              return Long.toString(d);
            });

    return (value, sqlType, row) -> {
      if (value == null) {
        return null;
      }

      // Inherit the delta from the direct FK parent that anchors THIS coherence group.
      // Scoping the lookup by group means an unrelated parent's delta can never
      // contaminate, so multiple FKs are handled correctly (SPEC §4.2, guide §3).
      Long delta = null;
      for (Map.Entry<String, String> fk : tableMeta.foreignKeys().entrySet()) {
        Object fkValue = row.source().value(fk.getKey());
        if (fkValue != null) {
          Optional<Long> parentDelta =
              row.run().cascadeStore().getJitterDelta(group, fk.getValue(), fkValue);
          if (parentDelta.isPresent()) {
            delta = parentDelta.get();
            break;
          }
        }
      }

      // No anchor above: this entity originates the group - derive its own
      // salt-keyed delta (never pk.hashCode(); the source PK is known).
      if (delta == null) {
        String key =
            row.key() != null ? row.key().toString() : coherentRowKey(row.source(), groupColumns);
        delta = Long.parseLong(hmacer.apply(key));
      }

      // Re-publish the effective delta under this entity so deeper descendants
      // (grandchildren) inherit the same shift via a single one-hop lookup.
      if (row.key() != null) {
        row.run().cascadeStore().putJitterDelta(group, tableMeta.tableName(), row.key(), delta);
      }

      long d = delta;
      return shiftTemporal(
          value,
          date -> date.plusDays(d),
          dateTime -> dateTime.plusDays(d),
          tableName,
          colPolicy.columnName());
    };
  }

  private static ColumnTransformer synthesised(
      ColumnPolicy colPolicy, AlterEgo alterEgo, SchemaInspector.TableMetadata tableMeta) {
    String tableName = tableMeta.tableName();
    // Author-declared typed routing (SPEC Appendix B): a QUASI_ID SYNTHESISE column may
    // name a DirectIdStrategy to synthesise a guaranteed-fictional typed value (postcode,
    // city, street, ...) instead of a shape-preserving scramble. The routing is explicit,
    // never auto-detected (ADR-0017). Delegating to the DIRECT_ID transformer reuses the
    // single strategy->primitive switch, so the two can never diverge.
    if (colPolicy.directIdStrategy() != null) {
      return DirectIdTransformers.buildDirectIdTransformer(colPolicy, alterEgo, tableMeta);
    }
    String domain = "incognito:synth:" + tableName + ":" + colPolicy.columnName();
    // A temporal QI is shifted within a ±5y window (destroys the identifying year, SPEC
    // Appendix B) through the type-matched alterego primitive; a non-temporal value is
    // shape-fabricated. shiftDateTime (seconds=0) keeps the time-of-day and fits
    // TIMESTAMP/TIMESTAMPTZ columns, which shiftDate alone cannot. A non-temporal type with
    // no mapping and no hint is rejected fail-closed at discovery (SchemaDiscoveryStage).
    Transformation<LocalDate> dateTransform = alterEgo.shiftDate(SYNTHESISE_DATE_WINDOW_DAYS);
    Transformation<LocalDateTime> dateTimeTransform =
        alterEgo.shiftDateTime(SYNTHESISE_DATE_WINDOW_DAYS, 0);
    Transformation<String> strTransform =
        alterEgo.bind(
            domain,
            (input, ctx) -> DirectIdTransformers.fabricateShapePreserving(input, ctx.random()));
    return (value, sqlType, row) -> {
      if (value == null) {
        return null;
      }
      if (SchemaDiscoveryStage.isTemporalType(sqlType)) {
        return shiftTemporal(
            value, dateTransform, dateTimeTransform, tableName, colPolicy.columnName());
      }
      Object shifted = shiftTemporalOrNull(value, dateTransform, dateTimeTransform);
      return shifted != null ? shifted : strTransform.apply(value.toString());
    };
  }

  /**
   * Applies the matching alterego shift to a temporal value, preserving its Java/JDBC type: {@code
   * LocalDate}/{@code Date} via {@code dateT}; {@code Timestamp}/{@code LocalDateTime} via {@code
   * dateTimeT}; {@code OffsetDateTime} via {@code dateTimeT}, keeping its offset; and {@code
   * Instant} via {@code dateTimeT} at UTC. Returns {@code null} for any other type, which the
   * caller must not write unchanged. Routing date-time and timestamp columns through {@code
   * shiftDateTime} - not {@code shiftDate} alone - is what keeps them from passing through
   * unshifted (a real quasi-identifier surviving, SPEC §7.3). ({@code Instant} reuses {@code
   * shiftDateTime} at UTC rather than {@code shiftInstant} so a single path covers every jitter
   * mode - {@code shiftInstant} has no {@code DateField} overload, so it could not serve the
   * within-month / within-year modes.)
   */
  // Package-private for direct unit testing of the Instant/LocalDateTime branches, which the JDBC
  // read path (rs.getObject -> Date/Timestamp) does not reach.
  static Object shiftTemporalOrNull(
      Object value,
      Function<LocalDate, LocalDate> dateT,
      Function<LocalDateTime, LocalDateTime> dateTimeT) {
    if (value instanceof LocalDate ld) {
      return dateT.apply(ld);
    }
    if (value instanceof Date sd) {
      return Date.valueOf(dateT.apply(sd.toLocalDate()));
    }
    if (value instanceof Timestamp ts) {
      return Timestamp.valueOf(dateTimeT.apply(ts.toLocalDateTime()));
    }
    if (value instanceof LocalDateTime ldt) {
      return dateTimeT.apply(ldt);
    }
    if (value instanceof OffsetDateTime odt) {
      return dateTimeT.apply(odt.toLocalDateTime()).atOffset(odt.getOffset());
    }
    if (value instanceof Instant inst) {
      LocalDateTime shifted = dateTimeT.apply(LocalDateTime.ofInstant(inst, ZoneOffset.UTC));
      return shifted.toInstant(ZoneOffset.UTC);
    }
    return null;
  }

  /**
   * As {@link #shiftTemporalOrNull}, but fails for a type it cannot shift: the driver chooses the
   * type, and writing the value unchanged would copy a real date (SPEC §7.2).
   */
  static Object shiftTemporal(
      Object value,
      Function<LocalDate, LocalDate> dateT,
      Function<LocalDateTime, LocalDateTime> dateTimeT,
      String tableName,
      String columnName) {
    Object shifted = shiftTemporalOrNull(value, dateT, dateTimeT);
    if (shifted == null) {
      // Name the type, never the value: it is a real date (SPEC §7.3).
      throw new IncognitoException.ConstraintException(
          "Cannot move the dates in column '"
              + columnName
              + "' in table '"
              + tableName
              + "': the database driver returns them as "
              + value.getClass().getName()
              + ", which is not supported. To empty the column instead, use role SENSITIVE with"
              + " distinguishing: true and redactionStrategy: CLEAR.");
    }
    return shifted;
  }

  /** The most days {@code JITTER_DAYS} moves a column's dates by: its own setting, or 14. */
  static int jitterWindow(ColumnPolicy colPolicy) {
    return colPolicy.jitterDays() > 0 ? colPolicy.jitterDays() : 14;
  }

  /** The columns of a table that move by one coherence group's shared delta, in column order. */
  private static List<String> coherentColumns(
      String group, TablePolicy tablePolicy, SchemaInspector.TableMetadata tableMeta) {
    return tableMeta.columns().stream()
        .filter(column -> !tableMeta.generatedColumns().contains(column))
        .filter(column ->
            tablePolicy
                .column(column)
                .filter(SchemaDiscoveryStage::usesCoherenceGroup)
                .filter(colPol -> group.equals(colPol.coherenceGroup()))
                .isPresent())
        .toList();
  }

  /**
   * Stands in for the primary key of a row that has none when its delta is derived: every date in
   * the coherence group, so that each of them gets the same delta (SPEC §4.2).
   */
  private static String coherentRowKey(SourceRow row, List<String> groupColumns)
      throws SQLException {
    StringBuilder key = new StringBuilder();
    for (String column : groupColumns) {
      if (!key.isEmpty()) {
        key.append('|');
      }
      key.append(row.value(column));
    }
    return key.toString();
  }
}
