package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;

/** Checks, before anything is written, that the target has the tables the run will load. */
final class TargetTablesCheck {

  private TargetTablesCheck() {}

  /** Fails before anything is written if the policy names a schema the target does not have. */
  static void requireTargetSchema(PipelineContext context) {
    String schema = context.policy().schema();
    if (schema == null) {
      return;
    }
    try (Connection conn = context.target().getConnection()) {
      SchemaInspector.requireSchema(conn, schema, "target");
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Failed to list the target's schemas", e);
    }
  }

  /**
   * Fails before anything is written if a table to be loaded has different columns in the target,
   * or lacks one of the source's foreign keys there (SPEC §7.2). A column only the target has would
   * otherwise be left empty without a message, and a foreign key lost when an earlier run was
   * killed would stay lost.
   */
  static void requireMatchingTables(
      PipelineContext context, List<SchemaInspector.TableMetadata> sourceTables) {
    Map<String, SchemaInspector.TableMetadata> targetTables =
        new SchemaInspector()
            .discover(context.target(), context.policy().schema()).tables().stream()
                .collect(Collectors.toMap(SchemaInspector.TableMetadata::tableName, m -> m));
    List<String> differences = new ArrayList<>();
    for (SchemaInspector.TableMetadata source : sourceTables) {
      String tableName = source.tableName();
      if (context.policy().table(tableName).isEmpty()) {
        continue; // not loaded by this run
      }
      SchemaInspector.TableMetadata target = targetTables.get(tableName);
      if (target == null) {
        differences.add("the target has no table '" + tableName + "'");
        continue;
      }
      for (String column : source.columns()) {
        if (source.generatedColumns().contains(column)) {
          continue; // not written
        }
        if (!target.columns().contains(column)) {
          differences.add("the target has no column '" + column + "' in table '" + tableName + "'");
        } else if (target.generatedColumns().contains(column)) {
          differences.add(
              "column '"
                  + column
                  + "' in table '"
                  + tableName
                  + "' is generated in the target only");
        }
      }
      for (String column : target.columns()) {
        if (!source.columns().contains(column)) {
          differences.add(
              "only the target has column '" + column + "' in table '" + tableName + "'");
        }
      }
      List<String> targetForeignKeys = describeForeignKeys(target);
      for (String foreignKey : describeForeignKeys(source)) {
        if (!targetForeignKeys.contains(foreignKey)) {
          differences.add(
              "the target has no foreign key from " + foreignKey + " in table '" + tableName + "'");
        }
      }
    }
    if (!differences.isEmpty()) {
      throw new IncognitoException.ConfigException(
          "Fail-closed: the target's tables differ from the source's:\n  - "
              + String.join("\n  - ", differences)
              + "\nBring both databases to the same schema version, then run again.");
    }
  }

  /**
   * Describes each foreign key as its columns and the columns they refer to. The constraint's name
   * and the order its columns were declared in are left out, because neither changes what it does.
   */
  private static List<String> describeForeignKeys(SchemaInspector.TableMetadata table) {
    List<String> described = new ArrayList<>();
    for (SchemaInspector.ForeignKeyConstraint fk : table.foreignKeyConstraints()) {
      described.add(describeForeignKey(fk.parentTable(), fk));
    }
    for (SchemaInspector.ForeignKeyToOtherSchema fk : table.foreignKeysToOtherSchemas()) {
      described.add(
          describeForeignKey(
              fk.parentSchema() + "." + fk.constraint().parentTable(), fk.constraint()));
    }
    return described;
  }

  private static String describeForeignKey(
      String parentTable, SchemaInspector.ForeignKeyConstraint fk) {
    Map<String, String> parentByChild = new TreeMap<>();
    for (int i = 0; i < fk.childColumns().size(); i++) {
      parentByChild.put(fk.childColumns().get(i), fk.parentColumns().get(i));
    }
    return parentByChild.keySet() + " to '" + parentTable + "' " + parentByChild.values();
  }
}
