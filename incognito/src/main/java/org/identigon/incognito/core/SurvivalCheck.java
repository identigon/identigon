package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.identigon.incognito.api.AnonymisationReport.SurvivalFinding;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.SqlIdentifiers;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Looks for real source values of {@code DIRECT_ID} columns in the target (SPEC §4.3). It skips the
 * strategies that {@link FictionalityCheck} covers, which have a stronger check there.
 */
final class SurvivalCheck implements VerificationCheck {

  /**
   * Fraction of a DIRECT_ID column's sampled distinct values that must survive into the target
   * before survival counts as a hard failure rather than a warning. Shape-preserving fabrication of
   * low-entropy values can collide with a real value purely by chance; a genuine leak (e.g. an
   * accidental passthrough) survives ~all values, so a high ratio distinguishes the two.
   */
  private static final double SURVIVAL_FAILURE_RATIO = 0.20;

  /**
   * Minimum survivor count before the {@link #SURVIVAL_FAILURE_RATIO} ratio can trigger a hard
   * failure. Below this, a single coincidental collision on a small/low-cardinality sample (e.g. 1
   * of 4 distinct values, 25%) would otherwise breach the ratio on its own - contradicting the
   * "never fails a healthy run over a low-cardinality identifier" guarantee documented on {@link
   * #verifySurvival}.
   */
  private static final long SURVIVAL_FAILURE_MIN_SURVIVORS = 2;

  @Override
  public void check(
      PipelineContext context,
      List<String> tables,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      VerificationFindings findings) {
    try (SchemaConnection source = SchemaConnection.source(context);
        SchemaConnection target = SchemaConnection.target(context)) {
      for (String tableName : tables) {
        TablePolicy tablePolicy = context.policy().table(tableName).orElse(null);
        if (tablePolicy == null) {
          continue;
        }
        for (ColumnPolicy colPolicy : tablePolicy.columns().values()) {
          if (colPolicy.role() == ColumnRole.DIRECT_ID
              && !FictionalityCheck.covers(colPolicy.directIdStrategy())) {
            verifySurvival(source, target, tableName, colPolicy.columnName(), findings);
          }
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Source-value survival check failed", e);
    }
  }

  /**
   * Verifies that real source values for a DIRECT_ID column did not survive into the target.
   * Compares the fraction of sampled distinct source values that reappear in the target: a genuine
   * fabrication failure (e.g. an accidental passthrough) resurfaces ~all values and is a hard
   * failure, whereas a handful of coincidental shape-preserving collisions on low-entropy values is
   * only a warning - so this net never fails a healthy run over a low-cardinality identifier.
   */
  private static void verifySurvival(
      SchemaConnection sourceConn,
      SchemaConnection targetConn,
      String tableName,
      String columnName,
      VerificationFindings findings)
      throws SQLException {
    // Collect non-null distinct source values (bounded to a reasonable sample for large tables).
    List<String> sourceValues = new ArrayList<>();
    try (Statement stmt = sourceConn.createStatement();
        ResultSet rs =
            stmt.executeQuery(
                "SELECT DISTINCT "
                    + SqlIdentifiers.quote(columnName)
                    + " FROM "
                    + sourceConn.table(tableName)
                    + " WHERE "
                    + SqlIdentifiers.quote(columnName)
                    + " IS NOT NULL LIMIT 1000")) {
      while (rs.next()) {
        sourceValues.add(rs.getString(1));
      }
    }
    if (sourceValues.isEmpty()) {
      return;
    }

    // How many of those DISTINCT source values reappear in the target?
    // String literals are safe here: the values come from our own source DB, quotes escaped.
    StringBuilder inClause = new StringBuilder();
    for (int i = 0; i < sourceValues.size(); i++) {
      if (i > 0) {
        inClause.append(',');
      }
      inClause.append('\'').append(sourceValues.get(i).replace("'", "''")).append('\'');
    }
    String checkSql =
        "SELECT COUNT(DISTINCT "
            + SqlIdentifiers.quote(columnName)
            + ") FROM "
            + targetConn.table(tableName)
            + " WHERE "
            + SqlIdentifiers.quote(columnName)
            + " IN ("
            + inClause
            + ")";
    try (Statement stmt = targetConn.createStatement();
        ResultSet rs = stmt.executeQuery(checkSql)) {
      if (rs.next()) {
        long survived = rs.getLong(1);
        if (survived == 0) {
          return;
        }
        double ratio = (double) survived / sourceValues.size();
        boolean hardFailure =
            ratio >= SURVIVAL_FAILURE_RATIO && survived >= SURVIVAL_FAILURE_MIN_SURVIVORS;
        findings
            .survival()
            .add(
                new SurvivalFinding(
                    tableName, columnName, sourceValues.size(), survived, hardFailure));
        if (hardFailure) {
          findings.fail(
              tableName,
              "Source-value survival: "
                  + tableName
                  + "."
                  + columnName
                  + " has "
                  + survived
                  + " of "
                  + sourceValues.size()
                  + " sampled distinct source values surviving in the target ("
                  + String.format(Locale.ROOT, "%.0f%%", ratio * 100)
                  + ") - fabrication may not have been applied");
        } else {
          findings
              .warnings()
              .add(
                  "Source-value survival (likely coincidental): "
                      + tableName
                      + "."
                      + columnName
                      + " has "
                      + survived
                      + " of "
                      + sourceValues.size()
                      + " sampled distinct source values matching in the target - below the "
                      + String.format(Locale.ROOT, "%.0f%%", SURVIVAL_FAILURE_RATIO * 100)
                      + " failure threshold");
        }
      }
    }
  }
}
