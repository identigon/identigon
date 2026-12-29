package org.identigon.incognito.engine;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * PostgreSQL-specific dialect handler. Implements trigger isolation using session_replication_role
 * or ALTER TABLE DISABLE TRIGGER USER.
 */
public final class PostgresDialectHandler implements DialectHandler {

  private static final System.Logger LOG = System.getLogger(PostgresDialectHandler.class.getName());

  private final String schema;

  /** Creates a PostgreSQL dialect handler for the connection's current schema. */
  public PostgresDialectHandler() {
    this(null);
  }

  /**
   * Creates a PostgreSQL dialect handler for one schema.
   *
   * @param schema the schema holding the tables, or {@code null} for the current one
   */
  public PostgresDialectHandler(String schema) {
    this.schema = schema;
  }

  /**
   * PostgreSQL SQLSTATE for "insufficient privilege" - the specific, expected non-superuser
   * failure.
   */
  private static final String SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";

  @Override
  public boolean beginSnapshot(Connection sourceConn, List<String> tables) throws SQLException {
    sourceConn.setReadOnly(true);
    sourceConn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
    sourceConn.setAutoCommit(false);
    if (!tables.isEmpty()) {
      // Must be the first statement. The snapshot starts at the first query, and a table rewritten
      // after that but before it is read would look empty (ADR-0040). Writers are not blocked.
      try (Statement stmt = sourceConn.createStatement()) {
        stmt.execute(
            "LOCK TABLE "
                + tables.stream()
                    .map(table -> SqlIdentifiers.quote(schema, table))
                    .collect(Collectors.joining(", "))
                + " IN ACCESS SHARE MODE");
      }
    }
    return true;
  }

  @Override
  public void preLoadTable(Connection targetConn, String tableName) throws SQLException {
    try (Statement stmt = targetConn.createStatement()) {
      // Attempt to use superuser session_replication_role for fast trigger/FK suppression
      stmt.execute("SET session_replication_role = 'replica'");
    } catch (SQLException e) {
      // Non-superuser: the failed SET aborts the current transaction, so roll it back before the
      // owner-mode fallback (safe - preLoadTable runs before any inserts). FK enforcement is then
      // handled separately by dropping the cyclic FK constraints (§9); this only disables triggers.
      if (!targetConn.getAutoCommit()) {
        targetConn.rollback();
      }
      // Only fall back for the specific "insufficient privilege" failure a non-superuser gets.
      // Any other SQLState (a dead connection, an unrelated error) is a genuinely different
      // problem that owner-mode DISABLE TRIGGER cannot fix - reinterpreting it as "must be
      // non-superuser" would hide the real cause, so rethrow it unchanged instead.
      if (!SQLSTATE_INSUFFICIENT_PRIVILEGE.equals(e.getSQLState())) {
        throw e;
      }
      LOG.log(
          System.Logger.Level.DEBUG,
          "session_replication_role unavailable (SQLState {0}); falling back to owner-mode DISABLE "
              + "TRIGGER on {1}",
          e.getSQLState(),
          tableName);
      try (Statement stmt = targetConn.createStatement()) {
        stmt.execute(
            "ALTER TABLE " + SqlIdentifiers.quote(schema, tableName) + " DISABLE TRIGGER USER");
      } catch (SQLException fallbackFailure) {
        // Keep the original cause visible rather than letting the fallback's own failure
        // silently replace it - whoever debugs this needs both.
        fallbackFailure.addSuppressed(e);
        throw fallbackFailure;
      }
    }
  }

  @Override
  public String buildInsertSql(String tableName, List<String> columns, boolean hasIdentityPk) {
    String cols = columns.stream().map(SqlIdentifiers::quote).collect(Collectors.joining(", "));
    String placeholders = columns.stream().map(c -> "?").collect(Collectors.joining(", "));
    return "INSERT INTO "
        + SqlIdentifiers.quote(schema, tableName)
        + " ("
        + cols
        + ") "
        + (hasIdentityPk ? "OVERRIDING SYSTEM VALUE " : "")
        + "VALUES ("
        + placeholders
        + ")";
  }

  @Override
  public void bindValue(PreparedStatement stmt, int index, Object value) throws SQLException {
    // Bind String values as 'unknown' (Types.OTHER) so PostgreSQL casts them to the column's
    // actual type - the way a string literal does. This lets a kept enum / user-type value
    // (e.g. an mpaa_rating) round-trip, where a plain varchar bind fails with a type mismatch.
    if (value instanceof String) {
      stmt.setObject(index, value, Types.OTHER);
    } else {
      stmt.setObject(index, value);
    }
  }

  @Override
  public void postLoadTable(Connection targetConn, String tableName) throws SQLException {
    // Safe to call even if we didn't disable triggers this way, to ensure they are enabled
    try (Statement stmt = targetConn.createStatement()) {
      stmt.execute(
          "ALTER TABLE " + SqlIdentifiers.quote(schema, tableName) + " ENABLE TRIGGER USER");
    } catch (SQLException e) {
      // Often benign: on the superuser session_replication_role path triggers were never disabled
      // via ALTER TABLE, so re-enabling can fail harmlessly. Surface at DEBUG for diagnosis only.
      LOG.log(
          System.Logger.Level.DEBUG,
          "ENABLE TRIGGER USER failed on {0} (SQLState {1}); usually benign after "
              + "session_replication_role",
          tableName,
          e.getSQLState());
    }
  }

  @Override
  public boolean canDeferCyclicForeignKeys(Connection targetConn) throws SQLException {
    // session_replication_role='replica' (the only way to suppress FK enforcement without
    // dropping constraints) requires a superuser role.
    try (Statement stmt = targetConn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT current_setting('is_superuser')")) {
      return rs.next() && "on".equalsIgnoreCase(rs.getString(1));
    }
  }

  @Override
  public void resyncSequence(Connection targetConn, String tableName, String pkCol)
      throws SQLException {
    try (Statement stmt = targetConn.createStatement()) {
      // pg_get_serial_sequence's two arguments are NOT symmetric (not clearly documented, but
      // observed): the table argument's *content* is parsed the same way an
      // identifier would be -- an unquoted name inside the string gets folded to lowercase, so
      // a case-sensitive/reserved-word table name needs the double-quotes embedded in the
      // literal's content (quoteLiteral(quote(...))). The column argument, by contrast, is
      // compared directly against the catalog's stored name -- quoting it makes Postgres look
      // for a column literally named `"Id"`, quote characters included, which doesn't exist.
      try (ResultSet rs =
          stmt.executeQuery(
              "SELECT pg_get_serial_sequence("
                  + quoteLiteral(SqlIdentifiers.quote(schema, tableName))
                  + ", "
                  + quoteLiteral(pkCol)
                  + ")")) {
        if (rs.next()) {
          String seqName = rs.getString(1);
          if (seqName != null) {
            // setval's first argument is also a text literal (cast to regclass); the
            // nested SELECT's MAX(...)/FROM ... are raw identifier usage and need
            // SqlIdentifiers.quote instead.
            stmt.execute(
                "SELECT setval("
                    + quoteLiteral(seqName)
                    + ", "
                    + "(SELECT COALESCE(MAX("
                    + SqlIdentifiers.quote(pkCol)
                    + "), 1) FROM "
                    + SqlIdentifiers.quote(schema, tableName)
                    + "))");
          }
        }
      }
    }
  }

  @Override
  public List<DroppedForeignKey> dropForeignKeysReferencing(
      Connection targetConn, Set<String> cyclicParentTables) throws SQLException {
    if (cyclicParentTables.isEmpty()) {
      return List.of();
    }

    // Capture the FK constraints whose referenced (parent) table is cyclic, with their exact
    // definitions (pg_get_constraintdef), so they can be recreated verbatim after the load. Both
    // tables must be in the schema being loaded: a same-named table elsewhere is not ours to alter,
    // and a foreign key from another schema cannot be violated by adding rows to its parent.
    List<DroppedForeignKey> captured = new ArrayList<>();
    String query =
        "SELECT child.relname AS child_table, con.conname AS name, "
            + "pg_get_constraintdef(con.oid) AS def, parent.relname AS parent_table "
            + "FROM pg_constraint con "
            + "JOIN pg_class child ON child.oid = con.conrelid "
            + "JOIN pg_class parent ON parent.oid = con.confrelid "
            + "JOIN pg_namespace n ON n.oid = child.relnamespace AND n.oid = parent.relnamespace "
            + "WHERE con.contype = 'f' AND n.nspname = COALESCE(?, current_schema())";
    try (PreparedStatement stmt = targetConn.prepareStatement(query)) {
      stmt.setString(1, schema);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          if (cyclicParentTables.contains(rs.getString("parent_table"))) {
            captured.add(
                new DroppedForeignKey(
                    rs.getString("child_table"), rs.getString("name"), rs.getString("def")));
          }
        }
      }
    }
    // Drop atomically (PostgreSQL has transactional DDL): a partial failure must leave every
    // constraint in place so nothing is silently lost.
    runInTransaction(
        targetConn,
        stmt -> {
          for (DroppedForeignKey fk : captured) {
            stmt.execute(
                "ALTER TABLE "
                    + SqlIdentifiers.quote(schema, fk.tableName())
                    + " DROP CONSTRAINT "
                    + SqlIdentifiers.quote(fk.constraintName()));
          }
        });
    return captured;
  }

  @Override
  public void recreateForeignKeys(Connection targetConn, List<DroppedForeignKey> dropped)
      throws SQLException {
    runInTransaction(
        targetConn,
        stmt -> {
          for (DroppedForeignKey fk : dropped) {
            stmt.execute(
                "ALTER TABLE "
                    + SqlIdentifiers.quote(schema, fk.tableName())
                    + " ADD CONSTRAINT "
                    + SqlIdentifiers.quote(fk.constraintName())
                    + " "
                    + fk.definition());
          }
        });
  }

  /**
   * Runs {@code work} as one all-or-nothing DDL transaction, restoring the prior auto-commit mode.
   */
  private static void runInTransaction(Connection conn, SqlWork work) throws SQLException {
    boolean prevAutoCommit = conn.getAutoCommit();
    conn.setAutoCommit(false);
    try (Statement stmt = conn.createStatement()) {
      work.run(stmt);
      conn.commit();
    } catch (SQLException e) {
      conn.rollback();
      throw e;
    } finally {
      conn.setAutoCommit(prevAutoCommit);
    }
  }

  @FunctionalInterface
  private interface SqlWork {
    void run(Statement stmt) throws SQLException;
  }

  /** Single-quotes an SQL string literal (e.g. a text argument to a system function). */
  private static String quoteLiteral(String literal) {
    return "'" + literal.replace("'", "''") + "'";
  }
}
