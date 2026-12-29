package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import javax.sql.DataSource;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.DialectHandler;
import org.identigon.incognito.engine.GenericDialectHandler;
import org.identigon.incognito.engine.PostgresDialectHandler;
import org.identigon.incognito.engine.SqlIdentifiers;
import org.identigon.incognito.policy.AnonymisationPolicy;

/**
 * A connection together with the one schema the run uses on it. Every table name put into SQL comes
 * from {@link #table}, so the connection's {@code search_path} never decides which table is read or
 * written (SPEC §9).
 *
 * @param connection the open connection
 * @param schema the policy's {@code schema}, or the connection's current schema if it names none;
 *     {@code null} on a database without schemas
 * @param shared whether the connection belongs to the run's {@link SourceSnapshot}, so that {@link
 *     #close} leaves it open for the next reader
 */
record SchemaConnection(Connection connection, String schema, boolean shared)
    implements AutoCloseable {

  /** The run's {@link SourceSnapshot} if it has one, or else a new connection to the source. */
  static SchemaConnection source(PipelineContext context) throws SQLException {
    SourceSnapshot snapshot = SourceSnapshot.of(context).orElse(null);
    if (snapshot != null) {
      return new SchemaConnection(snapshot.connection(), snapshot.schema(), true);
    }
    return open(context.source(), context.policy());
  }

  /** Connects to the target database. */
  static SchemaConnection target(PipelineContext context) throws SQLException {
    return open(context.target(), context.policy());
  }

  private static SchemaConnection open(DataSource dataSource, AnonymisationPolicy policy)
      throws SQLException {
    Connection connection = dataSource.getConnection();
    try {
      String declared = policy == null ? null : policy.schema();
      return new SchemaConnection(
          connection, declared != null ? declared : connection.getSchema(), false);
    } catch (SQLException e) {
      try {
        connection.close();
      } catch (SQLException closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  /** The quoted, schema-qualified name of a table in this connection's schema. */
  String table(String tableName) {
    return SqlIdentifiers.quote(schema, tableName);
  }

  Statement createStatement() throws SQLException {
    return connection.createStatement();
  }

  PreparedStatement prepareStatement(String sql) throws SQLException {
    return connection.prepareStatement(sql);
  }

  /** The load mechanics for this database, acting on this connection's schema. */
  DialectHandler dialect() throws SQLException {
    String product = connection.getMetaData().getDatabaseProductName();
    if (product != null && product.toLowerCase(Locale.ROOT).contains("postgresql")) {
      return new PostgresDialectHandler(schema);
    }
    return new GenericDialectHandler(schema);
  }

  @Override
  public void close() throws SQLException {
    if (!shared) {
      connection.close();
    }
  }
}
