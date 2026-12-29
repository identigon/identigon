# Identigon

Identigon makes a test copy of a production database with the personal data replaced by fictional
data. The copy has the same tables, row counts and links between rows. You decide what happens to
each column in a policy file, which Identigon drafts for you from the database's structure.

## Try it in five minutes

You need Docker and Java 25. From a checkout of this repository:

```sh
cd quickstart && ./run-quickstart.sh
```

In PowerShell, use `.\run-quickstart.ps1` instead. The script starts a temporary PostgreSQL
container, copies a small sample database and shows you the result.
[`quickstart/README.md`](quickstart/README.md) explains each step and how to write your own policy.

## Use it on your own database

Download [`identigon.jar`](https://github.com/identigon/identigon/releases/latest) from the latest
release. It needs Java 25 and a PostgreSQL database, the only kind it supports.

| Command    | What it does                                                        |
| :--------- | :------------------------------------------------------------------ |
| `discover` | Lists the tables and columns of the source database. Reads no rows. |
| `scaffold` | Writes a draft policy file, with suggestions, for you to complete.  |
| `validate` | Checks the policy file and lists what is missing. Copies nothing.   |
| `run`      | Copies the source, following the file, into the target database.    |

Run them in that order with `java -jar identigon.jar <command>`, and add `--help` to see a command's
options. Before `run`, create the target database with the same tables as the source and no rows.
Each run copies one database schema, usually `public`; `scaffold --schema <name>` chooses another.
[Getting Started](https://identigon.org/getting-started) is the full walkthrough. Identigon stops,
rather than guessing, if any column in the policy has no decision.

## Use the libraries directly

Identigon is built from three Java 25 modules, each usable without the ones that depend on it:

| Module                    | What it is                                                                              | Depends on  |
| :------------------------ | :-------------------------------------------------------------------------------------- | :---------- |
| [`alterego/`](alterego)   | A library that replaces single values, such as names and dates, with fictional ones.    | -           |
| [`incognito/`](incognito) | A library that copies a whole database, following a policy, and keeps its links intact. | `alterego`  |
| [`effigies/`](effigies)   | The `identigon` command-line tool.                                                      | `incognito` |

[`docs/spec/`](docs/spec/) defines the behaviour of each one, [`docs/decisions/`](docs/decisions/)
records why, and [`docs/plan/README.md`](docs/plan/README.md) is the backlog.
[`CHANGELOG.md`](CHANGELOG.md) lists what each release changed. [`DOC-MAP.md`](DOC-MAP.md) says what
every document is for.

## Building

All three modules are one Gradle build. From this directory:

```sh
./gradlew build
```

builds and tests all three, in dependency order (`alterego` -> `incognito` -> `effigies`). Scope any
task to a single subproject with `:name:`, e.g. `./gradlew :incognito:test`.

## Versioning

The three subprojects version together, not independently - a version bump anywhere in the monorepo
bumps the shared number for all three. See the
["lockstep versioning" ADR](docs/decisions/0024-lockstep-versioning.md) for why.

## Licence

MIT overall - see [`LICENCE`](LICENCE). `alterego/` carries an additional Open Government Licence
attribution for its bundled UK dictionary data; see [`alterego/LICENCE`](alterego/LICENCE) and
[`alterego/NOTICE`](alterego/NOTICE).
