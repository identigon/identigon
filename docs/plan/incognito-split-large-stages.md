# Break up `TableTransformLoadStage` and `VerificationStage`

**Status:** steps 1 to 6 are done. Checked against the code of v3.7.0. Next: step 7.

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

1. **Test the failures that no test reached** (done)

   `VerificationFailuresE2ETest` makes each check find a fault and asserts the whole message.
   `RowTransformationTest` and `CyclicFkE2ETest` cover the row-level branches that steps 4 to 6
   move. Not covered: the sequence fallback for a numeric `UNIQUE_CANDIDATE_KEY`, which depends on
   the salt, and the failures of the database itself.

2. **Replace the nine fictionality methods with one** (done)

   `FictionalityCheck.RESERVED_SPACES` maps each strategy that has a check to its SQL condition and
   the end of its message. The survival check skips the strategies in that map.

3. **Give each verification check its own class** (done)

   `VerificationStage.CHECKS` lists the six `VerificationCheck` classes in order. Each adds to one
   `VerificationFindings`, which the stage stores in the context at the end.

4. **Pass one object to column transformers instead of eight parameters** (done)

   A transformer takes the value, its SQL type and a `RowContext`. The table metadata is not in it,
   because each factory already has it.

5. **Move the transformer factories out of `TableTransformLoadStage`** (done)

   Each kind of column has a class whose name ends in `Transformers`.
   `RowTransformer.buildTransformer` chooses between them by role. `QuasiIdTransformers` calls
   `DirectIdTransformers.buildDirectIdTransformer`, so that there is still one map from strategy to
   generator.

6. **Split what remains of `TableTransformLoadStage`** (done)

   `RowTransformer` does the work on one row. `TargetTablesCheck` compares the source and target
   tables, and `CyclicForeignKeys` drops and recreates foreign keys. `processTable` keeps the
   connections, the loop and the commit.

7. **Tidy up**

   Use a record for the `Object[]` tuples in `SchemaInspector` and in `resolveInheritedValue`.
   Import the types that incognito's main code names in full. Replace the `SimpleDataSource` records
   in 38 test classes with `TestDataSource`.

## A second database engine

The verification checks hold SQL that is specific to PostgreSQL, outside `DialectHandler`:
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
- `largeVolumeBenchmark` shows no higher heap than before step 4, and no slowdown that can be told
  from noise. After step 6 it held 107 bytes a row, against 106. In two sets of eight pairs the
  median load was 2% faster and 3% slower. Old code compared with itself differed by up to 7%, so a
  difference of a few percent cannot be ruled out.
- No method of either class is over 100 lines.
- The comment on `NcssCount` in `config/pmd/ruleset.xml`, which points to the plan entry, is
  corrected.
- `docs/plan/incognito-composite-pk-cyclic-fk.md` names the classes that now hold the code it
  describes.
- This note and its plan entry are deleted in the last commit.

## Risk note

A verification check that stops finding faults still reports success. After steps 2 and 3, break
each check on purpose and confirm that a test from step 1 fails.
