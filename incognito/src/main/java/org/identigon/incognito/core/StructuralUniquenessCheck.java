package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.identigon.incognito.api.AnonymisationReport.StructuralUniquenessFinding;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.StructuralUniquenessMode;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.SqlIdentifiers;

/**
 * Finds parent rows that their number of child rows singles out, for each foreign key (SPEC §2.4).
 * Row counts and the FK graph are preserved 1:1, so such a row can be recognised from structure
 * alone, even though every field on it was fabricated. This is evidence only: it is off by default
 * and never fails the run.
 */
final class StructuralUniquenessCheck implements VerificationCheck {

  @Override
  public void check(
      PipelineContext context,
      List<String> tables,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      VerificationFindings findings) {
    if (context.policy().structuralUniqueness() != StructuralUniquenessMode.REPORT) {
      return;
    }
    int rarenessK = context.policy().structuralRarenessK();
    try (SchemaConnection source = SchemaConnection.source(context)) {
      for (String parentTable : tables) {
        SchemaInspector.TableMetadata parentMeta = metadataByName.get(parentTable);
        if (context.policy().table(parentTable).isEmpty()
            || parentMeta == null
            || parentMeta.primaryKeyColumns().isEmpty()) {
          continue;
        }
        for (String childTable : tables) {
          SchemaInspector.TableMetadata childMeta = metadataByName.get(childTable);
          if (childMeta == null) {
            continue;
          }
          for (SchemaInspector.ForeignKeyConstraint fk : childMeta.foreignKeyConstraints()) {
            if (fk.parentTable().equals(parentTable)) {
              StructuralUniquenessFinding finding =
                  computeStructuralFinding(source, parentTable, childTable, fk, rarenessK);
              if (finding != null) {
                findings.structural().add(finding);
              }
            }
          }
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException(
          "Structural-uniqueness analysis failed querying source database", e);
    }
  }

  /**
   * Computes the relational fingerprint for a single FK edge (SPEC §2.4) on the source database:
   * the distribution of referencing-child-row counts per parent row. Fabrication preserves row
   * counts and the FK graph exactly, so the source distribution is also the target's residual risk
   * - no second scan of the target is needed. Returns {@code null} if no parent row on this edge is
   * singled out (unique fingerprint) or rare, so callers only ever see edges worth reporting.
   */
  private static StructuralUniquenessFinding computeStructuralFinding(
      SchemaConnection sourceConn,
      String parentTable,
      String childTable,
      SchemaInspector.ForeignKeyConstraint fk,
      int rarenessK)
      throws SQLException {

    String cols =
        fk.childColumns().stream().map(SqlIdentifiers::quote).collect(Collectors.joining(", "));
    String notNull =
        fk.childColumns().stream()
            .map(c -> SqlIdentifiers.quote(c) + " IS NOT NULL")
            .collect(Collectors.joining(" AND "));

    String sql =
        "SELECT c, COUNT(*) AS parents FROM ("
            + "SELECT COUNT(*) AS c FROM "
            + sourceConn.table(childTable)
            + " WHERE "
            + notNull
            + " GROUP BY "
            + cols
            + ") parent_counts GROUP BY c";

    long distinctParents = 0;
    long maxChildCount = 0;
    long uniqueFingerprintCount = 0;
    long rareFingerprintCount = 0;

    try (Statement stmt = sourceConn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        long c = rs.getLong(1);
        long parentsWithThisCount = rs.getLong(2);
        distinctParents += parentsWithThisCount;
        maxChildCount = Math.max(maxChildCount, c);
        if (parentsWithThisCount == 1) {
          uniqueFingerprintCount += 1;
        }
        if (parentsWithThisCount < rarenessK) {
          rareFingerprintCount += parentsWithThisCount;
        }
      }
    }

    if (uniqueFingerprintCount == 0 && rareFingerprintCount == 0) {
      return null;
    }

    return new StructuralUniquenessFinding(
        parentTable,
        childTable,
        List.copyOf(fk.childColumns()),
        distinctParents,
        maxChildCount,
        uniqueFingerprintCount,
        rareFingerprintCount,
        rarenessK);
  }
}
