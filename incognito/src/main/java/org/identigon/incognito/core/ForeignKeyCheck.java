package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.SqlIdentifiers;

/** Checks that no foreign key in the target points to a missing row. */
final class ForeignKeyCheck implements VerificationCheck {

  @Override
  public void check(
      PipelineContext context,
      List<String> tables,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      VerificationFindings findings) {
    try (SchemaConnection target = SchemaConnection.target(context)) {
      for (String tableName : tables) {
        SchemaInspector.TableMetadata meta = metadataByName.get(tableName);
        if (meta == null) {
          continue;
        }
        // Check each FK constraint as a whole tuple - so a composite FK is verified across all
        // its columns, not one column at a time (SPEC §5.2).
        for (SchemaInspector.ForeignKeyConstraint fk : meta.foreignKeyConstraints()) {
          if (metadataByName.get(fk.parentTable()) != null) {
            verifyForeignKey(target, tableName, target.schema(), fk.parentTable(), fk, findings);
          }
        }
        // A real key kept in a foreign key to another schema (SPEC §7.2) is only right if the
        // target already has that row.
        if (context.policy().table(tableName).isPresent()) {
          for (SchemaInspector.ForeignKeyToOtherSchema fk : meta.foreignKeysToOtherSchemas()) {
            verifyForeignKey(
                target,
                tableName,
                fk.parentSchema(),
                fk.parentSchema() + "." + fk.constraint().parentTable(),
                fk.constraint(),
                findings);
          }
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Verification failed", e);
    }
  }

  /** Records a failure if any child row's complete foreign key matches no row of the parent. */
  private static void verifyForeignKey(
      SchemaConnection conn,
      String tableName,
      String parentSchema,
      String parentLabel,
      SchemaInspector.ForeignKeyConstraint fk,
      VerificationFindings findings)
      throws SQLException {
    StringBuilder join = new StringBuilder(32);
    StringBuilder notNull = new StringBuilder(32);
    for (int i = 0; i < fk.childColumns().size(); i++) {
      if (i > 0) {
        join.append(" AND ");
        notNull.append(" AND ");
      }
      join.append("p.")
          .append(SqlIdentifiers.quote(fk.parentColumns().get(i)))
          .append(" = c.")
          .append(SqlIdentifiers.quote(fk.childColumns().get(i)));
      notNull
          .append("c.")
          .append(SqlIdentifiers.quote(fk.childColumns().get(i)))
          .append(" IS NOT NULL");
    }

    String checkSql =
        "SELECT COUNT(*) FROM "
            + conn.table(tableName)
            + " c "
            + "WHERE ("
            + notNull
            + ") "
            + "AND NOT EXISTS (SELECT 1 FROM "
            + SqlIdentifiers.quote(parentSchema, fk.parentTable())
            + " p WHERE "
            + join
            + ")";

    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(checkSql)) {
      if (rs.next() && rs.getLong(1) > 0) {
        findings.fail(
            tableName,
            "Dangling FK: "
                + tableName
                + "."
                + fk.childColumns()
                + " has "
                + rs.getLong(1)
                + " orphaned references to "
                + parentLabel);
      }
    }
  }
}
