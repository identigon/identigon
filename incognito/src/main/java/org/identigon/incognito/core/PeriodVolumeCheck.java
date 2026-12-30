package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.SqlIdentifiers;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Compares the number of rows per month or year in the source and the target, for each {@code
 * QUASI_ID} date column that is moved by a jitter strategy (SPEC §4.2, Appendix D). Drift is a
 * warning.
 *
 * <ul>
 *   <li>{@code JITTER_WITHIN_MONTH}: monthly counts must match exactly.
 *   <li>{@code JITTER_WITHIN_YEAR}: yearly counts must match exactly.
 *   <li>{@code JITTER_DAYS}: yearly counts must match within the tolerance. Such a shift routinely
 *       crosses the end of a month, so monthly counts would raise spurious warnings.
 *   <li>{@code SYNTHESISE}: not checked, because it does not preserve the distribution.
 * </ul>
 */
final class PeriodVolumeCheck implements VerificationCheck {

  /** Per-period volume tolerance: ±2% of the source bucket count, minimum ±1 row (Appendix D). */
  private static final double VOLUME_TOLERANCE_FRACTION = 0.02;

  private static final long VOLUME_TOLERANCE_MIN_ROWS = 1;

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
          QuasiIdStrategy strategy = colPolicy.quasiIdStrategy();
          if (colPolicy.role() == ColumnRole.QUASI_ID
              && strategy != null
              && strategy != QuasiIdStrategy.SYNTHESISE) {
            compareVolumes(
                source, target, tableName, colPolicy.columnName(), strategy, findings.warnings());
          }
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Per-period volume verification failed", e);
    }
  }

  private static void compareVolumes(
      SchemaConnection source,
      SchemaConnection target,
      String tableName,
      String columnName,
      QuasiIdStrategy strategy,
      List<String> warnings)
      throws SQLException {
    String period = strategy == QuasiIdStrategy.JITTER_WITHIN_MONTH ? "month" : "year";
    String truncExpr = "date_trunc('" + period + "', " + SqlIdentifiers.quote(columnName) + ")";
    Map<String, Long> sourceBuckets = queryBucketCounts(source, tableName, truncExpr);
    Map<String, Long> targetBuckets = queryBucketCounts(target, tableName, truncExpr);

    sourceBuckets.forEach((bucket, sourceCount) -> {
      long targetCount = targetBuckets.getOrDefault(bucket, 0L);
      long tolerance = strategy == QuasiIdStrategy.JITTER_DAYS ? tolerance(sourceCount) : 0;
      if (Math.abs(targetCount - sourceCount) > tolerance) {
        warnings.add(
            "Volume drift: "
                + tableName
                + "."
                + columnName
                + " period "
                + bucket
                + ": source="
                + sourceCount
                + " target="
                + targetCount
                + (tolerance == 0
                    ? " (expected exact match for " + strategy + ")"
                    : " (tolerance ±" + tolerance + ")"));
      }
    });
  }

  private static long tolerance(long sourceCount) {
    return Math.max(
        VOLUME_TOLERANCE_MIN_ROWS, (long) Math.ceil(sourceCount * VOLUME_TOLERANCE_FRACTION));
  }

  /**
   * Queries per-period bucket counts for a date column, returning a map of period-label ->
   * row-count.
   */
  private static Map<String, Long> queryBucketCounts(
      SchemaConnection conn, String tableName, String truncExpr) throws SQLException {
    Map<String, Long> buckets = new LinkedHashMap<>();
    // A subquery, so that a source column that is itself named "period" cannot win over the label.
    String sql =
        "SELECT period, COUNT(*) AS cnt FROM (SELECT "
            + truncExpr
            + " AS period FROM "
            + conn.table(tableName)
            + " WHERE "
            + truncExpr
            + " IS NOT NULL) periods GROUP BY period ORDER BY period";
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        buckets.put(rs.getString(1), rs.getLong(2));
      }
    }
    return buckets;
  }
}
