package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.StructuralUniquenessMode;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;

/**
 * The one source connection a run reads from, in a transaction that sees the source as it was at
 * one moment (SPEC §1.3, ADR-0040). {@link SchemaDiscoveryStage} opens it, every later read of the
 * source uses it through {@link SchemaConnection#source}, and the pipeline releases it.
 *
 * @param connection the connection, inside its transaction
 * @param schema the schema the run reads
 * @param autoCommit the connection's own auto-commit setting, restored on release
 * @param readOnly the connection's own read-only setting, restored on release
 * @param isolation the connection's own isolation level, restored on release
 */
record SourceSnapshot(
    Connection connection, String schema, boolean autoCommit, boolean readOnly, int isolation) {

  private static final System.Logger LOG = System.getLogger(SourceSnapshot.class.getName());

  private static final String ATTR_SNAPSHOT = "incognito.sourceSnapshot";

  /** The run's snapshot, or empty if the source's dialect does not provide one. */
  static Optional<SourceSnapshot> of(PipelineContext context) {
    return Optional.ofNullable((SourceSnapshot) context.attributes().get(ATTR_SNAPSHOT));
  }

  /**
   * Starts the run's snapshot, if the source's dialect provides one, and inspects the schema.
   *
   * <p>The tables are locked before the snapshot starts, and which ones to lock is only known from
   * the schema. It is therefore inspected twice, and the inspection made under the locks is the one
   * returned: it describes the tables as they stay until the run ends.
   */
  static SchemaInspector.Discovery begin(PipelineContext context, SchemaInspector inspector) {
    String requestedSchema = context.policy().schema();
    SchemaInspector.Discovery before = inspector.discover(context.source(), requestedSchema);
    try {
      SchemaConnection source = SchemaConnection.source(context);
      Connection connection = source.connection();
      // Recorded before the transaction starts, so that the pipeline releases it after a failure.
      context
          .attributes()
          .put(
              ATTR_SNAPSHOT,
              new SourceSnapshot(
                  connection,
                  source.schema(),
                  connection.getAutoCommit(),
                  connection.isReadOnly(),
                  connection.getTransactionIsolation()));
      // Ends any transaction that reading the settings began, so that the locks come first.
      connection.setAutoCommit(true);
      if (source.dialect().beginSnapshot(connection, tablesRead(before, context.policy()))) {
        return inspector.discover(connection, requestedSchema);
      }
      release(context);
      return before;
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException(
          "Failed to lock the source's tables and read them as they are at one moment", e);
    }
  }

  /**
   * The tables a run reads: those in the policy, and with {@code structuralUniqueness: REPORT} also
   * those with a foreign key to one of them, whose rows are counted.
   */
  private static List<String> tablesRead(
      SchemaInspector.Discovery discovery, AnonymisationPolicy policy) {
    boolean countsChildren = policy.structuralUniqueness() == StructuralUniquenessMode.REPORT;
    List<String> tables = new ArrayList<>();
    for (SchemaInspector.TableMetadata table : discovery.tables()) {
      if (policy.table(table.tableName()).isPresent()
          || (countsChildren
              && table.foreignKeys().values().stream()
                  .anyMatch(parent -> policy.table(parent).isPresent()))) {
        tables.add(table.tableName());
      }
    }
    return tables;
  }

  /** Ends the run's snapshot, if it has one, releasing its locks and closing the connection. */
  static void release(PipelineContext context) {
    if (!(context.attributes().remove(ATTR_SNAPSHOT) instanceof SourceSnapshot snapshot)) {
      return;
    }
    try (Connection connection = snapshot.connection()) {
      if (!connection.getAutoCommit()) {
        connection.rollback();
      }
      // A pool can hand the connection to someone else, so leave it as it was found.
      connection.setAutoCommit(snapshot.autoCommit());
      connection.setReadOnly(snapshot.readOnly());
      connection.setTransactionIsolation(snapshot.isolation());
    } catch (SQLException e) {
      // The clone does not depend on this: the database ends the transaction with the connection.
      LOG.log(
          System.Logger.Level.DEBUG,
          "could not release the source connection cleanly (SQLState {0})",
          e.getSQLState());
    }
  }
}
