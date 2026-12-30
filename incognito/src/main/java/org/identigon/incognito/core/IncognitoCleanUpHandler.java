package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.DialectHandler;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.TableDependencyGraph;

/**
 * Compensating transaction handler. When a pipeline fails mid-execution, this handler ensures that
 * the target database is left in a safe, consistent state (triggers/FKs enabled, sequences
 * resynchronised, partially loaded data truncated).
 */
public final class IncognitoCleanUpHandler {

  private IncognitoCleanUpHandler() {}

  private static final System.Logger LOG =
      System.getLogger(IncognitoCleanUpHandler.class.getName());

  private static final String NOT_EMPTIED =
      "The target was not emptied, so it may still hold rows from this run. Empty it before running"
          + " again.";
  private static final String NOT_RESTORED =
      "The target was emptied, but not all of its triggers, sequences and foreign keys were"
          + " restored. Recreate it from the source's schema before running again.";

  /**
   * Logs a coarse WARNING that a best-effort compensation step failed, so a target left
   * inconsistent (triggers disabled, partial data, unsynced sequences) is not silently invisible to
   * the operator. Deliberately records only the operation, table and SQLState - never the exception
   * message, which must never carry a field value (SPEC §7.3).
   */
  private static void warnCompensation(String operation, String table, SQLException e) {
    LOG.log(
        System.Logger.Level.WARNING,
        "compensation step [{0}] failed on table {1} (SQLState {2}); target may be left "
            + "inconsistent",
        operation,
        table,
        e.getSQLState());
  }

  /**
   * Compensates a failed run: re-enables triggers, truncates partially loaded tables, and resyncs
   * sequences. Best-effort - guaranteed never to throw, so it can never replace/mask the original
   * failure that triggered it (its caller is inside that failure's {@code catch} block, with no
   * surrounding try/catch of its own).
   *
   * @param context the pipeline context of the failed run
   * @return what the operator still has to put right in the target, or empty if there is nothing
   */
  public static Optional<String> compensate(PipelineContext context) {
    try {
      return doCompensate(context);
    } catch (RuntimeException | Error e) {
      // e.g. a ClassCastException from an unexpectedly-typed context attribute - never let an
      // internal compensation bug propagate and hide the real pipeline failure that called us.
      LOG.log(
          System.Logger.Level.WARNING,
          "compensation failed unexpectedly ({0}); target may be left inconsistent",
          e.getClass().getName());
      return Optional.of(NOT_EMPTIED);
    }
  }

  @SuppressWarnings("unchecked")
  private static Optional<String> doCompensate(PipelineContext context) {
    // Nothing to undo if TableTransformLoadStage never genuinely began - a failure any earlier
    // (schema discovery, the non-empty-target guard, SPEC §7.2's fail-closed checks) never wrote
    // or dropped anything. Skipping in that case matters beyond avoiding wasted work: the delete
    // loop below is unconditional per table, so running it against a target that was never
    // touched would destroy any pre-existing data that was never Incognito's to delete.
    if (!Boolean.TRUE.equals(context.attributes().get(TableTransformLoadStage.ATTR_LOAD_STARTED))) {
      return Optional.empty();
    }

    Object planObj = context.attributes().get("incognito.schema.executionPlan");
    if (planObj == null) {
      return Optional.empty();
    }
    TableDependencyGraph.TopologicalExecutionPlan plan =
        (TableDependencyGraph.TopologicalExecutionPlan) planObj;

    Map<String, SchemaInspector.TableMetadata> metadataByName = Collections.emptyMap();
    Object metaObj = context.attributes().get("incognito.schema.tableMetadata");
    if (metaObj != null) {
      // Re-build map from List
      List<SchemaInspector.TableMetadata> metaList = (List<SchemaInspector.TableMetadata>) metaObj;
      metadataByName =
          metaList.stream()
              .collect(
                  java.util.stream.Collectors.toMap(
                      SchemaInspector.TableMetadata::tableName, m -> m));
    }

    boolean emptied = true;
    boolean restored = true;
    try (SchemaConnection target = SchemaConnection.target(context)) {
      Connection targetConn = target.connection();
      DialectHandler dialect = target.dialect();

      // Clean up in reverse topological order (children before parents). The plan holds every
      // table in the schema; one that is not in the policy was never loaded, and
      // NonEmptyTargetGuardStage does not check it, so any rows it has are not ours to delete.
      List<String> tables = new ArrayList<>(plan.sequentialTableOrder());
      tables.removeIf(tableName -> context.policy().table(tableName).isEmpty());
      Collections.reverse(tables);

      for (String tableName : tables) {
        // 1. Truncate partially loaded data
        try (Statement stmt = targetConn.createStatement()) {
          // Truncate to wipe out partially loaded data
          stmt.execute("DELETE FROM " + target.table(tableName));
        } catch (SQLException e) {
          warnCompensation("truncate partially loaded data", tableName, e);
          emptied = false;
        }

        // 2. Re-enable triggers and FKs (safe to call even if they weren't disabled)
        try {
          dialect.postLoadTable(targetConn, tableName);
        } catch (SQLException e) {
          warnCompensation("re-enable triggers/FKs", tableName, e);
          restored = false;
        }

        // 3. Resync sequences
        SchemaInspector.TableMetadata meta = metadataByName.get(tableName);
        if (meta != null && !meta.primaryKeyColumns().isEmpty()) {
          try {
            dialect.resyncSequence(targetConn, tableName, meta.primaryKeyColumns().getFirst());
          } catch (SQLException e) {
            warnCompensation("resync sequence", tableName, e);
            restored = false;
          }
        }
      }

      // Recreate any FK constraints dropped for an owner-mode cyclic load (SPEC §9). The tables
      // were just emptied, so the constraints validate trivially - leaving them dropped would be
      // a silent schema regression.
      Object droppedObj = context.attributes().get(CyclicForeignKeys.ATTR_DROPPED);
      if (droppedObj instanceof List<?> droppedList && !droppedList.isEmpty()) {
        try {
          List<DialectHandler.DroppedForeignKey> dropped =
              (List<DialectHandler.DroppedForeignKey>) droppedList;
          dialect.recreateForeignKeys(targetConn, dropped);
        } catch (SQLException e) {
          warnCompensation("recreate dropped foreign keys", "(schema)", e);
          restored = false;
        }
      }
    } catch (SQLException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "compensation could not connect to the target database (SQLState {0}); no clean-up "
              + "performed",
          e.getSQLState());
      emptied = false;
    }
    if (!emptied) {
      return Optional.of(NOT_EMPTIED);
    }
    return restored ? Optional.empty() : Optional.of(NOT_RESTORED);
  }
}
