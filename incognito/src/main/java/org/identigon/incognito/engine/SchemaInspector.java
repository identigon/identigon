package org.identigon.incognito.engine;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.identigon.incognito.api.IncognitoException;

/**
 * Inspects JDBC metadata to discover physical tables, primary keys, foreign keys, unique candidate
 * keys, and data types.
 */
public class SchemaInspector {

  /** Creates a schema inspector. */
  public SchemaInspector() {}

  /**
   * Physical-table metadata discovered from JDBC {@code DatabaseMetaData}.
   *
   * @param tableName the table name
   * @param primaryKeyColumns the primary-key columns, in key order (empty if none)
   * @param foreignKeys per-column {@code fkColumn -> parentTable} (kept for
   *     ordering/linkage/integrity)
   * @param uniqueCandidateKeys columns backing a unique index that is not the primary key
   * @param columns all columns, in ordinal order
   * @param generatedColumns computed ({@code IS_GENERATEDCOLUMN}) columns, excluded from INSERT
   * @param identityColumns identity ({@code IS_AUTOINCREMENT}) columns, inserted with OVERRIDING
   *     SYSTEM VALUE
   * @param columnTypes {@code column -> java.sql.Types} code, for the opaque-type audit (SPEC §7.2)
   * @param foreignKeyConstraints grouped, composite-aware FK constraints (SPEC §5.2)
   */
  public record TableMetadata(
      String tableName,
      List<String> primaryKeyColumns,
      Map<String, String>
          foreignKeys, // fkColumn -> parentTable (per-column; kept for ordering/linkage/integrity)
      List<String> uniqueCandidateKeys,
      List<String> columns,
      List<String> generatedColumns,
      List<String> identityColumns, // IS_AUTOINCREMENT=YES - inserted with OVERRIDING SYSTEM VALUE
      Map<String, Integer>
          columnTypes, // column -> java.sql.Types code (for the opaque-type audit, SPEC §7.2)
      List<ForeignKeyConstraint> foreignKeyConstraints // grouped FKs (composite-aware, SPEC §5.2)
      ) {}

  /**
   * One foreign-key constraint, composite-aware: {@code childColumns[i]} references {@code
   * parentColumns[i]} in {@code parentTable}, both ordered by {@code KEY_SEQ}. A single-column FK
   * has one entry in each list.
   *
   * @param parentTable the referenced table
   * @param childColumns this table's FK columns, ordered by {@code KEY_SEQ}
   * @param parentColumns the referenced columns, in the same order
   */
  public record ForeignKeyConstraint(
      String parentTable, List<String> childColumns, List<String> parentColumns) {
    /**
     * Reports whether this FK spans more than one column.
     *
     * @return {@code true} if the FK is composite
     */
    public boolean isComposite() {
      return childColumns.size() > 1;
    }
  }

  /**
   * Inspects the target database schema via JDBC DatabaseMetaData. Filters out VIEW and
   * MATERIALIZED VIEW objects, keeping physical TABLE objects only.
   *
   * @param dataSource DataSource connection.
   * @return List of discovered physical table metadata objects.
   * @throws IncognitoException.SchemaException if JDBC inspection fails.
   */
  public List<TableMetadata> inspect(DataSource dataSource)
      throws IncognitoException.SchemaException {
    List<TableMetadata> tables = new java.util.ArrayList<>();
    try (Connection connection = dataSource.getConnection()) {
      java.sql.DatabaseMetaData meta = connection.getMetaData();
      String catalog = connection.getCatalog();
      String schema = connection.getSchema();

      try (java.sql.ResultSet tablesRs =
          meta.getTables(catalog, schema, "%", new String[] {"TABLE"})) {
        while (tablesRs.next()) {
          String tableName = tablesRs.getString("TABLE_NAME");

          List<String> columns = new java.util.ArrayList<>();
          List<String> generatedColumns = new java.util.ArrayList<>();
          List<String> identityColumns = new java.util.ArrayList<>();
          List<String> primaryKeyColumns = new java.util.ArrayList<>();
          // LinkedHashMap: deterministic FK iteration order (getImportedKeys order) is
          // required for reproducible mode (SPEC §5.2) - coherent-jitter parent selection
          // and root-ancestor walking must not depend on hash-bucket ordering.
          Map<String, String> foreignKeys = new java.util.LinkedHashMap<>();
          List<String> uniqueCandidateKeys = new java.util.ArrayList<>();
          Map<String, Integer> columnTypes = new java.util.LinkedHashMap<>();

          try (java.sql.ResultSet pksRs = meta.getPrimaryKeys(catalog, schema, tableName)) {
            Map<Short, String> pkMap = new java.util.TreeMap<>();
            while (pksRs.next()) {
              pkMap.put(pksRs.getShort("KEY_SEQ"), pksRs.getString("COLUMN_NAME"));
            }
            primaryKeyColumns.addAll(pkMap.values());
          }

          try (java.sql.ResultSet colsRs = meta.getColumns(catalog, schema, tableName, "%")) {
            while (colsRs.next()) {
              // getColumns takes a pattern, in which the "_" of "user_role" matches any character.
              if (!tableName.equals(colsRs.getString("TABLE_NAME"))) {
                continue;
              }
              String colName = colsRs.getString("COLUMN_NAME");
              columns.add(colName);
              columnTypes.put(colName, colsRs.getInt("DATA_TYPE"));

              String isAutoIncrement = colsRs.getString("IS_AUTOINCREMENT");
              String isGeneratedColumn = colsRs.getString("IS_GENERATEDCOLUMN");

              boolean isAutoInc = "YES".equalsIgnoreCase(isAutoIncrement);
              boolean isGenerated = "YES".equalsIgnoreCase(isGeneratedColumn);

              if (isAutoInc) {
                identityColumns.add(colName);
              }
              if (isGenerated && !isAutoInc) {
                generatedColumns.add(colName);
              }
            }
          }

          // Group FK columns by constraint name (ordered by KEY_SEQ) so composite FKs are
          // reconstructed as one constraint (SPEC §5.2), while keeping the per-column map.
          Map<String, java.util.List<Object[]>> fkGroups = new java.util.LinkedHashMap<>();
          try (java.sql.ResultSet fksRs = meta.getImportedKeys(catalog, schema, tableName)) {
            while (fksRs.next()) {
              String fkColumnName = fksRs.getString("FKCOLUMN_NAME");
              String pkTableName = fksRs.getString("PKTABLE_NAME");
              String pkColumnName = fksRs.getString("PKCOLUMN_NAME");
              short keySeq = fksRs.getShort("KEY_SEQ");
              String fkName = fksRs.getString("FK_NAME");
              foreignKeys.put(fkColumnName, pkTableName);
              String groupKey =
                  (fkName != null && !fkName.isEmpty())
                      ? fkName
                      : (pkTableName + "\0" + fkColumnName);
              fkGroups
                  .computeIfAbsent(groupKey, k -> new java.util.ArrayList<>())
                  .add(new Object[] {keySeq, fkColumnName, pkTableName, pkColumnName});
            }
          }
          List<ForeignKeyConstraint> foreignKeyConstraints = new java.util.ArrayList<>();
          for (java.util.List<Object[]> grp : fkGroups.values()) {
            grp.sort(java.util.Comparator.comparingInt(a -> (Short) a[0]));
            String parentTable = (String) grp.get(0)[2];
            List<String> childCols = grp.stream().map(a -> (String) a[1]).toList();
            List<String> parentCols = grp.stream().map(a -> (String) a[3]).toList();
            foreignKeyConstraints.add(new ForeignKeyConstraint(parentTable, childCols, parentCols));
          }

          // Group by INDEX_NAME first: a column is only a genuine independently-unique
          // candidate key if it is the SOLE column of a single-column unique index. A
          // column that merely participates in a multi-column composite unique index
          // (e.g. UNIQUE(tenant_id, email)) is not independently unique and must not be
          // recorded as if it were.
          Map<String, List<String>> uniqueIndexColumns = new java.util.LinkedHashMap<>();
          try (java.sql.ResultSet idxRs =
              meta.getIndexInfo(catalog, schema, tableName, true, false)) {
            while (idxRs.next()) {
              String indexName = idxRs.getString("INDEX_NAME");
              String colName = idxRs.getString("COLUMN_NAME");
              if (indexName == null || colName == null) {
                continue;
              }
              uniqueIndexColumns
                  .computeIfAbsent(indexName, k -> new java.util.ArrayList<>())
                  .add(colName);
            }
          }
          for (List<String> indexCols : uniqueIndexColumns.values()) {
            if (indexCols.size() != 1) {
              continue;
            } // composite - not independently unique
            String colName = indexCols.get(0);
            if (!primaryKeyColumns.contains(colName) && !uniqueCandidateKeys.contains(colName)) {
              uniqueCandidateKeys.add(colName);
            }
          }

          tables.add(
              new TableMetadata(
                  tableName,
                  primaryKeyColumns,
                  foreignKeys,
                  uniqueCandidateKeys,
                  columns,
                  generatedColumns,
                  identityColumns,
                  columnTypes,
                  foreignKeyConstraints));
        }
      }
    } catch (java.sql.SQLException e) {
      throw new IncognitoException.SchemaException("Failed to inspect schema", e);
    }
    return tables;
  }
}
