package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.identigon.alterego.AlterEgo;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.KeyTranslationStore;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.TableDependencyGraph;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Stage 2+3 combined for the walking skeleton: iterates tables in topological order, streams rows
 * from the source, transforms columns per the policy, and batch-inserts into the target. Also
 * resyncs sequences after loading.
 */
public final class TableTransformLoadStage implements PipelineStage {

  /** Creates a transform-and-load stage. */
  public TableTransformLoadStage() {}

  /**
   * Context attribute: set once this stage genuinely begins (schema metadata/plan present). {@link
   * IncognitoCleanUpHandler} checks this - a failure any earlier (schema discovery, the
   * non-empty-target guard) never wrote or dropped anything, so compensation has nothing to undo.
   */
  public static final String ATTR_LOAD_STARTED = "incognito.load.started";

  /**
   * Context attribute key: set when the key store is the run's own rather than the caller's, so
   * that only the keys the run itself looks up are put in it (SPEC Appendix C).
   */
  public static final String ATTR_REFERENCED_KEYS_ONLY = "incognito.keyStore.referencedKeysOnly";

  private static final int FETCH_SIZE = 5000;

  @Override
  @SuppressWarnings("unchecked")
  public StageResult process(PipelineContext context) throws IncognitoException {
    // Retrieve schema metadata and execution plan from SchemaDiscoveryStage.
    List<SchemaInspector.TableMetadata> allMetadata =
        (List<SchemaInspector.TableMetadata>)
            context.attributes().get(SchemaDiscoveryStage.ATTR_TABLE_METADATA);
    TableDependencyGraph.TopologicalExecutionPlan plan =
        (TableDependencyGraph.TopologicalExecutionPlan)
            context.attributes().get(SchemaDiscoveryStage.ATTR_EXECUTION_PLAN);

    if (allMetadata == null || plan == null) {
      throw new IncognitoException.ConfigException(
          "SchemaDiscoveryStage must run before TableTransformLoadStage");
    }

    requireTargetSchema(context);
    requireMatchingTables(context, allMetadata);

    // Marks that loading genuinely began, for IncognitoCleanUpHandler: a failure any earlier
    // than this (schema discovery, the non-empty-target guard) never wrote or dropped anything,
    // so compensation has nothing to undo - and, critically, nothing pre-existing in the target
    // to destroy either. Set before the cyclic-FK-suppression probe below, which can itself drop
    // FK constraints (owner mode, SPEC §9) that compensation must still know to recreate on a
    // later failure.
    context.attributes().put(ATTR_LOAD_STARTED, Boolean.TRUE);

    // Build a lookup map: tableName -> TableMetadata
    Map<String, SchemaInspector.TableMetadata> metadataByName =
        allMetadata.stream()
            .collect(Collectors.toMap(SchemaInspector.TableMetadata::tableName, m -> m));

    AnonymisationPolicy policy = context.policy();
    AlterEgo alterEgo = context.alterEgo();
    KeyTranslationStore keyStore = context.keyStore();

    // Which (table, column) values are the SOURCE of some INHERITED_ATTRIBUTE elsewhere? Parents
    // must publish exactly these to the cascade store so descendants can inherit the fabricated
    // value (SPEC §6.1). Empty when no policy uses INHERITED_ATTRIBUTE - the common, zero-overhead
    // path.
    java.util.Set<String> publishTargets =
        InheritedAttributeTransformers.computePublishTargets(policy);
    boolean anyInheritance = !publishTargets.isEmpty();

    // Cyclic/self-referential FKs insert placeholders (Pass 1) that violate FK constraints until
    // Pass 2, so FK enforcement must be suppressed during the load. A SUPERUSER target does this
    // with session_replication_role='replica'; a non-superuser table OWNER cannot, so instead we
    // drop the cyclic FK constraints for the load and recreate them after Pass 2 (owner-mode
    // degraded path, SPEC §9). A role that can do neither fails fast with a clear message.
    List<org.identigon.incognito.engine.DialectHandler.DroppedForeignKey> droppedForeignKeys =
        List.of();
    if (!plan.cyclicTablesToUpdatePass2().isEmpty()) {
      try (SchemaConnection target = SchemaConnection.target(context)) {
        Connection probe = target.connection();
        org.identigon.incognito.engine.DialectHandler dialect = target.dialect();
        if (!dialect.canDeferCyclicForeignKeys(probe)) {
          java.util.Set<String> cyclicParents =
              new java.util.HashSet<>(plan.cyclicTablesToUpdatePass2());
          try {
            droppedForeignKeys = dialect.dropForeignKeysReferencing(probe, cyclicParents);
          } catch (SQLException e) {
            throw new IncognitoException.ConfigException(
                "These target tables have cyclic foreign keys (they form a loop): "
                    + plan.cyclicTablesToUpdatePass2()
                    + ". Loading them means switching off foreign key checks, which the target user"
                    + " is not allowed to do. Connect to the target as a superuser, or as the owner"
                    + " of these tables.",
                e);
          }
          if (droppedForeignKeys.isEmpty()) {
            throw new IncognitoException.ConfigException(
                "These target tables have cyclic foreign keys (they form a loop): "
                    + plan.cyclicTablesToUpdatePass2()
                    + ". Loading them means switching off foreign key checks, which needs a"
                    + " superuser on this database. Connect to the target as a superuser.");
          }
          // Persist for compensation: a failed load must recreate the dropped constraints.
          context.attributes().put("incognito.droppedForeignKeys", droppedForeignKeys);
        }
      } catch (SQLException e) {
        throw new IncognitoException.SchemaException(
            "Failed to probe target FK-suppression capability", e);
      }
    }

    long totalRows = 0;
    java.util.Map<String, Long> rowsPerTable = new java.util.LinkedHashMap<>();
    List<BulkDatabaseLoadStage.DeferredUpdate> deferredUpdates = new java.util.ArrayList<>();

    for (String tableName : plan.sequentialTableOrder()) {
      SchemaInspector.TableMetadata tableMeta = metadataByName.get(tableName);
      if (tableMeta == null) {
        continue;
      }

      Optional<TablePolicy> tablePolicyOpt = policy.table(tableName);
      if (tablePolicyOpt.isEmpty()) {
        continue;
      } // Skip tables not in policy

      TablePolicy tablePolicy = tablePolicyOpt.get();
      long rowCount =
          processTable(
              context,
              tableMeta,
              tablePolicy,
              alterEgo,
              keyStore,
              metadataByName,
              publishTargets,
              anyInheritance,
              plan.cyclicTablesToUpdatePass2(),
              deferredUpdates);
      totalRows += rowCount;
      rowsPerTable.put(tableName, rowCount);
    }

    // Pass 2: resolve deferred cyclic FKs
    BulkDatabaseLoadStage.resolveDeferredCyclicFKs(context, deferredUpdates);

    // Owner-mode degraded path: the clone is now consistent, so recreate the FK constraints that
    // were dropped for the cyclic load (SPEC §9).
    if (!droppedForeignKeys.isEmpty()) {
      try (SchemaConnection target = SchemaConnection.target(context)) {
        target.dialect().recreateForeignKeys(target.connection(), droppedForeignKeys);
        context.attributes().remove("incognito.droppedForeignKeys");
      } catch (SQLException e) {
        throw new IncognitoException.ConstraintException(
            "Failed to recreate the foreign keys that were dropped from the target for the load",
            e);
      }
    }

    context.attributes().put("incognito.metrics.rowsPerTable", rowsPerTable);

    return new StageResult(
        "TableTransformLoadStage",
        true,
        totalRows,
        "Transformed and loaded "
            + totalRows
            + " rows across "
            + plan.sequentialTableOrder().size()
            + " tables");
  }

  /** Fails before anything is written if the policy names a schema the target does not have. */
  private static void requireTargetSchema(PipelineContext context) {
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
  private static void requireMatchingTables(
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
    Map<String, String> parentByChild = new java.util.TreeMap<>();
    for (int i = 0; i < fk.childColumns().size(); i++) {
      parentByChild.put(fk.childColumns().get(i), fk.parentColumns().get(i));
    }
    return parentByChild.keySet() + " to '" + parentTable + "' " + parentByChild.values();
  }

  private long processTable(
      PipelineContext context,
      SchemaInspector.TableMetadata tableMeta,
      TablePolicy tablePolicy,
      AlterEgo alterEgo,
      KeyTranslationStore keyStore,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      java.util.Set<String> publishTargets,
      boolean anyInheritance,
      List<String> cyclicTables,
      List<BulkDatabaseLoadStage.DeferredUpdate> deferredUpdates)
      throws IncognitoException {

    String tableName = tableMeta.tableName();

    // Determine which columns to SELECT from source and INSERT into target.
    // Exclude generated columns (computed columns).
    List<String> columnsToProcess =
        tableMeta.columns().stream()
            .filter(col -> !tableMeta.generatedColumns().contains(col))
            .toList();

    if (columnsToProcess.isEmpty()) {
      return 0;
    }

    // Build transformations for each column.
    List<ColumnTransformer> transformers =
        columnsToProcess.stream()
            .map(col ->
                buildTransformer(
                    col, tablePolicy, tableMeta, alterEgo, metadataByName, cyclicTables))
            .toList();

    // Columns of THIS table whose fabricated value a descendant will inherit (SPEC §6.1) - publish
    // these.
    java.util.Set<String> columnsToPublish = new java.util.LinkedHashSet<>();
    if (anyInheritance) {
      for (String c : columnsToProcess) {
        if (publishTargets.contains(tableName + " " + c)) {
          columnsToPublish.add(c);
        }
      }
    }

    // OVERRIDING SYSTEM VALUE is required for identity PKs and errors on a non-identity PK,
    // so key strictly off the identity flag from the schema inspector.
    boolean hasIdentityPk =
        !tableMeta.primaryKeyColumns().isEmpty()
            && tableMeta.identityColumns().contains(tableMeta.primaryKeyColumns().getFirst());

    // Primary-key columns (single or composite). A composite PK is translated as one
    // CompositeKey -> CompositeKey mapping per row, never as per-column entries (SPEC §5.2).
    List<String> pkCols = tableMeta.primaryKeyColumns();
    boolean compositePk = pkCols.size() > 1;

    boolean keepKeys =
        !context.attributes().containsKey(ATTR_REFERENCED_KEYS_ONLY)
            || isReferenced(tableName, context.policy(), metadataByName);

    AtomicLong surrogateCounter = new AtomicLong(1);
    long rowCount;

    try (SchemaConnection source = SchemaConnection.source(context);
        SchemaConnection target = SchemaConnection.target(context)) {
      Connection sourceConn = source.connection();
      Connection targetConn = target.connection();
      sourceConn.setAutoCommit(false);
      targetConn.setAutoCommit(false);

      org.identigon.incognito.engine.DialectHandler dialect = target.dialect();
      String pkColumn =
          tableMeta.primaryKeyColumns().isEmpty() ? null : tableMeta.primaryKeyColumns().getFirst();

      try (Statement stmt = sourceConn.createStatement()) {
        stmt.setFetchSize(FETCH_SIZE);
        try (ResultSet rs =
                stmt.executeQuery(SourceRow.selectSql(source, tableName, columnsToProcess));
            BulkDatabaseLoadStage loader =
                new BulkDatabaseLoadStage(
                    dialect, targetConn, tableName, columnsToProcess, hasIdentityPk, pkColumn)) {

          ResultSetMetaData rsMeta = rs.getMetaData();
          SourceRow row = new SourceRow(rs, columnsToProcess);
          Object[] rowBuf = new Object[columnsToProcess.size()];

          while (rs.next()) {
            // Track deferred updates for this row
            List<PendingUpdate> rowDeferred = new java.util.ArrayList<>();
            Object targetPk = null;

            // The row's own source PK - a single value, or a CompositeKey for a
            // composite PK. Everything keys on this: PK translation, published
            // attributes, FK linkage, cyclic deferred UPDATE.
            Object sourcePk = buildSourceKey(row, pkCols);
            Object[] newPkVals = compositePk ? new Object[pkCols.size()] : null;

            // Publish this row's FK linkage (source parent ids) so a descendant's
            // INHERITED_ATTRIBUTE can walk the FK chain up to its declared root ancestor.
            if (anyInheritance && sourcePk != null) {
              for (Map.Entry<String, String> fk : tableMeta.foreignKeys().entrySet()) {
                if (row.contains(fk.getKey())) {
                  Object fkValue = row.value(fk.getKey());
                  if (fkValue != null) {
                    context
                        .cascadeStore()
                        .put(
                            tableName,
                            sourcePk,
                            InheritedAttributeTransformers.LINK_PREFIX + fk.getKey(),
                            fkValue);
                  }
                }
              }
            }

            // One RecordScope per source row, keyed on its own PK where there is one
            // (deterministic/reproducible-mode-safe, matching the coherent-jitter
            // delta derivation in QuasiIdTransformers) - an anonymous scope for the
            // rare no-PK table. This is what lets CITY/POSTCODE/PHONE cohere on the
            // same UK region within a row (alterego SPEC §6.3); every other strategy
            // ignores it, so this changes nothing for columns outside that trio.
            org.identigon.alterego.RecordScope recordScope =
                sourcePk != null ? alterEgo.record(String.valueOf(sourcePk)) : alterEgo.record();
            RowContext rowContext =
                new RowContext(row, sourcePk, recordScope, surrogateCounter, context);
            try (recordScope) {
              for (int i = 0; i < columnsToProcess.size(); i++) {
                ColumnTransformer transformer = transformers.get(i);
                String colName = columnsToProcess.get(i);
                int sqlType = rsMeta.getColumnType(i + 1);

                Object originalValue = rs.getObject(i + 1);

                Object transformedValue;
                try {
                  transformedValue = transformer.transform(originalValue, sqlType, rowContext);
                } catch (ForeignKeyTransformers.CyclicFkException e) {
                  // Defer this update. We will create the DeferredUpdate after the row loop
                  // when the target PK is definitely known.
                  rowDeferred.add(new PendingUpdate(colName, e.referencedTable, e.sourceFkValue));
                  transformedValue = getPlaceholderForType(sqlType);
                }

                // Collect PK-column translations. A composite PK is recorded once
                // after the loop as a single CompositeKey mapping - never per column
                // (which would overwrite/pollute the store - SPEC §5.2).
                int pkIdx = pkCols.indexOf(colName);
                if (pkIdx >= 0 && originalValue != null) {
                  if (compositePk) {
                    newPkVals[pkIdx] = transformedValue;
                  } else {
                    if (keepKeys) {
                      keyStore.put(tableName, originalValue, transformedValue);
                    }
                    targetPk = transformedValue;
                  }
                }

                // Publish the fabricated value for descendants to inherit (SPEC §6.1).
                // A null value is not published - the store (a ConcurrentHashMap)
                // rejects null values outright, and there is no way today to record
                // "published, and it's genuinely null" distinctly from "never
                // published". A descendant reading this attribute therefore sees the
                // same ConstraintException as a genuine ordering/config error, rather
                // than crashing the whole load with an uncaught NullPointerException.
                if (!columnsToPublish.isEmpty()
                    && sourcePk != null
                    && columnsToPublish.contains(colName)
                    && transformedValue != null) {
                  context.cascadeStore().put(tableName, sourcePk, colName, transformedValue);
                }

                rowBuf[i] = transformedValue;
              }
            }

            // Composite PK: record the single CompositeKey -> CompositeKey translation.
            if (compositePk && sourcePk != null && allNonNull(newPkVals)) {
              Object newKey = new org.identigon.incognito.api.CompositeKey(newPkVals);
              if (keepKeys) {
                keyStore.put(tableName, sourcePk, newKey);
              }
              targetPk = newKey;
            }

            if (!rowDeferred.isEmpty()) {
              // Fail-closed: a cyclic FK is resolved in pass 2 via an UPDATE keyed on
              // this row's target PK. Without a resolved single-column PK the placeholder
              // would persist as a dangling FK - never drop it silently. Composite PK +
              // cyclic FK is not yet supported (the deferred UPDATE keys on one column).
              if (targetPk == null || compositePk) {
                throw new IncognitoException.ConstraintException(
                    "Table '"
                        + tableName
                        + "' is in a loop of cyclic foreign keys, which needs a single-column"
                        + " primary key, but "
                        + (compositePk
                            ? "its key is composite (spans several columns). This is not supported"
                                + " yet."
                            : "it has a row with no usable primary key."));
              }
              for (PendingUpdate pu : rowDeferred) {
                deferredUpdates.add(
                    new BulkDatabaseLoadStage.DeferredUpdate(
                        tableName, pkColumn, targetPk, pu.colName, pu.refTable, pu.sourceFk));
              }
            }

            loader.insertRow(rowBuf);
          }

          rowCount = loader.getRowCount();
        }
      }

      targetConn.commit();
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Error processing table '" + tableName + "'", e);
    }

    return rowCount;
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

  private ColumnTransformer buildTransformer(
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

  /**
   * A row's source primary key: the single column's value, a {@link
   * org.identigon.incognito.api.CompositeKey} for a multi-column PK, or {@code null} when there is
   * no usable PK in the processed columns.
   */
  private static Object buildSourceKey(SourceRow row, List<String> pkCols) throws SQLException {
    if (pkCols.isEmpty()) {
      return null;
    }
    if (pkCols.size() == 1) {
      String c = pkCols.getFirst();
      return row.contains(c) ? row.value(c) : null;
    }
    Object[] vals = new Object[pkCols.size()];
    for (int i = 0; i < pkCols.size(); i++) {
      if (!row.contains(pkCols.get(i))) {
        return null;
      }
      vals[i] = row.value(pkCols.get(i));
    }
    return new org.identigon.incognito.api.CompositeKey(vals);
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
      case java.sql.Types.BIGINT, java.sql.Types.NUMERIC, java.sql.Types.DECIMAL -> -1L;
      case java.sql.Types.INTEGER, java.sql.Types.SMALLINT, java.sql.Types.TINYINT -> -1;
      case java.sql.Types.VARCHAR, java.sql.Types.CHAR, java.sql.Types.NVARCHAR ->
          "00000000-0000-0000-0000-000000000000";
      default -> null;
    };
  }

  private record PendingUpdate(String colName, String refTable, Object sourceFk) {}
}
