# Break up `TableTransformLoadStage` and `VerificationStage`

**Status:** not started. Checked against the code of v3.7.0. Next: step 1.

The two classes are 1,412 and 1,271 lines, and most of that is in a few long methods:
`VerificationStage.process` (434 lines), and in `TableTransformLoadStage` `processTable` (226),
`buildQuasiIdTransformer` (145), `buildFkTransformer` (143) and `process` (142). Splitting them
first makes the composite-key work and a second database engine easier to add. This is a refactor:
what a run does, writes and reports stays the same.

## What must stay the same

- The names and public members of both stage classes. `IncognitoPipelineBuilder`,
  `IncognitoCleanUpHandler` and the tests use them, and the specification and accepted decision
  records name them.
- The method name `buildDirectIdTransformer`, which ADR-0029 cites. Its class can change.
- Every failure and warning message, and the order they appear in.
- Which failures stop the run. Failures of the foreign key, fictionality and survival checks are
  collected and reported together. The distinguishing lint throws at once under `ERROR`, before the
  later checks run and before any finding is stored in the context.
- The exception and message each check gives a database error.
- The one source connection of the run (ADR-0040). Checks open the source through
  `SchemaConnection.source`, and the `pg_stats` lookup keeps its savepoint.
- The order of work within a row. All of the row's foreign keys are published for inheritance first,
  then its columns are transformed in table order inside one `RecordScope`. A single-column key is
  stored as its column is transformed, so a later column of the same row can already look it up.

## Steps

Each step is a commit that passes the full build with Docker running.

1. **Test the failures that no test reaches**

   The coverage report shows that no test makes any of the nine fictionality checks fail, or
   triggers the hard survival failure. The query for `ALTEREGO_DOMAIN` never runs at all. The
   end-to-end tests would therefore pass if the split broke these checks. For each of the nine, load
   a target with one real-looking value, one valid value and one null, and assert the whole message
   and the table and column flags in the report. Do the same for the survival failure and for the
   volume warning of a `JITTER_WITHIN_MONTH` or `JITTER_WITHIN_YEAR` column. Also cover the untested
   branches that steps 4 to 6 move, such as a foreign key of several columns whose parent row was
   not loaded, one with a null in it, and linked dates in a timestamp column.

2. **Replace the nine fictionality methods with one**

   They run the same query and differ in the condition and the end of the message. Use one method
   and a map from `DirectIdStrategy` to those two things. The survival check skips the same nine
   strategies through a list of its own; use the map's keys instead, so that the two cannot drift
   apart.

3. **Give each verification check its own class**

   There are six: foreign keys, fictionality, the distinguishing lint, volume per period, survival,
   and structural uniqueness. `VerificationStage` runs them in that order and stores the results.
   Each takes the context, the plan and the table metadata, and adds to one shared results object:
   the failures, warnings, failed tables, verified columns and three lists of findings. It does not
   take an `AnonymisationReportBuilder`, which runs later and reads the results from the context.

4. **Pass one object to column transformers instead of eight parameters**

   Only the value and its SQL type change from column to column. The source row, its key and the
   `RecordScope` belong to the row; the counter, the context and the table metadata belong to the
   table.

5. **Move the transformer factories out of `TableTransformLoadStage`**

   Primary key, foreign key, `DIRECT_ID`, redaction, `QUASI_ID` and inherited attribute each get a
   class. `QUASI_ID` keeps calling the `DIRECT_ID` factory, so that there is still one map from
   strategy to generator. `SchemaDiscoveryStage` calls `jitterWindow`, `redactsToNull` and
   `hasRedactedConstant`, and tests call `redactedConstant`, `shiftTemporalOrNull` and
   `uniquenessFallback`; move each with its factory and update the callers.

6. **Split what remains of `TableTransformLoadStage`**

   Move the work on one row out of `processTable`, which keeps the connections, the loop and the
   commit. Move the comparison of source and target tables, and the dropping and recreating of
   foreign keys, out of `process`.

7. **Tidy up**

   Use a record for the `Object[]` tuples in `SchemaInspector` and in `resolveInheritedValue`.
   Import the types that incognito's main code names in full. Replace the `SimpleDataSource` records
   in 38 test classes with one shared helper.

## A second database engine

`VerificationStage` holds SQL that is specific to PostgreSQL, outside `DialectHandler`:
`date_trunc`, `!~`, `REGEXP_REPLACE` with the `g` flag, `RIGHT`, `LIMIT` and `pg_stats`. Keep each
in one place in its own check, so that it can move to the dialect later. Do not add dialect methods
in this work: what they should look like depends on the second engine.

## PMD

The split alone does not allow any excluded rule to be turned on. Every size and complexity rule
that the two classes break is also broken by other classes, such as `RunCommand`,
`DpiaArtefactEmitter`, `SchemaDiscoveryStage` and `AlterEgo`, and the ruleset covers all three
subprojects. `UnnecessaryFullyQualifiedName` is the nearest: the main code has 38 findings in six
classes, nine of them in `AlterEgo`. Fix those and turn it on in step 7.

## Definition of done

- `./gradlew build` passes with no test skipped, and what the tests from step 1 assert is unchanged
  after every later step.
- `largeVolumeBenchmark` shows no slower run and no higher heap than before step 4.
- No method of either class is over 100 lines.
- The comment on `NcssCount` in `config/pmd/ruleset.xml`, which points to the plan entry, is
  corrected.
- `docs/plan/incognito-composite-pk-cyclic-fk.md` names the classes that now hold the code it
  describes.
- This note and its plan entry are deleted in the last commit.

## Risk note

A verification check that stops finding faults still reports success. After steps 2 and 3, break
each check on purpose and confirm that a test from step 1 fails.
