# Quickstart example

A small, self-contained schema for trying Identigon end to end in a few minutes: three tables
(`customers`, `orders`, `support_tickets`), a handful of rows, no third-party data. The script below
needs Docker and Java 25; the steps by hand need only PostgreSQL and Java 25. Run Identigon on it
and you'll see fabricated names, e-mails, phone numbers, a National Insurance number (NINO),
coherent date jitter, and a redacted free-text field, all in one pass.

Five files: [`schema.sql`](schema.sql) (DDL only - load into both databases),
[`seed-data.sql`](seed-data.sql) (sample rows - load into the source only),
[`policy.yaml`](policy.yaml) (a finished classification for every column, to run directly or to
compare your own against), and two behaviourally-identical driver scripts -
[`run-quickstart.sh`](run-quickstart.sh) (POSIX `sh`; macOS/Linux/WSL/Git Bash) and
[`run-quickstart.ps1`](run-quickstart.ps1) (native PowerShell; no POSIX shell needed on Windows) -
either running a one-shot demo, or the real scaffold-then-author-then-run workflow; see below. Use
whichever script matches your shell; the rest of this README shows the `sh` invocations, but
`.\run-quickstart.ps1 <command>` takes the same commands.

For the narrative walkthrough of _why_ each step exists (fail-closed, salt modes, the DPIA report),
see [Getting Started](https://identigon.org/getting-started) on the project site - this directory is
the copy-pasteable version of the same steps.

## Fastest way to try it

Requires Docker and Java 25 - nothing else to install:

```sh
./run-quickstart.sh
```

(Windows without a POSIX shell: `.\run-quickstart.ps1` instead - same commands throughout.)

One command: starts a throwaway Postgres container, loads the schema and sample data, builds the CLI
jar if it isn't already built, runs `discover` -> `scaffold` -> `validate` -> `run` against the
finished `policy.yaml` already in this directory, and prints the fabricated rows for you to look at,
with a short explanation of what to check. Nothing to author, nothing to decide - just to see the
tool work. Safe to re-run - it always starts from a clean slate. When you're done:
`./run-quickstart.sh clean` removes the container and any generated files.

## Evaluate the actual authoring workflow

The one-shot demo above skips the part of Identigon that involves judgment - it uses the
already-finished `policy.yaml`. To see the real workflow, including the interactive
[Agent Skill](../.agents/skills/identigon-policy-author/) that helps you classify a fresh scaffold,
use two commands instead of one:

```sh
./run-quickstart.sh setup
```

Starts the container, loads the schema and data, and runs `discover` + `scaffold` for you, then
stops - leaving a draft policy at `.quickstart-work/policy.draft.yaml` and printing a suggested
prompt for your AI coding assistant. Ask it (Claude Code, Antigravity, Copilot, or any other
Agent-Skill-compatible assistant) to use the `identigon-policy-author` skill on that draft; it
interviews you, batching related columns so you're not answering one question per column, and never
assigns anything without your confirmation.

The assistant only helps to draft the policy. You review and own every classification, so read the
finished file before you run it, above all the columns that keep their real values (`PAYLOAD`, and
`SENSITIVE` with `distinguishing: false`). `validate` and `run` refuse a column with no role, but
they cannot tell that a role is wrong: a column of real names marked `PAYLOAD` is copied as it is.

Once every column is classified:

```sh
./run-quickstart.sh run
```

First validates your finished policy against the source schema - no target connection, no data
movement, so a mistake surfaces in seconds rather than after a full clone - then anonymises using
whatever policy you ended up with and prints the same results/DPIA summary as the one-shot demo. If
a column is still unclassified, this fails closed with a clear error instead of guessing - go back
and finish the draft, then run it again.

`./run-quickstart.sh clean` tears down the container and removes `.quickstart-work/` either way.

The rest of this README walks through the same one-shot-demo steps by hand, if you'd rather run (or
understand) each one yourself without the script.

## 1. Get `identigon.jar`

Build the version that matches these files, and copy it into this directory:

```sh
(cd .. && ./gradlew assemble)
cp ../effigies/build/libs/identigon.jar .
```

To use a released version instead, check out that release's tag and download `identigon.jar` from
[the same release](https://github.com/identigon/identigon/releases).

## 2. Create the source and target databases

You need two empty PostgreSQL databases: `quickstart_source` and `quickstart_target`. Any local
Postgres works; if you don't have one handy, a throwaway container is the fastest way to get one:

```sh
docker run --rm -d --name identigon-quickstart -e POSTGRES_PASSWORD=postgres -p 127.0.0.1:5432:5432 postgres:19-alpine
```

`127.0.0.1:` keeps the container reachable from this machine only - with a well-known password,
publishing it on every network interface would let anyone on the same network log in.

Then create the two databases and load the schema:

```sh
export PGPASSWORD=postgres
createdb -h localhost -U postgres quickstart_source
createdb -h localhost -U postgres quickstart_target

# both databases get the same schema
psql -h localhost -U postgres -d quickstart_source -f schema.sql
psql -h localhost -U postgres -d quickstart_target -f schema.sql

# only the source gets the sample data -- the target stays empty until `run` loads it
psql -h localhost -U postgres -d quickstart_source -f seed-data.sql
```

## 3. See what discovery and scaffolding produce

Optional, but this is the point of the exercise: see how far Identigon gets on its own before
looking at the finished `policy.yaml` in this directory.

```sh
export IDENTIGON_SOURCE_PASSWORD=postgres

java -jar identigon.jar discover \
  --source-url "jdbc:postgresql://localhost:5432/quickstart_source" --source-user postgres

java -jar identigon.jar scaffold \
  --source-url "jdbc:postgresql://localhost:5432/quickstart_source" --source-user postgres \
  --out ./policy.draft.yaml
```

Open `policy.draft.yaml`. The notes at the top say what to do and explain each role and setting.
`scaffold` leaves every `role` blank for you to fill in, because a wrong guess could copy personal
data; `run` stops if any column has no role. Where it recognises a key or a column name (`email`,
`phone`, `date_of_birth`, `nino`, ...), it writes a suggestion and the reason beside the blank
setting. Columns it doesn't recognise (`bank_account`, `notes`, ...) are marked
`needs your decision`. Normally this is where you'd hand the draft to the
[Agent Skill](../.agents/skills/identigon-policy-author/) to finish interactively, then review the
result yourself; this example skips straight to the finished result in `policy.yaml`.

## 4. Validate the policy

A cheap pre-flight check before committing to a full `run`: re-checks the policy against the source
schema using the same fail-closed diagnostics `run` would raise, but with no target connection and
no data movement. Worth running every time you change `policy.yaml` (or the source schema drifts),
since it costs nothing but the schema read.

```sh
export IDENTIGON_SOURCE_PASSWORD=postgres

java -jar identigon.jar validate \
  --policy ./policy.yaml \
  --source-url "jdbc:postgresql://localhost:5432/quickstart_source" --source-user postgres
```

## 5. Run the anonymisation pipeline

```sh
export IDENTIGON_SOURCE_PASSWORD=postgres
export IDENTIGON_TARGET_PASSWORD=postgres

java -jar identigon.jar run \
  --policy ./policy.yaml \
  --source-url "jdbc:postgresql://localhost:5432/quickstart_source" --source-user postgres \
  --target-url "jdbc:postgresql://localhost:5432/quickstart_target" --target-user postgres
```

## 6. Look at the results

```sh
psql -h localhost -U postgres -d quickstart_target -c "SELECT full_name, email, nino, bank_account, date_of_birth FROM customers;"
psql -h localhost -U postgres -d quickstart_target -c "SELECT ordered_on, shipped_on FROM orders ORDER BY id;"
psql -h localhost -U postgres -d quickstart_target -c "SELECT category, notes FROM support_tickets;"
```

Worth checking for yourself:

- Every `nino` starts with `QQ` - the guaranteed-fictional prefix HMRC never allocates.
- `bank_account` values are a different but same-shaped string per row - fabricated, but (unlike the
  NINO) with no fictionality guarantee; see the comment in `policy.yaml`.
- For each order, `shipped_on` is still on-or-after `ordered_on`, and the gap between the two dates
  is preserved - coherent jitter, not two independently-randomised dates.
- `notes` is empty for every ticket; `category` is unchanged (`billing`/`technical`/`account`
  survive - a shared, non-identifying category, kept real per its `distinguishing: false`
  declaration).
- Row counts and every FK relationship match the source exactly.

`run` also writes `dpia-report.html`, `dpia-report.json`, and `dpia-report.md` in the working
directory - open the HTML one for a presentation-ready accountability report covering every column's
classification and a sample of illustrative (never real) fabricated values. Reports from an earlier
run are renamed to `dpia-report.previous.*`. `run` exits `0` only if the copy passed verification.

## Cleaning up

```sh
docker stop identigon-quickstart
```

(If you used `./run-quickstart.sh` instead of the manual steps above, use
`./run-quickstart.sh clean` - same effect, same container name.)
