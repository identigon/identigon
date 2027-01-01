# Effigies - Specification

Effigies is a command-line application that **authors and orchestrates** an
[incognito](../../incognito) anonymisation run. It discovers a source schema, helps produce the
declarative policy that incognito consumes, and drives the engine to create the anonymised clone.
Effigies performs **no** value substitution and **no** relational orchestration itself - those
belong to incognito (and, beneath it, alterego).

This document is the authoritative behavioural contract. Where the code and this document disagree,
this document is intended to win - flag the gap rather than encode new behaviour. It is a skeleton
and will grow as the work in `docs/plan/README.md` lands.

---

## 1. Purpose & boundary

Effigies exists so that using incognito does not require hand-writing Java. It turns "here is a
production database" into "here is a reviewed `policy.yaml`, and here is the anonymised clone lib-
incognito produced from it."

The engine below Effigies stays **deterministic and model-free**. All judgment - inferring what a
column is, scaffolding a starting policy, packaging a schema for an agent to reason about - lives in
Effigies. The reasoning for this split is in
[ADR-0023](../decisions/0023-authoring-above-the-engine.md).

## 2. Hard invariants - never violate

These are the properties that make Effigies safe to point at a production database. They mirror and
respect incognito's own contract.

1. **Metadata only, never data.** Discovery and every artefact Effigies emits carry schema
   _metadata_ - table/column names, SQL types, the primary-/foreign-key graph, unique constraints.
   Effigies must **never** `SELECT` row values into a file, a log, or an artefact handed to a human
   or an agent. Authoring reasons about the schema, not the data. Its error output follows suit: it
   connects to PostgreSQL with the driver's `logServerErrorDetail` turned off, so a database error
   cannot quote row values onto the terminal.
2. **Fail-closed is preserved.** Effigies **suggests** roles; it never assigns one. A scaffolded
   policy leaves every column to be classified, and an unclassified column still aborts the
   incognito run (that engine's fail-closed contract). Effigies must not emit a "runnable" policy
   that silently defaults a column to a pass-through role.
3. **No model in the engine path.** Inference (heuristic or agent-driven) is authoring and produces
   a _draft_. The anonymisation run is a plain, reproducible incognito execution with no model call
   in it. The `policy.yaml` is the durable, reviewable artefact.
4. **Secrets stay out of the config.** A `policy.yaml` is meant to be reviewed and checked in.
   Database credentials and any fixed/`persistent` salt bytes are **secret material** and are
   supplied out-of-band (environment / secrets manager / flag), never written into the policy or any
   committed file.

## 3. Commands (intended contract)

The CLI is `java -jar identigon.jar <command> [options]`. `discover`, `scaffold`, `validate`, `run`,
`version`, and `help` are implemented; a bad or unknown invocation returns exit code 2. Every
subcommand also recognises `--help`/`-h` anywhere in its own arguments, printing its usage line and
exiting `0`. Subcommand arguments are parsed strictly: an unrecognised option, a stray positional
argument, an option given twice, or a value option with no value is bad usage (exit `2`, naming the
offending argument) - never silently ignored, so a mistyped `--polcy` cannot fall back to the
default policy file.

- **`discover`** - inspect a source database and describe its schema (metadata only). Produces a
  human-readable summary and a machine-readable form for the later phases. Requires read access to
  the source's catalog; reads no row data. Reported column types are JDBC's own names
  (`java.sql.JDBCType`), not necessarily the database's own - e.g. PostgreSQL's `BOOLEAN` reports as
  `BIT`, and `TEXT` as `VARCHAR` - still a reliable input for choosing a strategy, just not
  identical to what the DDL says. Describes one schema: the one given by `--schema`, or the
  connection's current one. Names the tables found in other schemas.
- **`scaffold`** - emit a starter `policy.yaml`: every discovered column listed, discovered metadata
  as comments (including the same JDBC type names `discover` reports), **every column left
  unclassified** (fail-closed). A draft, not a runnable config. The file opens with what to do next
  and an explanation of every usable role, the settings it needs and the values each one accepts.
  Where a key constraint or the column's name suggests a role, the settings that role needs are
  listed blank, each with a suggested value and the reason beside it; accepting every suggestion
  gives settings `validate` accepts. A column with no suggestion says it needs a decision. On
  success `scaffold` prints how many columns have a suggestion, how many do not, and the `validate`
  command to run next. Every table and column name loads back as exactly its own text: a name YAML
  would otherwise read as a boolean, number or null (`on`, `yes`, `2024`), or could not parse
  (`a:b`), is written double-quoted. Covers one schema, chosen as for `discover`, writes it as the
  policy's `schema` setting (incognito spec §6), and names the tables found in other schemas. A
  foreign key into another schema is marked as needing a decision. Refuses to overwrite an existing
  output file unless `--force` is given.
- **`validate`** - check a `policy.yaml` against a source schema: the same fail-closed diagnostics
  `run` would raise, without a target connection or any data movement. Requires only source
  connection details (`--source-url`, `--source-user`, `IDENTIGON_SOURCE_PASSWORD`) - cheaper to
  iterate against while authoring, and usable as a CI pre-flight check for a policy going stale
  after a schema migration. On success it reports how many of the discovered tables the policy
  covers, and names every discovered table the policy leaves out (its rows are not copied) and every
  policy table the schema does not have. Neither changes the exit code: leaving a table out is a
  supported choice. Like `run`, it also names the tables in other schemas, which are not copied, and
  warns about deprecated value names (incognito spec §6).
- **`run`** - execute incognito against a finished `policy.yaml` plus source/target connection
  details, producing the clone and surfacing the DPIA report (JSON / HTML / Markdown). The policy
  declares the salt **mode**; the salt **bytes** for fixed-salt modes come from out-of-band input.
  Refuses to start if any target table it would load into already has rows - a failed run's
  compensation deletes existing rows during clean-up, not only the ones this run itself inserted -
  unless `--force` is given. If the copy fails verification, `run` prints the failures on standard
  error and exits `1`. It still writes the report, and leaves the rows in the target for inspection.
  An interrupted run cannot be resumed (incognito spec §8.1). Before connecting to either database,
  `run` renames any `dpia-report.*` from an earlier run to `dpia-report.previous.*`, replacing any
  already there. A `dpia-report.*` therefore always describes the latest run, and a run that did not
  finish leaves none. If an earlier report cannot be renamed, `run` exits `1` without connecting. If
  the target is loaded but any DPIA artefact cannot be written, `run` reports the failure on
  standard error and exits `1`: a clone without its accountability record is not a successful run.
  Like `validate`, it names the tables that only the policy or only the source schema has.
- **`version`**, **`help`** - self-explanatory.

Exit codes: `0` success; `1` the command failed, or the copy failed verification; `2` unknown
command / bad usage; `3` a declared-but-unimplemented command. (These will be refined as commands
are implemented.)

## 4. Salt & reproducibility (delegated, surfaced)

Reproducibility is incognito's salt-mode choice, not a property of Effigies. A **deterministic
policy does not imply reproducible output** - the salt mode controls that, and the default
(ephemeral) is deliberately non-repeatable because it is the stronger anonymity posture:

- `ephemeral` (default) - fresh random salt per run; output differs each run; irreversible,
  unlinkable.
- `persistent` - a fixed reused salt; repeatable and linkable, but forfeits irreversibility.
- `reproducible` - fixed salt + seed; byte-for-byte reproducible, for test fixtures.

Effigies lets the policy declare the **mode** and injects the secret salt **bytes** (for the
fixed-salt modes) from out-of-band input (§2.4). Whichever mode is chosen, incognito's DPIA report
discloses it, so a reviewer can weigh the anonymity claim.

`run` reads those bytes from `IDENTIGON_SALT`. The case of a prefix does not matter:

| Value               | Salt bytes                                              |
| ------------------- | ------------------------------------------------------- |
| `hex:<digits>`      | The bytes that the hexadecimal digits encode            |
| `base64:<text>`     | The bytes that the standard base64 text encodes         |
| `passphrase:<text>` | None: refused, because the prefix is reserved           |
| Anything else       | The value's own UTF-8 bytes, with a warning on each run |

The salt must be at least 16 bytes after decoding, and 32 random bytes are recommended. The warning
is there because a guessable salt can be found by trial: the same salt gives the same values, so
anyone with the copy who knows one real value can test guesses. A value that cannot be decoded is
refused before either database is opened, and no message quotes any part of `IDENTIGON_SALT`.

## 5. Relationship to incognito

Effigies **reuses** rather than re-implements: schema discovery via incognito's `SchemaInspector`,
the policy model + `YamlPolicyParser`, and the `IncognitoPipeline` execution + DPIA report. The one
capability that **migrated into** Effigies is role **inference** - incognito's own `PolicyInferrer`
and `autoInfer` concept, removed at incognito's 2.0: it was authoring, it never affected the
engine's output (fail-closed), and it belongs above the engine. Effigies' own `PolicyInferrer` is
the only one left.
