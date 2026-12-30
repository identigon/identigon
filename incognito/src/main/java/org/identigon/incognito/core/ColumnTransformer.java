package org.identigon.incognito.core;

import java.sql.SQLException;
import org.identigon.incognito.api.IncognitoException;

/** Functional interface for per-column transformation logic. */
@FunctionalInterface
interface ColumnTransformer {
  /** Passthrough: returns the value unchanged. */
  ColumnTransformer PASSTHROUGH = (value, sqlType, row) -> value;

  Object transform(Object value, int sqlType, RowContext row)
      throws SQLException, IncognitoException;
}
