package org.identigon.incognito.core;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.identigon.incognito.api.AnonymisationReport.LintFinding;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DistinguishingLint;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.SqlIdentifiers;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Compares the real number of distinct values in each {@code SENSITIVE distinguishing: false}
 * column of the source with {@code maxCategoricalCardinality} (SPEC §4.1). The declaration is the
 * privacy gate, not this: it is a safety net against a wrong one.
 */
final class DistinguishingLintCheck implements VerificationCheck {

  /** Named after the stage, so that logging set up for it keeps working. */
  private static final System.Logger LOG = System.getLogger(VerificationStage.class.getName());

  /**
   * Margin above the threshold at which we skip the pg_stats pre-filter and run the exact count
   * directly. If pg_stats reports n_distinct within this factor of the threshold we fall through to
   * the exact query to avoid false negatives from stale statistics.
   */
  private static final double PG_STATS_MARGIN = 2.0;

  @Override
  public void check(
      PipelineContext context,
      List<String> tables,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      VerificationFindings findings) {
    DistinguishingLint mode = context.policy().distinguishingLint();
    if (mode == DistinguishingLint.OFF) {
      return;
    }
    int threshold = context.policy().maxCategoricalCardinality();
    try (SchemaConnection source = SchemaConnection.source(context)) {
      for (String tableName : tables) {
        TablePolicy tablePolicy = context.policy().table(tableName).orElse(null);
        if (tablePolicy == null) {
          continue;
        }
        for (ColumnPolicy colPolicy : tablePolicy.columns().values()) {
          if (colPolicy.role() != ColumnRole.SENSITIVE
              || !Boolean.FALSE.equals(colPolicy.distinguishing())) {
            continue;
          }
          String columnName = colPolicy.columnName();
          long distinctCount =
              countDistinctWithPgStatsPreFilter(source, tableName, columnName, threshold);
          if (distinctCount > threshold) {
            findings.lint().add(new LintFinding(tableName, columnName, distinctCount, threshold));
            String message = message(tableName, columnName, distinctCount, threshold);
            if (mode == DistinguishingLint.ERROR) {
              throw new IncognitoException.ConstraintException(message);
            }
            findings.warnings().add(message);
          }
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException(
          "Misdeclaration lint failed querying source database", e);
    }
  }

  private static String message(
      String tableName, String columnName, long distinctCount, int threshold) {
    return "Misdeclaration lint: "
        + tableName
        + "."
        + columnName
        + " is declared distinguishing: false but has "
        + distinctCount
        + " distinct values (threshold: "
        + threshold
        + "). Consider whether this column should be distinguishing: true.";
  }

  /**
   * Returns the distinct count of a column, using PostgreSQL {@code pg_stats.n_distinct} as a cheap
   * pre-filter where available (SPEC §4.1). If pg_stats reports a value comfortably below the
   * threshold we can skip the exact scan. Near the boundary or on non-PostgreSQL databases we fall
   * through to the exact {@code COUNT(DISTINCT)}.
   *
   * <p>pg_stats encodes: positive values = estimated distinct count; negative values = fraction of
   * rows (e.g. -1.0 = all unique). A negative value or a value near/above the threshold triggers
   * the exact count.
   */
  private static long countDistinctWithPgStatsPreFilter(
      SchemaConnection conn, String tableName, String columnName, int threshold)
      throws SQLException {

    // Try pg_stats first (PostgreSQL only; silently falls through on other databases). The
    // savepoint is because a failed query would otherwise end the run's source snapshot.
    Savepoint beforeLookup = conn.shared() ? conn.connection().setSavepoint() : null;
    try (PreparedStatement stmt =
        conn.prepareStatement(
            "SELECT n_distinct FROM pg_stats"
                + " WHERE schemaname = ? AND tablename = ? AND attname = ?")) {
      stmt.setString(1, conn.schema());
      stmt.setString(2, tableName);
      stmt.setString(3, columnName);
      try (ResultSet rs = stmt.executeQuery()) {
        if (rs.next()) {
          float nDistinct = rs.getFloat(1);
          if (!rs.wasNull() && nDistinct >= 0 && nDistinct < threshold / PG_STATS_MARGIN) {
            // Comfortably below threshold - pg_stats says it's low-cardinality.
            return (long) nDistinct;
          }
          // Otherwise: null, near/above threshold, or negative (fraction-of-rows, likely
          // high) - fall through to the exact count.
        }
      }
    } catch (SQLException e) {
      // Not PostgreSQL, or pg_stats not accessible - pg_stats is only an optimisation, never the
      // privacy gate (SPEC §4.1), so fall through to the exact count. Surface at DEBUG only.
      if (beforeLookup != null) {
        conn.connection().rollback(beforeLookup);
      }
      LOG.log(
          System.Logger.Level.DEBUG,
          "pg_stats pre-filter unavailable for {0}.{1} (SQLState {2}); using exact COUNT(DISTINCT)",
          tableName,
          columnName,
          e.getSQLState());
    }

    // Exact count.
    try (Statement stmt = conn.createStatement();
        ResultSet rs =
            stmt.executeQuery(
                "SELECT COUNT(DISTINCT "
                    + SqlIdentifiers.quote(columnName)
                    + ") FROM "
                    + conn.table(tableName))) {
      rs.next();
      return rs.getLong(1);
    }
  }
}
