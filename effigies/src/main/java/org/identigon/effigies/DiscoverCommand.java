package org.identigon.effigies;

import java.io.PrintStream;
import java.util.Set;
import javax.sql.DataSource;
import org.identigon.incognito.engine.SchemaInspector;

class DiscoverCommand {
  private static final String USAGE =
      "Usage: discover --source-url <url> --source-user <user> [--schema <name>]";

  static int execute(String[] args, PrintStream out, PrintStream err) {
    if (CliArgs.hasHelpFlag(args)) {
      out.println(USAGE);
      return 0;
    }

    CliArgs.Parsed parsed;
    try {
      parsed = CliArgs.parse(args, Set.of("--source-url", "--source-user", "--schema"), Set.of());
    } catch (CliArgs.UsageException e) {
      err.println("Error: " + e.getMessage());
      err.println(USAGE);
      return EffigiesCli.EXIT_USAGE;
    }
    String url = parsed.value("--source-url").orElse(null);
    String user = parsed.value("--source-user").orElse(null);
    if (url == null || user == null) {
      err.println(USAGE);
      return EffigiesCli.EXIT_USAGE;
    }

    String password = System.getenv("IDENTIGON_SOURCE_PASSWORD");
    if (password == null) {
      err.println("Error: IDENTIGON_SOURCE_PASSWORD environment variable is not set.");
      return EffigiesCli.EXIT_USAGE;
    }

    return run(
        new SimpleDataSource(url, user, password), parsed.value("--schema").orElse(null), out, err);
  }

  /**
   * The testable core: given an already-resolved {@link DataSource}, inspects and prints its
   * schema. Split out from {@link #execute} so tests can exercise it directly against a real
   * database without needing to fake environment variables. {@code schema} is {@code null} for the
   * connection's current schema.
   */
  static int run(DataSource dataSource, String schema, PrintStream out, PrintStream err) {
    SchemaInspector inspector = new SchemaInspector();
    try {
      SchemaInspector.Discovery discovery = inspector.discover(dataSource, schema);
      out.println(
          "(Types shown are JDBC's own names, not necessarily the database's - e.g."
              + " PostgreSQL's BOOLEAN reports here as BIT, and TEXT as VARCHAR.)");
      out.println();
      if (discovery.schema() != null) {
        out.println("Schema: " + discovery.schema());
        out.println();
      }
      for (SchemaInspector.TableMetadata table : discovery.tables()) {
        out.println("Table: " + table.tableName());
        for (String col : table.columns()) {
          out.println("  " + col + " (" + ColumnMetadataFormatter.format(table, col) + ")");
        }
        out.println();
      }
      discovery
          .otherTables()
          .ifPresent(tables ->
              out.println(
                  "Not shown, because they are in other schemas: "
                      + tables
                      + ". Use --schema <name> to choose a schema."));
      return 0;
    } catch (Exception e) {
      err.println("Error: " + CliErrors.causeChain(e));
      return 1;
    }
  }
}
