package org.identigon.incognito.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Collectors;
import org.identigon.incognito.engine.SqlIdentifiers;

/**
 * The current source row, read by exact column name. JDBC matches a column label without regard to
 * case, so {@code getObject("id")} can return the value of a column named {@code "Id"}.
 *
 * @param rs the result of {@link #selectSql}, positioned on the row
 * @param columns the selected columns, in the order given to {@link #selectSql}
 */
record SourceRow(ResultSet rs, List<String> columns) {

  /** Builds the query that reads {@code columns} from {@code tableName}, in that order. */
  static String selectSql(SchemaConnection source, String tableName, List<String> columns) {
    return "SELECT "
        + columns.stream().map(SqlIdentifiers::quote).collect(Collectors.joining(", "))
        + " FROM "
        + source.table(tableName);
  }

  boolean contains(String column) {
    return columns.contains(column);
  }

  Object value(String column) throws SQLException {
    int index = columns.indexOf(column);
    if (index < 0) {
      throw new SQLException("Column '" + column + "' is not read from the source");
    }
    return rs.getObject(index + 1);
  }
}
