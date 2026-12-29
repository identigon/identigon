---
status: "accepted"
date: 2026-12-29
decision-makers: David Conneely
---

# 40. How a run reads the source at one moment

## Context and Problem Statement

`docs/spec/incognito.md` §1.3 assumes that the source is an offline snapshot, but nothing provides
or checks that. The load opens one source connection per table, and `VerificationStage` opens up to
four more after the load. Each reads at the driver's default isolation, which is `READ COMMITTED` on
PostgreSQL, so each query sees the rows committed when it started. Against a database in use:

- A child row committed after its parent table was read has a foreign key with no translation. The
  run fails and empties the target, so a busy source might never be cloned.
- Verification compares the target with a later state of the source. It can report volume drift that
  is not there, or hide drift that is.

A `REPEATABLE READ` transaction gives every query in it the same snapshot, but has a hazard of its
own. PostgreSQL does not apply snapshots to a table rewrite. In a test on PostgreSQL 19, a table
rewritten by `ALTER TABLE ... ALTER COLUMN ... TYPE` after the snapshot began, and before the
transaction had read it, appeared to have no rows. A run would clone that table as empty and report
success, which is worse than today's failure.

## Considered Options

- One source connection, shared by every stage, in a read-only `REPEATABLE READ` transaction that
  first locks the tables it will read.
- An exported snapshot: one connection calls `pg_export_snapshot()` and stays open, and every other
  source connection adopts that snapshot with `SET TRANSACTION SNAPSHOT`.
- Keep the assumption, and state in the README, the specification and the `run` help that nothing
  may write to the source during a run.

## Decision Outcome

Chosen option: "one source connection, shared by every stage, in a read-only `REPEATABLE READ`
transaction that first locks the tables it will read", because it gives every read the same moment
with the fewest parts, and a run reads one table at a time.

- The transaction takes `LOCK TABLE ... IN ACCESS SHARE MODE` on every table the policy covers,
  before its first query. In the same test, the lock did not start the snapshot, did not block
  writers, and made a table rewrite wait.
- The schema is checked against the policy after the locks are held, so that a change made between
  discovery and the locks is still refused.
- The dialect handler decides how to start the transaction. PostgreSQL does as above. The generic
  handler keeps its current isolation, because `REPEATABLE READ` takes row locks on some engines
  instead of a snapshot.

An exported snapshot gives the same guarantee and would let several connections read at once, but
parallel execution is out of scope (§1.2), and it still needs one connection held open and the same
locks. Changing to it later would replace how a source connection is opened, not what the run
guarantees. Documentation alone would leave both failures in place.

This does not settle how the shared connection reaches the stages, or whether a custom
`PipelineStage` can use it. The specification will define any public API this needs.

### Consequences

- Good, because a run against a database in use no longer fails when rows are added during it.
- Good, because verification compares the target with the rows that were loaded.
- Good, because a table rewritten during the run cannot be cloned as empty.
- Bad, because a migration that needs an exclusive lock on a covered table waits until the run ends,
  and queries on that table that arrive after the migration wait behind it.
- Bad, because the source cannot vacuum rows deleted after the snapshot began, so a long run adds
  bloat to a busy database. A physical replica avoids the lock on the primary, but can cancel a long
  query unless it is configured not to.
- Bad, because losing the one connection fails the run. `idle_in_transaction_session_timeout` can
  close it while the target is being verified.
- Bad, because an SQL error makes the rest of the transaction unusable. The `pg_stats` lookup in
  `VerificationStage`, which ignores an error and continues, needs a savepoint.
- Neutral: engines other than PostgreSQL keep the offline-snapshot assumption.

## Confirmation

An integration test commits a new parent row and child row from a second connection between two
table loads. The run succeeds, and the target matches the source as it was before those rows. A
second test shows that a table rewrite waits for the run.
