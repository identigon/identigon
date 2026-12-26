package org.identigon.incognito.engine;

/** Quotes the table and column names that Incognito puts into SQL. */
public final class SqlIdentifiers {

  private SqlIdentifiers() {}

  /**
   * Double-quotes an identifier, the ANSI delimited form, so the database uses the catalog name
   * exactly as it is. Unquoted, a mixed-case name is folded to another case and a reserved word is
   * a syntax error.
   *
   * @param identifier the table or column name, as the catalog reports it
   * @return the quoted identifier, with any embedded double quote doubled
   */
  public static String quote(String identifier) {
    return '"' + identifier.replace("\"", "\"\"") + '"';
  }
}
