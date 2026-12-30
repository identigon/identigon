package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.identigon.alterego.AlterEgo;
import org.identigon.alterego.Randomness;
import org.identigon.alterego.Transformation;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.KeyTranslationStore;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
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

  /**
   * Cascade-store attribute-name prefix under which a row's source FK ids are published for
   * ancestor walking.
   */
  private static final String LINK_PREFIX = "@fk:";

  /** SYNTHESISE window for dates: ±5y destroys the identifying year (SPEC Appendix B). */
  private static final int SYNTHESISE_DATE_WINDOW_DAYS = 1825;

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
    java.util.Set<String> publishTargets = computePublishTargets(policy);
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
                        .put(tableName, sourcePk, LINK_PREFIX + fk.getKey(), fkValue);
                  }
                }
              }
            }

            // One RecordScope per source row, keyed on its own PK where there is one
            // (deterministic/reproducible-mode-safe, matching the coherent-jitter
            // delta derivation elsewhere in this class) - an anonymous scope for the
            // rare no-PK table. This is what lets CITY/POSTCODE/PHONE cohere on the
            // same UK region within a row (alterego SPEC §6.3); every other strategy
            // ignores it, so this changes nothing for columns outside that trio.
            org.identigon.alterego.RecordScope recordScope =
                sourcePk != null ? alterEgo.record(String.valueOf(sourcePk)) : alterEgo.record();
            try (recordScope) {
              for (int i = 0; i < columnsToProcess.size(); i++) {
                ColumnTransformer transformer = transformers.get(i);
                String colName = columnsToProcess.get(i);
                int sqlType = rsMeta.getColumnType(i + 1);

                Object originalValue = rs.getObject(i + 1);

                Object transformedValue;
                try {
                  transformedValue =
                      transformer.transform(
                          originalValue,
                          row,
                          sourcePk,
                          sqlType,
                          surrogateCounter,
                          context,
                          tableMeta,
                          recordScope);
                } catch (CyclicFkException e) {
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
      case PRIMARY_KEY -> buildPkTransformer(colPolicy);
      case FOREIGN_KEY ->
          buildFkTransformer(columnName, colPolicy, tableMeta, metadataByName, cyclicTables);
      case DIRECT_ID, UNIQUE_CANDIDATE_KEY ->
          buildDirectIdTransformer(colPolicy, alterEgo, tableMeta);
      case QUASI_ID -> buildQuasiIdTransformer(colPolicy, tablePolicy, alterEgo, tableMeta);
      case SENSITIVE -> {
        if (Boolean.FALSE.equals(colPolicy.distinguishing())) {
          yield ColumnTransformer.PASSTHROUGH;
        }
        if (colPolicy.redactionStrategy() != null) {
          Integer declaredSqlType = tableMeta.columnTypes().get(columnName);
          int sqlTypeForValidation = declaredSqlType != null ? declaredSqlType : Types.OTHER;
          yield buildRedactionTransformer(colPolicy, alterEgo, columnName, sqlTypeForValidation);
        }
        if (colPolicy.quasiIdStrategy() != null) {
          yield buildQuasiIdTransformer(colPolicy, tablePolicy, alterEgo, tableMeta);
        }
        yield ColumnTransformer.PASSTHROUGH;
      }
      case INHERITED_ATTRIBUTE -> {
        String derivedTable = colPolicy.derivedFromTable();
        String derivedColumn = colPolicy.derivedFromColumn();
        if (derivedTable == null || derivedColumn == null) {
          throw new IncognitoException.ConfigException(
              "INHERITED_ATTRIBUTE column '"
                  + columnName
                  + "' in table '"
                  + tableMeta.tableName()
                  + "' needs derivedFrom, the table and column it is a copy of.");
        }
        yield (value, row, pk, sqlType, counter, ctx, meta, recordScope) ->
            resolveInheritedValue(
                ctx, metadataByName, meta.tableName(), pk, derivedTable, derivedColumn, columnName);
      }
      case PAYLOAD, GENERATED_COLUMN -> ColumnTransformer.PASSTHROUGH;
      default -> ColumnTransformer.PASSTHROUGH;
    };
  }

  private ColumnTransformer buildPkTransformer(ColumnPolicy colPolicy) {
    SurrogateStrategy strategy = colPolicy.surrogateStrategy();
    if (strategy == null) {
      strategy = SurrogateStrategy.SEQUENTIAL_LONG;
    }

    return switch (strategy) {
      case SEQUENTIAL_LONG ->
          (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> counter.getAndIncrement();
      case UUID_V4 ->
          (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> java.util.UUID.randomUUID();
      case PASSTHROUGH_SURROGATE -> ColumnTransformer.PASSTHROUGH;
    };
  }

  private ColumnTransformer buildFkTransformer(
      String columnName,
      ColumnPolicy colPolicy,
      SchemaInspector.TableMetadata tableMeta,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      List<String> cyclicTables) {

    // Is this column part of a COMPOSITE foreign key?
    SchemaInspector.ForeignKeyConstraint composite = null;
    for (SchemaInspector.ForeignKeyConstraint fk : tableMeta.foreignKeyConstraints()) {
      if (fk.isComposite() && fk.childColumns().contains(columnName)) {
        composite = fk;
        break;
      }
    }

    if (composite == null) {
      // Single-column FK: look up the parent's surrogate directly. A null referencedTable is
      // normally already caught by SchemaDiscoveryStage.validateTablePolicy, fail-closed,
      // before any row is touched - this is a defence-in-depth guard for the rare caller that
      // builds an AnonymisationPolicy by hand and skips that stage, so a missing reference
      // still fails with a named diagnostic instead of an NPE inside the key-translation store
      // (ConcurrentHashMap.get(null) calling key.hashCode()).
      String referencedTable = colPolicy.referencedTable();
      if (referencedTable == null) {
        throw new IncognitoException.ConstraintException(
            "FOREIGN_KEY column '"
                + columnName
                + "' in table '"
                + tableMeta.tableName()
                + "' has no references declared. Add the table and column it points to.");
      }
      return (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
        if (value == null) {
          return null;
        }
        Optional<Object> mapped = ctx.keyStore().get(referencedTable, value);
        if (mapped.isPresent()) {
          return mapped.get();
        }
        if (cyclicTables.contains(referencedTable)) {
          throw new CyclicFkException(referencedTable, value);
        }
        // Name the column, never the value: a key can be PII (SPEC §7.3).
        throw new IncognitoException.ConstraintException(
            "No key translation for a value of FOREIGN_KEY column '"
                + columnName
                + "' in table '"
                + tableMeta.tableName()
                + "': no row with that key was loaded into referenced table '"
                + referencedTable
                + "'");
      };
    }

    // Composite FK: order the child columns to match the parent's PK column order, so the lookup
    // CompositeKey aligns with how the parent recorded its CompositeKey -> CompositeKey mapping
    // (the key-translation store only ever records a PK -> surrogate-PK mapping, Appendix C).
    String parentTable = composite.parentTable();
    SchemaInspector.TableMetadata parentMeta = metadataByName.get(parentTable);
    if (parentMeta == null) {
      throw new IncognitoException.ConstraintException(
          "Composite FK on '"
              + tableMeta.tableName()
              + "' references table '"
              + parentTable
              + "', which was not found in the discovered schema.");
    }
    List<String> parentPk = parentMeta.primaryKeyColumns();

    // The composite FK is only resolvable via the key-translation store if it targets the
    // parent's PRIMARY KEY exactly - as a set; declaration ORDER may still differ, reconciled
    // below. A composite FK that instead references some other UNIQUE constraint (narrower than
    // the PK, wider than it, or simply a different column set) has no stored mapping to look up
    // at all: resolving only the columns that happen to overlap would silently drop or misindex
    // the rest, rather than the previous check's narrower "does it cover every PK column", which
    // missed exactly that wider-than-PK case. Fail loud here, once, rather than per row -
    // SPEC §7.2 fail-closed.
    if (!new java.util.HashSet<>(parentPk)
        .equals(new java.util.HashSet<>(composite.parentColumns()))) {
      throw new IncognitoException.ConstraintException(
          "Composite FK on '"
              + tableMeta.tableName()
              + "' references "
              + composite.parentColumns()
              + " on table '"
              + parentTable
              + "', which is not exactly that table's primary key "
              + parentPk
              + ". A foreign key over several columns is only supported when it points to"
              + " the whole primary key.");
    }

    List<String> orderedChildCols = new ArrayList<>();
    for (String pcol : parentPk) {
      // Every pcol is guaranteed present in composite.parentColumns() by the set-equality check
      // above, so indexOf is always >= 0 here.
      int idx = composite.parentColumns().indexOf(pcol);
      orderedChildCols.add(composite.childColumns().get(idx));
    }
    int thisIdx = orderedChildCols.indexOf(columnName);

    return (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
      if (value == null) {
        return null;
      }
      Object[] lookupVals = new Object[orderedChildCols.size()];
      for (int i = 0; i < orderedChildCols.size(); i++) {
        String c = orderedChildCols.get(i);
        lookupVals[i] = row.value(c);
        // A sibling FK column is null on THIS row even though the whole composite FK is
        // schema-complete (checked above) - a partial-null composite FK value (valid under
        // SQL's default MATCH SIMPLE semantics). Leave this column's own value as-is; it is
        // not a surrogate-translatable reference if its siblings aren't all present either.
        if (lookupVals[i] == null) {
          return value;
        }
      }
      org.identigon.incognito.api.CompositeKey lookup =
          new org.identigon.incognito.api.CompositeKey(lookupVals);
      Optional<Object> mapped = ctx.keyStore().get(parentTable, lookup);
      if (mapped.isPresent()
          && mapped.get() instanceof org.identigon.incognito.api.CompositeKey ck) {
        return ck.components()[thisIdx];
      }
      if (cyclicTables.contains(parentTable)) {
        throw new IncognitoException.ConstraintException(
            "Composite FK on '"
                + meta.tableName()
                + "' references cyclic table '"
                + parentTable
                + "'. A composite foreign key to a table in a cyclic loop is not supported yet.");
      }
      throw new IncognitoException.ConstraintException(
          "No key translation for a value of composite FOREIGN_KEY "
              + orderedChildCols
              + " in table '"
              + meta.tableName()
              + "': no row with that key was loaded into referenced table '"
              + parentTable
              + "'");
    };
  }

  private ColumnTransformer buildDirectIdTransformer(
      ColumnPolicy colPolicy, AlterEgo alterEgo, SchemaInspector.TableMetadata tableMeta) {
    String tableName = tableMeta.tableName();
    DirectIdStrategy strategy = colPolicy.directIdStrategy();
    // Only reachable null for UNIQUE_CANDIDATE_KEY, which shares this method: a DIRECT_ID
    // column with a null strategy fails closed in SchemaDiscoveryStage.validateTablePolicy
    // (ADR-0029) before TableTransformLoadStage ever runs.
    if (strategy == null) {
      strategy = DirectIdStrategy.ALTEREGO_GENERIC;
    }

    String domain = "incognito:" + tableName + ":" + colPolicy.columnName();
    // A unique constraint needs distinct values whatever the role, or the load fails part-way.
    boolean isUnique =
        colPolicy.role() == ColumnRole.UNIQUE_CANDIDATE_KEY
            || tableMeta.uniqueCandidateKeys().contains(colPolicy.columnName());

    Transformation<String> transformation =
        switch (strategy) {
          case ALTEREGO_NAME -> alterEgo.fullName();
          case ALTEREGO_FIRST_NAME -> alterEgo.firstName();
          case ALTEREGO_LAST_NAME -> alterEgo.lastName();
          case ALTEREGO_ORGANISATION -> alterEgo.organisationName();
          case ALTEREGO_CITY -> alterEgo.city();
          case ALTEREGO_STREET_ADDRESS -> alterEgo.streetAddress();
          case ALTEREGO_POSTCODE -> alterEgo.postcode();
          case ALTEREGO_EMAIL -> alterEgo.emailAddress();
          case ALTEREGO_PHONE -> alterEgo.phoneNumber();
          case ALTEREGO_DOMAIN -> alterEgo.domainName();
          case ALTEREGO_URL -> alterEgo.url();
          case ALTEREGO_NINO -> alterEgo.nationalInsuranceNumber();
          case ALTEREGO_NHS_NUMBER -> alterEgo.nhsNumber();
          case ALTEREGO_PASSPORT_NUMBER -> alterEgo.passportNumber();
          case ALTEREGO_DRIVING_LICENCE_NUMBER -> alterEgo.drivingLicenceNumber();
          case ALTEREGO_GENERIC ->
              alterEgo.bind(domain, (input, ctx) -> fabricateShapePreserving(input, ctx.random()));
        };

    Transformation<String> finalTransformation =
        isUnique ? transformation.unique() : transformation;

    return (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
      if (value == null) {
        return null;
      }
      // Routed through the row's RecordScope, not called bare: it's a no-op for every
      // strategy above except CITY/POSTCODE/PHONE, which is exactly the point - those three
      // (and only those three) cohere on the same UK region within one row when more than
      // one is present (alterego SPEC §6.3). Every other strategy's output is unaffected,
      // since only those three ever consult record-scoped attributes at all.
      if (!isUnique) {
        return recordScope.apply(finalTransformation, value.toString());
      }
      try {
        return recordScope.apply(finalTransformation, value.toString());
      } catch (org.identigon.alterego.AlterEgoCollisionException e) {
        long seq = counter.getAndIncrement();
        if (sqlType == Types.INTEGER
            || sqlType == Types.BIGINT
            || sqlType == Types.NUMERIC
            || sqlType == Types.DECIMAL) {
          return seq;
        }
        return uniquenessFallback(recordScope.apply(transformation, value.toString()), seq);
      }
    };
  }

  private ColumnTransformer buildRedactionTransformer(
      ColumnPolicy colPolicy, AlterEgo alterEgo, String columnName, int sqlType) {
    org.identigon.incognito.api.RedactionStrategy strategy = colPolicy.redactionStrategy();
    String customConstant = colPolicy.redactionConstant();
    // Checked here, once, at pipeline-build time -- not inside the per-row lambda below (SPEC
    // §7.2: configuration errors are checked immediately, not per element). A custom constant
    // only makes sense for a text column: there's no safe, general way to interpret an
    // arbitrary caller string as e.g. a NUMERIC or DATE without a parsing scheme this project
    // doesn't have a use case for yet.
    if (customConstant != null
        && strategy == org.identigon.incognito.api.RedactionStrategy.CONSTANT
        && !isTextType(sqlType)) {
      throw new IncognitoException.ConfigException(
          "redactionConstant on column '"
              + columnName
              + "' requires a text-type column "
              + "(VARCHAR/CHAR/...) - its SQL type does not support a custom text placeholder.");
    }
    return switch (strategy) {
      case CLEAR -> (val, row, pk, type, counter, ctx, meta, recordScope) -> null;
      case CONSTANT ->
          (val, row, pk, type, counter, ctx, meta, recordScope) -> {
            if (val == null) {
              return null;
            }
            if (customConstant != null) {
              return alterEgo.constant(customConstant).apply("");
            }
            return redactedConstant(alterEgo, type);
          };
      case MASK ->
          (val, row, pk, type, counter, ctx, meta, recordScope) -> {
            if (val == null) {
              return null;
            }
            // Masking is defined only over text; a numeric/temporal/opaque column instead gets a
            // type-appropriate redacted constant so the redacted value still fits the column.
            if (isTextType(type)) {
              return alterEgo.mask('*', 0).apply(val.toString());
            }
            return redactedConstant(alterEgo, type);
          };
    };
  }

  private static boolean isTextType(int sqlType) {
    return switch (sqlType) {
      case Types.VARCHAR,
          Types.CHAR,
          Types.NVARCHAR,
          Types.LONGVARCHAR,
          Types.LONGNVARCHAR,
          Types.CLOB ->
          true;
      default -> false;
    };
  }

  /**
   * Whether a redaction writes null in place of a real value: {@code CLEAR} always does, and the
   * others do for a type {@link #redactedConstant} has no placeholder for.
   */
  static boolean redactsToNull(
      org.identigon.incognito.api.RedactionStrategy strategy, Integer sqlType) {
    return strategy == org.identigon.incognito.api.RedactionStrategy.CLEAR
        || (strategy != null && sqlType != null && !hasRedactedConstant(sqlType));
  }

  /** Whether {@link #redactedConstant} has a placeholder for this type, rather than null. */
  static boolean hasRedactedConstant(int sqlType) {
    return isTextType(sqlType)
        || switch (sqlType) {
          case Types.INTEGER,
              Types.SMALLINT,
              Types.TINYINT,
              Types.BIGINT,
              Types.BOOLEAN,
              Types.BIT,
              Types.DATE,
              Types.TIMESTAMP,
              Types.TIMESTAMP_WITH_TIMEZONE,
              Types.NUMERIC,
              Types.DECIMAL,
              Types.REAL,
              Types.FLOAT,
              Types.DOUBLE ->
              true;
          default -> false;
        };
  }

  /**
   * A type-appropriate redacted constant, produced by alterego ({@code AlterEgo.redact}/ {@code
   * constant}) so a {@code CONSTANT}/{@code MASK} redaction fits a numeric, temporal, boolean or
   * opaque column rather than only text (SPEC §1.4 - value production is AlterEgo's).
   */
  // Package-private so a test can hold it to hasRedactedConstant.
  static Object redactedConstant(AlterEgo alterEgo, int sqlType) {
    return switch (sqlType) {
      case Types.VARCHAR,
          Types.CHAR,
          Types.NVARCHAR,
          Types.LONGVARCHAR,
          Types.LONGNVARCHAR,
          Types.CLOB ->
          alterEgo.constant("REDACTED").apply("");
      case Types.INTEGER, Types.SMALLINT, Types.TINYINT -> alterEgo.redact(Integer.class).apply(0);
      case Types.BIGINT -> alterEgo.redact(Long.class).apply(0L);
      case Types.BOOLEAN, Types.BIT -> alterEgo.redact(Boolean.class).apply(Boolean.FALSE);
      case Types.DATE -> alterEgo.redact(LocalDate.class).apply(LocalDate.EPOCH);
      case Types.TIMESTAMP ->
          alterEgo.redact(java.time.LocalDateTime.class).apply(java.time.LocalDateTime.now());
      case Types.TIMESTAMP_WITH_TIMEZONE ->
          alterEgo.redact(java.time.Instant.class).apply(java.time.Instant.now());
      case Types.NUMERIC, Types.DECIMAL, Types.REAL, Types.FLOAT, Types.DOUBLE ->
          alterEgo.constant(java.math.BigDecimal.ZERO).apply(java.math.BigDecimal.ZERO);
      default -> null; // opaque types (bytea/OTHER/ARRAY): valid only if the column is nullable
    };
  }

  /**
   * Applies the matching alterego shift to a temporal value, preserving its Java/JDBC type: {@code
   * LocalDate}/{@code java.sql.Date} via {@code dateT}; {@code java.sql.Timestamp}/{@code
   * LocalDateTime} via {@code dateTimeT}; {@code OffsetDateTime} via {@code dateTimeT}, keeping its
   * offset; and {@code Instant} via {@code dateTimeT} at UTC. Returns {@code null} for any other
   * type, which the caller must not write unchanged. Routing date-time and timestamp columns
   * through {@code shiftDateTime} - not {@code shiftDate} alone - is what keeps them from passing
   * through unshifted (a real quasi-identifier surviving, SPEC §7.3). ({@code Instant} reuses
   * {@code shiftDateTime} at UTC rather than {@code shiftInstant} so a single path covers every
   * jitter mode - {@code shiftInstant} has no {@code DateField} overload, so it could not serve the
   * within-month / within-year modes.)
   */
  // Package-private for direct unit testing of the Instant/LocalDateTime branches, which the JDBC
  // read path (rs.getObject -> java.sql.Date/Timestamp) does not reach.
  static Object shiftTemporalOrNull(
      Object value,
      java.util.function.Function<LocalDate, LocalDate> dateT,
      java.util.function.Function<java.time.LocalDateTime, java.time.LocalDateTime> dateTimeT) {
    if (value instanceof LocalDate ld) {
      return dateT.apply(ld);
    }
    if (value instanceof java.sql.Date sd) {
      return java.sql.Date.valueOf(dateT.apply(sd.toLocalDate()));
    }
    if (value instanceof java.sql.Timestamp ts) {
      return java.sql.Timestamp.valueOf(dateTimeT.apply(ts.toLocalDateTime()));
    }
    if (value instanceof java.time.LocalDateTime ldt) {
      return dateTimeT.apply(ldt);
    }
    if (value instanceof java.time.OffsetDateTime odt) {
      return dateTimeT.apply(odt.toLocalDateTime()).atOffset(odt.getOffset());
    }
    if (value instanceof java.time.Instant inst) {
      java.time.LocalDateTime shifted =
          dateTimeT.apply(java.time.LocalDateTime.ofInstant(inst, java.time.ZoneOffset.UTC));
      return shifted.toInstant(java.time.ZoneOffset.UTC);
    }
    return null;
  }

  /**
   * As {@link #shiftTemporalOrNull}, but fails for a type it cannot shift: the driver chooses the
   * type, and writing the value unchanged would copy a real date (SPEC §7.2).
   */
  static Object shiftTemporal(
      Object value,
      java.util.function.Function<LocalDate, LocalDate> dateT,
      java.util.function.Function<java.time.LocalDateTime, java.time.LocalDateTime> dateTimeT,
      String tableName,
      String columnName) {
    Object shifted = shiftTemporalOrNull(value, dateT, dateTimeT);
    if (shifted == null) {
      // Name the type, never the value: it is a real date (SPEC §7.3).
      throw new IncognitoException.ConstraintException(
          "Cannot move the dates in column '"
              + columnName
              + "' in table '"
              + tableName
              + "': the database driver returns them as "
              + value.getClass().getName()
              + ", which is not supported. To empty the column instead, use role SENSITIVE with"
              + " distinguishing: true and redactionStrategy: CLEAR.");
    }
    return shifted;
  }

  /** The most days {@code JITTER_DAYS} moves a column's dates by: its own setting, or 14. */
  static int jitterWindow(ColumnPolicy colPolicy) {
    return colPolicy.jitterDays() > 0 ? colPolicy.jitterDays() : 14;
  }

  /** The columns of a table that move by one coherence group's shared delta, in column order. */
  private static List<String> coherentColumns(
      String group, TablePolicy tablePolicy, SchemaInspector.TableMetadata tableMeta) {
    return tableMeta.columns().stream()
        .filter(column -> !tableMeta.generatedColumns().contains(column))
        .filter(column ->
            tablePolicy
                .column(column)
                .filter(SchemaDiscoveryStage::usesCoherenceGroup)
                .filter(colPol -> group.equals(colPol.coherenceGroup()))
                .isPresent())
        .toList();
  }

  /**
   * Stands in for the primary key of a row that has none when its delta is derived: every date in
   * the coherence group, so that each of them gets the same delta (SPEC §4.2).
   */
  private static String coherentRowKey(SourceRow row, List<String> groupColumns)
      throws SQLException {
    StringBuilder key = new StringBuilder();
    for (String column : groupColumns) {
      if (!key.isEmpty()) {
        key.append('|');
      }
      key.append(row.value(column));
    }
    return key.toString();
  }

  private ColumnTransformer buildQuasiIdTransformer(
      ColumnPolicy colPolicy,
      TablePolicy tablePolicy,
      AlterEgo alterEgo,
      SchemaInspector.TableMetadata tableMeta) {
    String tableName = tableMeta.tableName();
    QuasiIdStrategy strategy = colPolicy.quasiIdStrategy();
    if (strategy == null) {
      strategy = QuasiIdStrategy.SYNTHESISE;
    }

    return switch (strategy) {
      case JITTER_WITHIN_MONTH -> {
        Transformation<LocalDate> dateTransform = alterEgo.shiftDate(AlterEgo.DateField.MONTH);
        Transformation<java.time.LocalDateTime> dateTimeTransform =
            alterEgo.shiftDateTime(AlterEgo.DateField.MONTH, 0);
        yield (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
          if (value == null) {
            return null;
          }
          return shiftTemporal(
              value, dateTransform, dateTimeTransform, tableName, colPolicy.columnName());
        };
      }
      case JITTER_WITHIN_YEAR -> {
        Transformation<LocalDate> dateTransform = alterEgo.shiftDate(AlterEgo.DateField.YEAR);
        Transformation<java.time.LocalDateTime> dateTimeTransform =
            alterEgo.shiftDateTime(AlterEgo.DateField.YEAR, 0);
        yield (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
          if (value == null) {
            return null;
          }
          return shiftTemporal(
              value, dateTransform, dateTimeTransform, tableName, colPolicy.columnName());
        };
      }
      case JITTER_DAYS -> {
        int days = jitterWindow(colPolicy);
        String group = colPolicy.coherenceGroup();

        if (group == null) {
          Transformation<LocalDate> dateTransform = alterEgo.shiftDate(days);
          Transformation<java.time.LocalDateTime> dateTimeTransform =
              alterEgo.shiftDateTime(days, 0);
          yield (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
            if (value == null) {
              return null;
            }
            return shiftTemporal(
                value, dateTransform, dateTimeTransform, tableName, colPolicy.columnName());
          };
        } else {
          List<String> groupColumns = coherentColumns(group, tablePolicy, tableMeta);
          Transformation<String> hmacer =
              alterEgo.bind(
                  "incognito:jitterdelta:" + group,
                  (input, c) -> {
                    long d = c.random().nextLong(2L * days + 1) - days;
                    return Long.toString(d);
                  });

          yield (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
            if (value == null) {
              return null;
            }

            // Inherit the delta from the direct FK parent that anchors THIS coherence group.
            // Scoping the lookup by group means an unrelated parent's delta can never
            // contaminate, so multiple FKs are handled correctly (SPEC §4.2, guide §3).
            Long delta = null;
            for (Map.Entry<String, String> fk : meta.foreignKeys().entrySet()) {
              Object fkValue = row.value(fk.getKey());
              if (fkValue != null) {
                Optional<Long> parentDelta =
                    ctx.cascadeStore().getJitterDelta(group, fk.getValue(), fkValue);
                if (parentDelta.isPresent()) {
                  delta = parentDelta.get();
                  break;
                }
              }
            }

            // No anchor above: this entity originates the group - derive its own
            // salt-keyed delta (never pk.hashCode(); the source PK is known).
            if (delta == null) {
              String key = pk != null ? pk.toString() : coherentRowKey(row, groupColumns);
              delta = Long.parseLong(hmacer.apply(key));
            }

            // Re-publish the effective delta under this entity so deeper descendants
            // (grandchildren) inherit the same shift via a single one-hop lookup.
            if (pk != null) {
              ctx.cascadeStore().putJitterDelta(group, meta.tableName(), pk, delta);
            }

            long d = delta;
            return shiftTemporal(
                value,
                date -> date.plusDays(d),
                dateTime -> dateTime.plusDays(d),
                tableName,
                colPolicy.columnName());
          };
        }
      }
      case SYNTHESISE -> {
        // Author-declared typed routing (SPEC Appendix B): a QUASI_ID SYNTHESISE column may
        // name a DirectIdStrategy to synthesise a guaranteed-fictional typed value (postcode,
        // city, street, ...) instead of a shape-preserving scramble. The routing is explicit,
        // never auto-detected (ADR-0017). Delegating to the DIRECT_ID transformer reuses the
        // single strategy->primitive switch, so the two can never diverge.
        if (colPolicy.directIdStrategy() != null) {
          yield buildDirectIdTransformer(colPolicy, alterEgo, tableMeta);
        }
        String domain = "incognito:synth:" + tableName + ":" + colPolicy.columnName();
        // A temporal QI is shifted within a ±5y window (destroys the identifying year, SPEC
        // Appendix B) through the type-matched alterego primitive; a non-temporal value is
        // shape-fabricated. shiftDateTime (seconds=0) keeps the time-of-day and fits
        // TIMESTAMP/TIMESTAMPTZ columns, which shiftDate alone cannot. A non-temporal type with
        // no mapping and no hint is rejected fail-closed at discovery (SchemaDiscoveryStage).
        Transformation<LocalDate> dateTransform = alterEgo.shiftDate(SYNTHESISE_DATE_WINDOW_DAYS);
        Transformation<java.time.LocalDateTime> dateTimeTransform =
            alterEgo.shiftDateTime(SYNTHESISE_DATE_WINDOW_DAYS, 0);
        Transformation<String> strTransform =
            alterEgo.bind(domain, (input, ctx) -> fabricateShapePreserving(input, ctx.random()));
        yield (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> {
          if (value == null) {
            return null;
          }
          if (SchemaDiscoveryStage.isTemporalType(sqlType)) {
            return shiftTemporal(
                value, dateTransform, dateTimeTransform, tableName, colPolicy.columnName());
          }
          Object shifted = shiftTemporalOrNull(value, dateTransform, dateTimeTransform);
          return shifted != null ? shifted : strTransform.apply(value.toString());
        };
      }
    };
  }

  /**
   * The set of {@code "table column"} keys naming every column that is the SOURCE of some {@code
   * INHERITED_ATTRIBUTE} elsewhere in the policy - the columns whose fabricated value a descendant
   * will inherit, so a parent must publish them (SPEC §6.1).
   */
  private static java.util.Set<String> computePublishTargets(AnonymisationPolicy policy) {
    java.util.Set<String> targets = new java.util.HashSet<>();
    for (TablePolicy table : policy.tables().values()) {
      for (ColumnPolicy col : table.columns().values()) {
        if (col.role() == ColumnRole.INHERITED_ATTRIBUTE
            && col.derivedFromTable() != null
            && col.derivedFromColumn() != null) {
          targets.add(col.derivedFromTable() + ' ' + col.derivedFromColumn());
        }
      }
    }
    return targets;
  }

  /**
   * Resolves an {@code INHERITED_ATTRIBUTE} by walking the child's FK chain (via published source
   * linkage) up to the declared root-ancestor table, then reading the ancestor's already-fabricated
   * value from the cascade store (SPEC §6.1). Fail-closed:
   *
   * <ul>
   *   <li>no reachable ancestor row (e.g. a nullable FK is null) -> {@code null} - nothing to leak;
   *   <li>two <em>distinct</em> ancestor rows reached (a genuine fork) -> {@link
   *       IncognitoException.ConstraintException};
   *   <li>ancestor reached but its value was never published (ordering/config error) -> {@code
   *       ConstraintException}.
   * </ul>
   *
   * It never silently passes the child's own real value through.
   */
  private static Object resolveInheritedValue(
      PipelineContext ctx,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      String startTable,
      Object startId,
      String targetTable,
      String targetColumn,
      String columnName)
      throws IncognitoException {

    if (startId == null) {
      return null;
    } // no PK to anchor the walk -> no ancestor

    java.util.Deque<Object[]> frontier = new java.util.ArrayDeque<>();
    frontier.add(new Object[] {startTable, startId});
    java.util.Set<Object> visited = new java.util.HashSet<>();
    java.util.Set<Object> ancestorIds = new java.util.LinkedHashSet<>();

    while (!frontier.isEmpty()) {
      Object[] cur = frontier.poll();
      String table = (String) cur[0];
      Object id = cur[1];
      if (!visited.add(java.util.List.of(table, id))) {
        continue;
      } // cycle / diamond convergence guard

      if (table.equals(targetTable)) {
        ancestorIds.add(id); // reached the declared ancestor - do not climb higher
        continue;
      }
      SchemaInspector.TableMetadata m = metadataByName.get(table);
      if (m == null) {
        continue;
      }
      for (Map.Entry<String, String> fk : m.foreignKeys().entrySet()) {
        Optional<Object> parentId = ctx.cascadeStore().get(table, id, LINK_PREFIX + fk.getKey());
        if (parentId.isPresent()) {
          frontier.add(new Object[] {fk.getValue(), parentId.get()});
        }
      }
    }

    if (ancestorIds.isEmpty()) {
      return null;
    }
    if (ancestorIds.size() > 1) {
      throw new IncognitoException.ConstraintException(
          "INHERITED_ATTRIBUTE '"
              + columnName
              + "' resolves to "
              + ancestorIds.size()
              + " distinct '"
              + targetTable
              + "' rows, so there is no single value to copy. Give the column its own role"
              + " instead, such as DIRECT_ID.");
    }
    Object ancestorId = ancestorIds.iterator().next();
    return ctx.cascadeStore()
        .get(targetTable, ancestorId, targetColumn)
        .orElseThrow(() ->
            new IncognitoException.ConstraintException(
                "INHERITED_ATTRIBUTE '"
                    + columnName
                    + "': ancestor value '"
                    + targetTable
                    + '.'
                    + targetColumn
                    + "' is missing for the row it is copied from. Check that the policy"
                    + " gives '"
                    + targetTable
                    + '.'
                    + targetColumn
                    + "' a role, and that the source value is not null."));
  }

  /**
   * Length-preserving uniqueness fallback for a string {@code UNIQUE_CANDIDATE_KEY} once AlterEgo's
   * {@code unique()} retry budget is exhausted: overlays a zero-padded sequence onto the TAIL of
   * the fabricated value, keeping the exact original length so a fixed-width / CHECK constraint
   * still holds (Goal 1). Interim - full format-preserving generation is the deferred alterego
   * delegation (see PLAN).
   */
  static String uniquenessFallback(String base, long seq) {
    int n = base.length();
    if (n == 0) {
      return base;
    }
    int width = Math.min(n, 6);
    long mod = 1L;
    for (int i = 0; i < width; i++) {
      mod *= 10L;
    }
    String digits =
        String.format(java.util.Locale.ROOT, "%0" + width + "d", Math.floorMod(seq, mod));
    return base.substring(0, n - width) + digits;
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

  /**
   * Salt-keyed, shape/length-preserving fabrication: each character is replaced by a random one of
   * the same class (digit/upper/lower) drawn from AlterEgo's HMAC-SHA256 stream; other characters
   * are kept so length and format survive (helps satisfy CHECK/length constraints - Goal 1).
   *
   * <p>This is a caller-supplied strategy bound via {@code alterEgo.bind(domain, ...)}: the random
   * characters come from AlterEgo's salt-keyed stream ({@code ctx.random()}) and it inherits
   * determinism / {@code unique()} / record-coherence parity from the bind, so only the
   * character-class walk is local. Running on AlterEgo's extension API, this is not a SPEC §1.4
   * violation, and by decision it stays here (no migration to a core built-in is planned). It
   * carries <em>no</em> fictionality guarantee - unattainable for an arbitrary shape (a guarantee
   * needs a reserved space, hence a known format); that guarantee is delivered only by the typed
   * generators ({@code emailAddress()}, {@code phoneNumber()}, the identifier built-ins).
   */
  private static String fabricateShapePreserving(String input, Randomness r) {
    StringBuilder sb = new StringBuilder(input.length());
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      if (Character.isDigit(c)) {
        sb.append(r.digit());
      } else if (c >= 'A' && c <= 'Z') {
        sb.append(r.letterUpper());
      } else if (c >= 'a' && c <= 'z') {
        sb.append(r.letterLower());
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  /** Functional interface for per-column transformation logic. */
  @FunctionalInterface
  interface ColumnTransformer {
    /** Passthrough: returns the value unchanged. */
    ColumnTransformer PASSTHROUGH =
        (value, row, pk, sqlType, counter, ctx, meta, recordScope) -> value;

    Object transform(
        Object value,
        SourceRow row,
        Object sourcePk,
        int sqlType,
        AtomicLong surrogateCounter,
        PipelineContext ctx,
        SchemaInspector.TableMetadata meta,
        org.identigon.alterego.RecordScope recordScope)
        throws SQLException, IncognitoException;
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

  private static class CyclicFkException extends RuntimeException {
    final String referencedTable;
    final Object sourceFkValue;

    CyclicFkException(String referencedTable, Object sourceFkValue) {
      super(null, null, false, false); // Don't build stack trace for performance
      this.referencedTable = referencedTable;
      this.sourceFkValue = sourceFkValue;
    }
  }

  private record PendingUpdate(String colName, String refTable, Object sourceFk) {}
}
