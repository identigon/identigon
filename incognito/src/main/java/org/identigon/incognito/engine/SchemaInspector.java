package org.identigon.incognito.engine;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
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
   * @param foreignKeysToOtherSchemas FK constraints whose parent table is in another schema. They
   *     appear only here, never in {@code foreignKeys} or {@code foreignKeyConstraints}, so a
   *     parent cannot be mistaken for a table of the same name in this schema
   * @param notNullColumns columns that do not accept nulls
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
      List<ForeignKeyConstraint> foreignKeyConstraints, // grouped FKs (composite-aware, SPEC §5.2)
      List<ForeignKeyToOtherSchema> foreignKeysToOtherSchemas,
      List<String> notNullColumns) {

    /**
     * Describes a table whose columns are not known to refuse nulls.
     *
     * @param tableName the table name
     * @param primaryKeyColumns the primary-key columns, in key order
     * @param foreignKeys per-column {@code fkColumn -> parentTable}
     * @param uniqueCandidateKeys columns backing a unique index that is not the primary key
     * @param columns all columns, in ordinal order
     * @param generatedColumns computed columns
     * @param identityColumns identity columns
     * @param columnTypes {@code column -> java.sql.Types} code
     * @param foreignKeyConstraints grouped, composite-aware FK constraints
     * @param foreignKeysToOtherSchemas FK constraints whose parent table is in another schema
     */
    public TableMetadata(
        String tableName,
        List<String> primaryKeyColumns,
        Map<String, String> foreignKeys,
        List<String> uniqueCandidateKeys,
        List<String> columns,
        List<String> generatedColumns,
        List<String> identityColumns,
        Map<String, Integer> columnTypes,
        List<ForeignKeyConstraint> foreignKeyConstraints,
        List<ForeignKeyToOtherSchema> foreignKeysToOtherSchemas) {
      this(
          tableName,
          primaryKeyColumns,
          foreignKeys,
          uniqueCandidateKeys,
          columns,
          generatedColumns,
          identityColumns,
          columnTypes,
          foreignKeyConstraints,
          foreignKeysToOtherSchemas,
          List.of());
    }

    /**
     * Describes a table with no foreign key into another schema, whose columns are not known to
     * refuse nulls.
     *
     * @param tableName the table name
     * @param primaryKeyColumns the primary-key columns, in key order
     * @param foreignKeys per-column {@code fkColumn -> parentTable}
     * @param uniqueCandidateKeys columns backing a unique index that is not the primary key
     * @param columns all columns, in ordinal order
     * @param generatedColumns computed columns
     * @param identityColumns identity columns
     * @param columnTypes {@code column -> java.sql.Types} code
     * @param foreignKeyConstraints grouped, composite-aware FK constraints
     */
    public TableMetadata(
        String tableName,
        List<String> primaryKeyColumns,
        Map<String, String> foreignKeys,
        List<String> uniqueCandidateKeys,
        List<String> columns,
        List<String> generatedColumns,
        List<String> identityColumns,
        Map<String, Integer> columnTypes,
        List<ForeignKeyConstraint> foreignKeyConstraints) {
      this(
          tableName,
          primaryKeyColumns,
          foreignKeys,
          uniqueCandidateKeys,
          columns,
          generatedColumns,
          identityColumns,
          columnTypes,
          foreignKeyConstraints,
          List.of());
    }

    /**
     * Finds the foreign key into another schema that a column belongs to.
     *
     * @param column the column name
     * @return the foreign key, or empty if the column is not part of one
     */
    public Optional<ForeignKeyToOtherSchema> foreignKeyToOtherSchema(String column) {
      return foreignKeysToOtherSchemas.stream()
          .filter(fk -> fk.constraint().childColumns().contains(column))
          .findFirst();
    }
  }

  /**
   * A foreign key whose parent table is in a schema that is not being cloned.
   *
   * @param parentSchema the parent table's schema
   * @param constraint the foreign key; its {@code parentTable} is a table in {@code parentSchema}
   */
  public record ForeignKeyToOtherSchema(String parentSchema, ForeignKeyConstraint constraint) {}

  /**
   * What one schema of a database holds, and which tables the database holds outside it.
   *
   * @param schema the schema inspected, or {@code null} on a database without schemas
   * @param tables the schema's physical tables
   * @param tablesInOtherSchemas the names of the physical tables in every other schema except the
   *     system ones, by schema
   */
  public record Discovery(
      String schema, List<TableMetadata> tables, Map<String, List<String>> tablesInOtherSchemas) {

    /**
     * Lists the tables outside the inspected schema, none of which can be cloned with it.
     *
     * @return for example {@code billing (invoice, payment), ref (country)}, or empty if there are
     *     none
     */
    public Optional<String> otherTables() {
      return tablesInOtherSchemas.isEmpty()
          ? Optional.empty()
          : Optional.of(
              tablesInOtherSchemas.entrySet().stream()
                  .map(e -> e.getKey() + " (" + String.join(", ", e.getValue()) + ")")
                  .collect(Collectors.joining(", ")));
    }
  }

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

  /** One column of a foreign key, as {@code getImportedKeys} reports it. */
  private record ImportedKeyColumn(
      short position,
      String childColumn,
      String parentSchema,
      String parentTable,
      String parentColumn) {}

  /**
   * Inspects the connection's current schema via JDBC DatabaseMetaData. Filters out VIEW and
   * MATERIALIZED VIEW objects, keeping physical TABLE objects only.
   *
   * @param dataSource DataSource connection.
   * @return List of discovered physical table metadata objects.
   * @throws IncognitoException.SchemaException if JDBC inspection fails.
   */
  public List<TableMetadata> inspect(DataSource dataSource)
      throws IncognitoException.SchemaException {
    return discover(dataSource, null).tables();
  }

  /**
   * Fails unless the database has a schema of exactly this name.
   *
   * @param connection a connection to the database
   * @param schema the schema name, as the catalog reports it
   * @param database which database this is, for the message: {@code source} or {@code target}
   * @throws SQLException if the schemas cannot be listed
   * @throws IncognitoException.SchemaException if there is no such schema
   */
  public static void requireSchema(Connection connection, String schema, String database)
      throws SQLException {
    List<String> existing = new ArrayList<>();
    try (ResultSet rs = connection.getMetaData().getSchemas()) {
      while (rs.next()) {
        existing.add(rs.getString("TABLE_SCHEM"));
      }
    }
    if (!existing.contains(schema)) {
      throw new IncognitoException.SchemaException(
          "There is no schema '"
              + schema
              + "' in the "
              + database
              + " database. It has: "
              + existing.stream().filter(s -> !isSystemSchema(s)).collect(Collectors.joining(", "))
              + ". Upper and lower case must match.");
    }
  }

  private static boolean isSystemSchema(String schema) {
    String name = schema.toLowerCase(Locale.ROOT);
    return "information_schema".equals(name) || name.startsWith("pg_");
  }

  /**
   * Inspects one schema, as {@link #inspect} does, and lists the tables every other schema holds.
   *
   * @param dataSource the database to inspect
   * @param requestedSchema the schema to inspect, spelt as the catalog reports it, or {@code null}
   *     for the connection's current schema
   * @return the schema's tables, and the names of the tables outside it
   * @throws IncognitoException.SchemaException if JDBC inspection fails, or there is no such schema
   */
  public Discovery discover(DataSource dataSource, String requestedSchema)
      throws IncognitoException.SchemaException {
    try (Connection connection = dataSource.getConnection()) {
      return discover(connection, requestedSchema);
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Failed to inspect schema", e);
    }
  }

  /**
   * Inspects one schema on an open connection, within its current transaction if it has one, and
   * leaves the connection open.
   *
   * @param connection the connection to inspect through
   * @param requestedSchema the schema to inspect, spelt as the catalog reports it, or {@code null}
   *     for the connection's current schema
   * @return the schema's tables, and the names of the tables outside it
   * @throws IncognitoException.SchemaException if JDBC inspection fails, or there is no such schema
   */
  public Discovery discover(Connection connection, String requestedSchema)
      throws IncognitoException.SchemaException {
    List<TableMetadata> tables = new ArrayList<>();
    Map<String, List<String>> tablesInOtherSchemas = new TreeMap<>();
    String schema;
    try {
      DatabaseMetaData meta = connection.getMetaData();
      String catalog = connection.getCatalog();
      if (requestedSchema != null) {
        requireSchema(connection, requestedSchema, "source");
      }
      schema = requestedSchema != null ? requestedSchema : connection.getSchema();

      try (ResultSet tablesRs = meta.getTables(catalog, null, "%", new String[] {"TABLE"})) {
        while (tablesRs.next()) {
          String tableName = tablesRs.getString("TABLE_NAME");
          String tableSchema = tablesRs.getString("TABLE_SCHEM");
          if (!Objects.equals(schema, tableSchema)) {
            if (tableSchema != null && !isSystemSchema(tableSchema)) {
              tablesInOtherSchemas
                  .computeIfAbsent(tableSchema, k -> new ArrayList<>())
                  .add(tableName);
            }
            continue;
          }

          List<String> columns = new ArrayList<>();
          List<String> generatedColumns = new ArrayList<>();
          List<String> identityColumns = new ArrayList<>();
          List<String> primaryKeyColumns = new ArrayList<>();
          // LinkedHashMap: deterministic FK iteration order (getImportedKeys order) is
          // required for reproducible mode (SPEC §5.2) - coherent-jitter parent selection
          // and root-ancestor walking must not depend on hash-bucket ordering.
          Map<String, String> foreignKeys = new LinkedHashMap<>();
          List<String> uniqueCandidateKeys = new ArrayList<>();
          Map<String, Integer> columnTypes = new LinkedHashMap<>();
          List<String> notNullColumns = new ArrayList<>();

          try (ResultSet pksRs = meta.getPrimaryKeys(catalog, schema, tableName)) {
            Map<Short, String> pkMap = new TreeMap<>();
            while (pksRs.next()) {
              pkMap.put(pksRs.getShort("KEY_SEQ"), pksRs.getString("COLUMN_NAME"));
            }
            primaryKeyColumns.addAll(pkMap.values());
          }

          try (ResultSet colsRs = meta.getColumns(catalog, schema, tableName, "%")) {
            while (colsRs.next()) {
              // getColumns takes patterns, in which the "_" of "user_role" matches any character.
              if (!tableName.equals(colsRs.getString("TABLE_NAME"))
                  || !Objects.equals(schema, colsRs.getString("TABLE_SCHEM"))) {
                continue;
              }
              String colName = colsRs.getString("COLUMN_NAME");
              columns.add(colName);
              columnTypes.put(colName, colsRs.getInt("DATA_TYPE"));
              if (colsRs.getInt("NULLABLE") == DatabaseMetaData.columnNoNulls) {
                notNullColumns.add(colName);
              }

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
          Map<String, List<ImportedKeyColumn>> fkGroups = new LinkedHashMap<>();
          try (ResultSet fksRs = meta.getImportedKeys(catalog, schema, tableName)) {
            while (fksRs.next()) {
              String fkColumnName = fksRs.getString("FKCOLUMN_NAME");
              String pkTableName = fksRs.getString("PKTABLE_NAME");
              String pkColumnName = fksRs.getString("PKCOLUMN_NAME");
              short keySeq = fksRs.getShort("KEY_SEQ");
              String fkName = fksRs.getString("FK_NAME");
              String pkTableSchema = fksRs.getString("PKTABLE_SCHEM");
              if (Objects.equals(schema, pkTableSchema)) {
                foreignKeys.put(fkColumnName, pkTableName);
              }
              String groupKey =
                  (fkName != null && !fkName.isEmpty())
                      ? fkName
                      : (pkTableName + "\0" + fkColumnName);
              fkGroups
                  .computeIfAbsent(groupKey, k -> new ArrayList<>())
                  .add(
                      new ImportedKeyColumn(
                          keySeq, fkColumnName, pkTableSchema, pkTableName, pkColumnName));
            }
          }
          List<ForeignKeyConstraint> foreignKeyConstraints = new ArrayList<>();
          List<ForeignKeyToOtherSchema> foreignKeysToOtherSchemas = new ArrayList<>();
          for (List<ImportedKeyColumn> grp : fkGroups.values()) {
            grp.sort(Comparator.comparingInt(ImportedKeyColumn::position));
            String parentTable = grp.get(0).parentTable();
            List<String> childCols = grp.stream().map(ImportedKeyColumn::childColumn).toList();
            List<String> parentCols = grp.stream().map(ImportedKeyColumn::parentColumn).toList();
            ForeignKeyConstraint fk = new ForeignKeyConstraint(parentTable, childCols, parentCols);
            String parentSchema = grp.get(0).parentSchema();
            if (Objects.equals(schema, parentSchema)) {
              foreignKeyConstraints.add(fk);
            } else {
              foreignKeysToOtherSchemas.add(new ForeignKeyToOtherSchema(parentSchema, fk));
            }
          }

          // Group by INDEX_NAME first: a column is only a genuine independently-unique
          // candidate key if it is the SOLE column of a single-column unique index. A
          // column that merely participates in a multi-column composite unique index
          // (e.g. UNIQUE(tenant_id, email)) is not independently unique and must not be
          // recorded as if it were.
          Map<String, List<String>> uniqueIndexColumns = new LinkedHashMap<>();
          try (ResultSet idxRs = meta.getIndexInfo(catalog, schema, tableName, true, false)) {
            while (idxRs.next()) {
              String indexName = idxRs.getString("INDEX_NAME");
              String colName = idxRs.getString("COLUMN_NAME");
              if (indexName == null || colName == null) {
                continue;
              }
              uniqueIndexColumns.computeIfAbsent(indexName, k -> new ArrayList<>()).add(colName);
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
                  foreignKeyConstraints,
                  foreignKeysToOtherSchemas,
                  notNullColumns));
        }
      }
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Failed to inspect schema", e);
    }
    return new Discovery(schema, tables, tablesInOtherSchemas);
  }
}
