package org.identigon.incognito.engine;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Collectors;

/**
 * ANSI fallback generic dialect handler. Does not support trigger isolation or sequence resync.
 * Assumes strict topological ordering. Used for every engine but PostgreSQL, none of which is
 * supported (SPEC §9).
 */
public final class GenericDialectHandler implements DialectHandler {

  private final String schema;

  /** Creates a generic ANSI dialect handler for the connection's current schema. */
  public GenericDialectHandler() {
    this(null);
  }

  /**
   * Creates a generic ANSI dialect handler for one schema.
   *
   * @param schema the schema holding the tables, or {@code null} for the current one
   */
  public GenericDialectHandler(String schema) {
    this.schema = schema;
  }

  @Override
  public void preLoadTable(Connection targetConn, String tableName) throws SQLException {
    // No-op. Rely on topological ordering.
  }

  @Override
  public String buildInsertSql(String tableName, List<String> columns, boolean hasIdentityPk) {
    String cols = columns.stream().map(SqlIdentifiers::quote).collect(Collectors.joining(", "));
    String placeholders = columns.stream().map(c -> "?").collect(Collectors.joining(", "));
    return "INSERT INTO "
        + SqlIdentifiers.quote(schema, tableName)
        + " ("
        + cols
        + ") VALUES ("
        + placeholders
        + ")";
  }

  @Override
  public void postLoadTable(Connection targetConn, String tableName) throws SQLException {
    // No-op.
  }

  @Override
  public void resyncSequence(Connection targetConn, String tableName, String pkCol)
      throws SQLException {
    // No-op. Generic ANSI SQL has no standard way to resync sequences.
  }
}
