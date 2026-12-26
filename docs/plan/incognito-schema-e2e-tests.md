# Task: full-pipeline tests for multi-schema databases

Status: not started. Delete once implemented and green.

## 1. Why

Schema handling is tested only inside the dialect handler
(`PostgresDialectHandlerFkQuotingE2ETest`). No test runs the whole pipeline - discovery, transform,
load, deferred cyclic-FK update, verification, compensation - against a database with more than one
schema, which hides a real defect: `docs/plan/incognito-schema-qualified-names.md`.

These tests are the acceptance tests for that task. Land each scenario with the fix that makes it
pass, not ahead of it - the build must stay green.

## 2. Multiple schemas (Testcontainers PostgreSQL)

- Source and target each hold the schema being cloned plus a **decoy** schema with same-named
  tables, their own FKs, and rows. `AwkwardIdentifiersE2ETest` has a schema to start from.
- Run with the target connection's `search_path` in both orders (cloned schema first, decoy first).
- Assert the decoy schema comes through untouched: row counts, and its `pg_constraint` rows (names
  and `pg_get_constraintdef`) identical before and after, in the owner-mode path too.
- Assert a table in another schema is reported rather than silently absent, and an FK into another
  schema fails closed with a message naming both schemas - until multi-schema support exists.

## 3. effigies

`discover` -> `scaffold` -> `validate` -> `run` over the schema in `AwkwardIdentifiersE2ETest`, so a
classified scaffold runs without hand-editing names. `scaffold` already quotes names YAML would
misread, and `ScaffoldCommandTest` covers the YAML round trip; what is missing is the end-to-end
run. Once `schema:` lands, the same for section 2.

## 4. When done

Update `docs/testing.md`'s incognito section (and "What is deliberately not covered", if
multi-schema support stays out of scope).
