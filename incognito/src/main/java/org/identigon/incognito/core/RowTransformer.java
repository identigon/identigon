package org.identigon.incognito.core;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.identigon.alterego.AlterEgo;
import org.identigon.alterego.RecordScope;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.CompositeKey;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Transforms the rows of one table, one at a time, and records what later rows and tables need: the
 * new keys, the values that descendants inherit, and the foreign keys left for the second pass.
 */
final class RowTransformer {

  private final PipelineContext context;
  private final SchemaInspector.TableMetadata tableMeta;
  private final String tableName;
  private final List<String> columns;
  private final List<ColumnTransformer> transformers;

  /**
   * The table's primary key. A composite one is translated as one {@code CompositeKey ->
   * CompositeKey} mapping for each row, never as an entry for each column (SPEC §5.2).
   */
  private final List<String> keyColumns;

  private final boolean keepKeys;
  private final boolean anyInheritance;

  /** The columns whose fabricated value a descendant will inherit (SPEC §6.1). */
  private final Set<String> columnsToPublish = new HashSet<>();

  private final List<BulkDatabaseLoadStage.DeferredUpdate> deferredUpdates;
  private final AtomicLong surrogateCounter = new AtomicLong(1);

  /**
   * Makes the transformer of each column, which fails for a setting that cannot work.
   *
   * @param context the run's context
   * @param tableMeta the table, as found in the source
   * @param tablePolicy the table's policy
   * @param metadataByName every table found in the source, by name
   * @param publishTargets what {@link InheritedAttributeTransformers#computePublishTargets} gives
   * @param cyclicTables the tables in a loop of foreign keys
   * @param deferredUpdates where to add the foreign keys that the second pass must set
   */
  RowTransformer(
      PipelineContext context,
      SchemaInspector.TableMetadata tableMeta,
      TablePolicy tablePolicy,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      Set<String> publishTargets,
      List<String> cyclicTables,
      List<BulkDatabaseLoadStage.DeferredUpdate> deferredUpdates) {
    this.context = context;
    this.tableMeta = tableMeta;
    this.tableName = tableMeta.tableName();
    this.columns =
        tableMeta.columns().stream()
            .filter(col -> !tableMeta.generatedColumns().contains(col))
            .toList();
    this.transformers =
        columns.stream()
            .map(col ->
                buildTransformer(
                    col, tablePolicy, tableMeta, context.alterEgo(), metadataByName, cyclicTables))
            .toList();
    this.keyColumns = tableMeta.primaryKeyColumns();
    this.keepKeys =
        !context.attributes().containsKey(TableTransformLoadStage.ATTR_REFERENCED_KEYS_ONLY)
            || isReferenced(tableName, context.policy(), metadataByName);
    this.anyInheritance = !publishTargets.isEmpty();
    for (String column : columns) {
      if (publishTargets.contains(tableName + " " + column)) {
        columnsToPublish.add(column);
      }
    }
    this.deferredUpdates = deferredUpdates;
  }

  /** The columns to read from the source and write to the target: all but the generated ones. */
  List<String> columns() {
    return columns;
  }

  /**
   * Transforms the current source row.
   *
   * @param row the row, read with {@link #columns}
   * @param types the types of those columns
   * @param newRow where to put the new values, in the order of {@link #columns}
   */
  void transform(SourceRow row, ResultSetMetaData types, Object[] newRow) throws SQLException {
    // The row's own source PK - a single value, or a CompositeKey for a composite PK. Everything
    // keys on this: PK translation, published attributes, FK linkage, cyclic deferred UPDATE.
    Object sourceKey = buildSourceKey(row);
    if (anyInheritance && sourceKey != null) {
      publishForeignKeys(row, sourceKey);
    }

    List<PendingUpdate> pending = new ArrayList<>();
    Object[] newKey = new Object[keyColumns.size()];

    // One RecordScope per source row, keyed on its own PK where there is one
    // (deterministic/reproducible-mode-safe, matching the coherent-jitter delta derivation in
    // QuasiIdTransformers) - an anonymous scope for the rare no-PK table. This is what lets
    // CITY/POSTCODE/PHONE cohere on the same UK region within a row (alterego SPEC §6.3); every
    // other strategy ignores it, so this changes nothing for columns outside that trio.
    AlterEgo alterEgo = context.alterEgo();
    RecordScope scope =
        sourceKey != null ? alterEgo.record(String.valueOf(sourceKey)) : alterEgo.record();
    RowContext rowContext = new RowContext(row, sourceKey, scope, surrogateCounter, context);
    try (scope) {
      for (int i = 0; i < columns.size(); i++) {
        int sqlType = types.getColumnType(i + 1);
        Object original = row.rs().getObject(i + 1);
        Object transformed = transformColumn(i, original, sqlType, rowContext, pending);
        recordKeyColumn(columns.get(i), original, transformed, newKey);
        publishForDescendants(columns.get(i), sourceKey, transformed);
        newRow[i] = transformed;
      }
    }

    Object targetKey = targetKey(sourceKey, newKey);
    if (!pending.isEmpty()) {
      deferUpdates(pending, targetKey);
    }
  }

  private Object transformColumn(
      int index, Object original, int sqlType, RowContext rowContext, List<PendingUpdate> pending)
      throws SQLException {
    try {
      return transformers.get(index).transform(original, sqlType, rowContext);
    } catch (ForeignKeyTransformers.CyclicFkException e) {
      // Defer this update until the row's target PK is known.
      pending.add(new PendingUpdate(columns.get(index), e.referencedTable, e.sourceFkValue));
      return getPlaceholderForType(sqlType);
    }
  }

  /**
   * Publishes the row's source parent ids, so that a descendant's {@code INHERITED_ATTRIBUTE} can
   * walk the foreign keys up to its declared root ancestor.
   */
  private void publishForeignKeys(SourceRow row, Object sourceKey) throws SQLException {
    for (String column : tableMeta.foreignKeys().keySet()) {
      if (row.contains(column)) {
        Object value = row.value(column);
        if (value != null) {
          context
              .cascadeStore()
              .put(
                  tableName, sourceKey, InheritedAttributeTransformers.LINK_PREFIX + column, value);
        }
      }
    }
  }

  /**
   * Keeps the new value of a key column. A single-column key is stored at once, so that a later
   * column of the same row can look it up; {@link #targetKey} stores a composite one.
   */
  private void recordKeyColumn(
      String column, Object original, Object transformed, Object[] newKey) {
    int index = keyColumns.indexOf(column);
    if (index < 0 || original == null) {
      return;
    }
    newKey[index] = transformed;
    if (keyColumns.size() == 1 && keepKeys) {
      context.keyStore().put(tableName, original, transformed);
    }
  }

  /**
   * Publishes a fabricated value for descendants to inherit (SPEC §6.1). A null value is not
   * published - the store (a {@code ConcurrentHashMap}) rejects null values outright, and there is
   * no way today to record "published, and it's genuinely null" distinctly from "never published".
   * A descendant reading this attribute therefore sees the same {@code ConstraintException} as a
   * genuine ordering/config error, rather than crashing the whole load with an uncaught {@code
   * NullPointerException}.
   */
  private void publishForDescendants(String column, Object sourceKey, Object transformed) {
    if (sourceKey != null && transformed != null && columnsToPublish.contains(column)) {
      context.cascadeStore().put(tableName, sourceKey, column, transformed);
    }
  }

  /** The row's new key, or null if it has no usable one. Stores the translation of a composite. */
  private Object targetKey(Object sourceKey, Object[] newKey) {
    if (newKey.length == 0) {
      return null;
    }
    if (newKey.length == 1) {
      return newKey[0];
    }
    if (sourceKey == null || !allNonNull(newKey)) {
      return null;
    }
    CompositeKey composite = new CompositeKey(newKey);
    if (keepKeys) {
      context.keyStore().put(tableName, sourceKey, composite);
    }
    return composite;
  }

  private void deferUpdates(List<PendingUpdate> pending, Object targetKey) {
    // Fail-closed: a cyclic FK is resolved in pass 2 via an UPDATE keyed on this row's target PK.
    // Without a resolved single-column PK the placeholder would persist as a dangling FK - never
    // drop it silently. Composite PK + cyclic FK is not yet supported (the deferred UPDATE keys on
    // one column).
    boolean compositeKey = keyColumns.size() > 1;
    if (targetKey == null || compositeKey) {
      throw new IncognitoException.ConstraintException(
          "Table '"
              + tableName
              + "' is in a loop of cyclic foreign keys, which needs a single-column"
              + " primary key, but "
              + (compositeKey
                  ? "its key is composite (spans several columns). This is not supported yet."
                  : "it has a row with no usable primary key."));
    }
    for (PendingUpdate update : pending) {
      deferredUpdates.add(
          new BulkDatabaseLoadStage.DeferredUpdate(
              tableName,
              keyColumns.getFirst(),
              targetKey,
              update.column(),
              update.referencedTable(),
              update.sourceValue()));
    }
  }

  /**
   * A row's source primary key: the single column's value, a {@link CompositeKey} for a
   * multi-column PK, or {@code null} when there is no usable PK in the processed columns.
   */
  private Object buildSourceKey(SourceRow row) throws SQLException {
    if (keyColumns.isEmpty()) {
      return null;
    }
    if (keyColumns.size() == 1) {
      String column = keyColumns.getFirst();
      return row.contains(column) ? row.value(column) : null;
    }
    Object[] values = new Object[keyColumns.size()];
    for (int i = 0; i < keyColumns.size(); i++) {
      if (!row.contains(keyColumns.get(i))) {
        return null;
      }
      values[i] = row.value(keyColumns.get(i));
    }
    return new CompositeKey(values);
  }

  /**
   * Whether a foreign key can look up this table's keys: one the policy declares, whether or not
   * the database has it, or one of several columns, whose parent comes from the database.
   */
  private static boolean isReferenced(
      String tableName,
      AnonymisationPolicy policy,
      Map<String, SchemaInspector.TableMetadata> metadataByName) {
    return policy.tables().values().stream()
            .flatMap(table -> table.columns().values().stream())
            .anyMatch(column -> tableName.equals(column.referencedTable()))
        || metadataByName.values().stream()
            .flatMap(table -> table.foreignKeyConstraints().stream())
            .anyMatch(fk -> tableName.equals(fk.parentTable()));
  }

  private static ColumnTransformer buildTransformer(
      String columnName,
      TablePolicy tablePolicy,
      SchemaInspector.TableMetadata tableMeta,
      AlterEgo alterEgo,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      List<String> cyclicTables) {

    Optional<ColumnPolicy> policyOpt = tablePolicy.column(columnName);
    if (policyOpt.isEmpty()) {
      return ColumnTransformer.PASSTHROUGH;
    }

    ColumnPolicy colPolicy = policyOpt.get();
    ColumnRole role = colPolicy.role();

    return switch (role) {
      case PRIMARY_KEY -> PrimaryKeyTransformers.buildPkTransformer(colPolicy);
      case FOREIGN_KEY ->
          ForeignKeyTransformers.buildFkTransformer(
              columnName, colPolicy, tableMeta, metadataByName, cyclicTables);
      case DIRECT_ID, UNIQUE_CANDIDATE_KEY ->
          DirectIdTransformers.buildDirectIdTransformer(colPolicy, alterEgo, tableMeta);
      case QUASI_ID ->
          QuasiIdTransformers.buildQuasiIdTransformer(colPolicy, tablePolicy, alterEgo, tableMeta);
      case SENSITIVE -> {
        if (Boolean.FALSE.equals(colPolicy.distinguishing())) {
          yield ColumnTransformer.PASSTHROUGH;
        }
        if (colPolicy.redactionStrategy() != null) {
          Integer declaredSqlType = tableMeta.columnTypes().get(columnName);
          int sqlTypeForValidation = declaredSqlType != null ? declaredSqlType : Types.OTHER;
          yield RedactionTransformers.buildRedactionTransformer(
              colPolicy, alterEgo, columnName, sqlTypeForValidation);
        }
        if (colPolicy.quasiIdStrategy() != null) {
          yield QuasiIdTransformers.buildQuasiIdTransformer(
              colPolicy, tablePolicy, alterEgo, tableMeta);
        }
        yield ColumnTransformer.PASSTHROUGH;
      }
      case INHERITED_ATTRIBUTE ->
          InheritedAttributeTransformers.buildInheritedTransformer(
              columnName, colPolicy, tableMeta, metadataByName);
      case PAYLOAD, GENERATED_COLUMN -> ColumnTransformer.PASSTHROUGH;
      default -> ColumnTransformer.PASSTHROUGH;
    };
  }

  private static boolean allNonNull(Object[] arr) {
    for (Object o : arr) {
      if (o == null) {
        return false;
      }
    }
    return true;
  }

  private static Object getPlaceholderForType(int sqlType) {
    return switch (sqlType) {
      case Types.BIGINT, Types.NUMERIC, Types.DECIMAL -> -1L;
      case Types.INTEGER, Types.SMALLINT, Types.TINYINT -> -1;
      case Types.VARCHAR, Types.CHAR, Types.NVARCHAR -> "00000000-0000-0000-0000-000000000000";
      default -> null;
    };
  }

  private record PendingUpdate(String column, String referencedTable, Object sourceValue) {}
}
