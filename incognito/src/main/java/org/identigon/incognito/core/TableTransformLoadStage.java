package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.engine.DialectHandler;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.TableDependencyGraph;
import org.identigon.incognito.policy.AnonymisationPolicy;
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

    TargetTablesCheck.requireTargetSchema(context);
    TargetTablesCheck.requireMatchingTables(context, allMetadata);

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

    // Which (table, column) values are the SOURCE of some INHERITED_ATTRIBUTE elsewhere? Parents
    // must publish exactly these to the cascade store so descendants can inherit the fabricated
    // value (SPEC §6.1). Empty when no policy uses INHERITED_ATTRIBUTE - the common, zero-overhead
    // path.
    Set<String> publishTargets = InheritedAttributeTransformers.computePublishTargets(policy);

    List<DialectHandler.DroppedForeignKey> droppedForeignKeys =
        CyclicForeignKeys.dropIfNeeded(context, plan.cyclicTablesToUpdatePass2());

    long totalRows = 0;
    Map<String, Long> rowsPerTable = new LinkedHashMap<>();
    List<BulkDatabaseLoadStage.DeferredUpdate> deferredUpdates = new ArrayList<>();

    for (String tableName : plan.sequentialTableOrder()) {
      SchemaInspector.TableMetadata tableMeta = metadataByName.get(tableName);
      Optional<TablePolicy> tablePolicy = policy.table(tableName);
      if (tableMeta == null || tablePolicy.isEmpty()) {
        continue; // not in the policy
      }
      RowTransformer transformer =
          new RowTransformer(
              context,
              tableMeta,
              tablePolicy.get(),
              metadataByName,
              publishTargets,
              plan.cyclicTablesToUpdatePass2(),
              deferredUpdates);
      long rowCount = processTable(context, tableMeta, transformer);
      totalRows += rowCount;
      rowsPerTable.put(tableName, rowCount);
    }

    // Pass 2: resolve deferred cyclic FKs
    BulkDatabaseLoadStage.resolveDeferredCyclicFKs(context, deferredUpdates);
    CyclicForeignKeys.recreate(context, droppedForeignKeys);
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

  /** Copies one table: reads its rows, transforms each one and writes it, in one transaction. */
  private static long processTable(
      PipelineContext context,
      SchemaInspector.TableMetadata tableMeta,
      RowTransformer transformer) {
    String tableName = tableMeta.tableName();
    List<String> columns = transformer.columns();
    if (columns.isEmpty()) {
      return 0;
    }

    // OVERRIDING SYSTEM VALUE is required for identity PKs and errors on a non-identity PK,
    // so key strictly off the identity flag from the schema inspector.
    String pkColumn =
        tableMeta.primaryKeyColumns().isEmpty() ? null : tableMeta.primaryKeyColumns().getFirst();
    boolean hasIdentityPk = pkColumn != null && tableMeta.identityColumns().contains(pkColumn);

    try (SchemaConnection source = SchemaConnection.source(context);
        SchemaConnection target = SchemaConnection.target(context)) {
      source.connection().setAutoCommit(false);
      target.connection().setAutoCommit(false);

      long rowCount;
      try (Statement stmt = source.connection().createStatement()) {
        stmt.setFetchSize(FETCH_SIZE);
        try (ResultSet rs = stmt.executeQuery(SourceRow.selectSql(source, tableName, columns));
            BulkDatabaseLoadStage loader =
                new BulkDatabaseLoadStage(
                    target.dialect(),
                    target.connection(),
                    tableName,
                    columns,
                    hasIdentityPk,
                    pkColumn)) {
          ResultSetMetaData types = rs.getMetaData();
          SourceRow row = new SourceRow(rs, columns);
          Object[] newRow = new Object[columns.size()];
          while (rs.next()) {
            transformer.transform(row, types, newRow);
            loader.insertRow(newRow);
          }
          rowCount = loader.getRowCount();
        }
      }

      target.connection().commit();
      return rowCount;
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException("Error processing table '" + tableName + "'", e);
    }
  }
}
