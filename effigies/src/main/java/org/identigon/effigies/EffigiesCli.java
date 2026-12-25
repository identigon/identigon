package org.identigon.effigies;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Command-line entry point for <b>Effigies</b> - a thin authoring and orchestration front-end above
 * <a href="https://github.com/identigon/identigon/tree/main/incognito">incognito</a>. Effigies
 * discovers a source schema, helps author (and, later, infer) the declarative anonymisation policy,
 * and drives the engine to produce the anonymised clone. The engine stays deterministic and
 * judgment-free; all inference and scaffolding lives here (ADR-0023).
 *
 * <p>The {@code discover}, {@code scaffold}, {@code validate}, and {@code run} subcommands are
 * implemented; see {@code docs/plan/README.md} for the roadmap.
 */
public final class EffigiesCli {

  private EffigiesCli() {}

  /** Exit code returned for an unknown subcommand or bad usage. */
  static final int EXIT_USAGE = 2;

  /**
   * Runs the CLI.
   *
   * @param args the command-line arguments; the first is the subcommand
   */
  public static void main(String[] args) {
    // Explicit UTF-8, not the platform default: `§`, used throughout SPEC-referencing error
    // messages (and any non-ASCII schema identifier echoed back by discover/scaffold), renders
    // as `?` under a POSIX-locale JVM default charset - common in minimal containers/CI images.
    PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
    System.exit(run(args, out, err));
  }

  /**
   * The testable core of {@link #main}: dispatches on the subcommand and returns the process exit
   * code instead of calling {@link System#exit}.
   *
   * @param args the command-line arguments
   * @param out the stream for normal output
   * @param err the stream for usage/error output
   * @return the process exit code
   */
  static int run(String[] args, PrintStream out, PrintStream err) {
    String command = args.length == 0 ? "help" : args[0];
    return switch (command) {
      case "help", "-h", "--help" -> {
        printUsage(out);
        yield 0;
      }
      case "version", "--version" -> {
        out.println("Identigon " + version());
        yield 0;
      }
      case "discover" -> {
        yield DiscoverCommand.execute(subcommandArgs(args), out, err);
      }
      case "scaffold" -> {
        yield ScaffoldCommand.execute(subcommandArgs(args), out, err);
      }
      case "validate" -> {
        yield ValidateCommand.execute(subcommandArgs(args), out, err);
      }
      case "run" -> {
        yield RunCommand.execute(subcommandArgs(args), out, err);
      }
      default -> {
        err.println("Unknown command: '" + command + "'");
        printUsage(err);
        yield EXIT_USAGE;
      }
    };
  }

  /** A subcommand's own arguments: everything after the subcommand name. */
  private static String[] subcommandArgs(String[] args) {
    return Arrays.copyOfRange(args, 1, args.length);
  }

  private static void printUsage(PrintStream w) {
    w.println(
        """
        Identigon - copy a database, replacing personal data with fictional data.

        Usage: java -jar identigon.jar <command> [options]

        Commands:
          discover    List the tables and columns of the source database. Reads no rows.
          scaffold    Write a draft policy file for you to complete. It explains itself.
          validate    Check a policy file and list what is missing. Copies nothing.
          run         Copy the source, following the policy, into a target database that
                      has the same tables but no rows.
          version     Print the version.
          help        Show this help.

        Use them in that order: discover, scaffold, edit the draft, validate, run.
        Add --help to a command to see its options.\
        """);
  }

  /** The build version from the jar manifest, or {@code "dev"} when run from the classpath. */
  private static String version() {
    String v = EffigiesCli.class.getPackage().getImplementationVersion();
    return v != null ? v : "dev";
  }
}
