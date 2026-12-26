package org.identigon.effigies;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.core.SchemaDiscoveryStage;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.YamlPolicyParser;

/**
 * Checks a policy against a source schema with no target connection and no data movement - {@code
 * SchemaDiscoveryStage}'s fail-closed diagnostics (the tool's best, per SPEC §7.2) reachable
 * without committing to a full {@code run}. Useful while authoring, and as a CI pre-flight check
 * for a policy going stale after a schema migration.
 */
class ValidateCommand {
  private static final String USAGE =
      "Usage: validate --source-url <url> --source-user <user> [--policy <file>]";

  static int execute(String[] args, PrintStream out, PrintStream err) {
    if (CliArgs.hasHelpFlag(args)) {
      out.println(USAGE);
      return 0;
    }

    CliArgs.Parsed parsed;
    try {
      parsed = CliArgs.parse(args, Set.of("--source-url", "--source-user", "--policy"), Set.of());
    } catch (CliArgs.UsageException e) {
      err.println("Error: " + e.getMessage());
      err.println(USAGE);
      return EffigiesCli.EXIT_USAGE;
    }
    String url = parsed.value("--source-url").orElse(null);
    String user = parsed.value("--source-user").orElse(null);
    String policyFile = parsed.value("--policy").orElse("./policy.yaml");
    if (url == null || user == null) {
      err.println(USAGE);
      return EffigiesCli.EXIT_USAGE;
    }

    String password = System.getenv("IDENTIGON_SOURCE_PASSWORD");
    if (password == null) {
      err.println("Error: IDENTIGON_SOURCE_PASSWORD environment variable is not set.");
      return EffigiesCli.EXIT_USAGE;
    }

    Path policyPath = Paths.get(policyFile);
    if (!Files.exists(policyPath)) {
      err.println("Error: policy file not found: " + policyFile);
      return 1;
    }

    return run(new SimpleDataSource(url, user, password), policyPath, out, err);
  }

  /**
   * The testable core: given an already-resolved {@link DataSource} and policy file, inspects the
   * source schema and validates the policy against it - no target connection, no data read. Split
   * out from {@link #execute} so tests can exercise it directly without needing to fake environment
   * variables.
   */
  static int run(DataSource sourceDs, Path policyPath, PrintStream out, PrintStream err) {
    try {
      AnonymisationPolicy policy =
          new YamlPolicyParser(warning -> out.println("Warning: " + warning)).parse(policyPath);
      SchemaInspector.Discovery discovery =
          new SchemaInspector().discover(sourceDs, policy.schema());
      List<SchemaInspector.TableMetadata> tables = discovery.tables();
      // Return value is per-table auto-infer suggestions, always empty on success (SPEC §7.2:
      // an unclassified column always fails closed) - nothing to do with it here but let the
      // ConfigException through on failure.
      new SchemaDiscoveryStage().validate(tables, policy);

      Set<String> discovered =
          tables.stream()
              .map(SchemaInspector.TableMetadata::tableName)
              .collect(Collectors.toCollection(LinkedHashSet::new));
      Set<String> declared = policy.tables().keySet();
      List<String> notCloned = discovered.stream().filter(t -> !declared.contains(t)).toList();
      List<String> notFound = declared.stream().filter(t -> !discovered.contains(t)).toList();

      out.println(
          "Policy is valid: it covers "
              + (discovered.size() - notCloned.size())
              + " of "
              + discovered.size()
              + " discovered table(s).");
      if (!notCloned.isEmpty()) {
        out.println(
            "Warning: not in the policy, so their rows will not be copied: "
                + String.join(", ", notCloned));
      }
      if (!notFound.isEmpty()) {
        out.println(
            "Warning: in the policy but not in the source schema: " + String.join(", ", notFound));
      }
      discovery
          .otherTables()
          .ifPresent(others -> out.println(SchemaDiscoveryStage.OTHER_SCHEMAS_WARNING + others));
      return 0;
    } catch (IncognitoException.ConfigException e) {
      err.println("Error: " + e.getMessage() + CliErrors.causesOnly(e));
      return 1;
    } catch (Exception e) {
      err.println("Error: " + CliErrors.causeChain(e));
      return 1;
    }
  }
}
