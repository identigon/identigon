# Incognito

Incognito is a Java 25 library that clones a production database into a **schema-identical** test
database with every piece of PII replaced by **clearly fictional** data. It preserves what makes a
clone useful for testing - data volumes (including per-period volumes), referential integrity, the
foreign-key topology, and cardinalities - while severing the link to any real person. Direct
identifiers and quasi-identifiers are _fabricated_, not generalised or suppressed: Incognito is a
fabrication engine, **not** a k-anonymity / l-diversity / t-closeness implementation (those are
explicit non-goals - see [ADR-0014](../docs/decisions/0014-fabrication-not-k-anonymity.md)).

PostgreSQL is the only supported database, although the library reads and writes through JDBC.

> **In one sentence:** _"I have a great production database and I want a test environment with
> similar data volumes and similar relationships between entities, but with no danger of leaking
> PII - a cloned database where the PII has been anonymised, and obviously anonymised, using clearly
> fictional data."_

See [`docs/spec/incognito.md`](../docs/spec/incognito.md) for the full behavioural contract, the
root [`docs/plan/README.md`](../docs/plan/README.md) (`**Project:** incognito` entries) for the
backlog, [`docs/decisions/`](../docs/decisions/) for the key design decisions and why they were
made, and the root [`CHANGELOG.md`](../CHANGELOG.md) (`incognito-1.0.0` for pre-1.0.0 history, then
every shared release) for what has changed between versions.

## Relationship to `alterego`

Incognito delegates all **field-value** transformation to its sibling library
[`alterego`](../alterego) and owns everything relational on top:

|                 | `alterego`                                                                                              | Incognito                                                                               |
| :-------------- | :------------------------------------------------------------------------------------------------------ | :-------------------------------------------------------------------------------------- |
| **Scope**       | one value, or the fields of one record                                                                  | a whole relational database                                                             |
| **Job**         | fabricate a replacement value (name, e-mail, date shift, ...), deterministic in `(salt, domain, value)` | clone a schema and load it while keeping every cross-row / cross-table invariant intact |
| **Knows about** | values and formats                                                                                      | tables, primary/foreign keys, load order, triggers, sequences, DPIA reporting           |

The boundary is simply: **AlterEgo fabricates fields; Incognito preserves relationships**
([ADR-0015](../docs/decisions/0015-two-libraries-two-responsibilities.md), refined by
[ADR-0021](../docs/decisions/0021-shape-preserving-fabrication-stays-in-incognito.md)). Incognito
never implements its own value substitution - where it needs a transformation AlterEgo does not yet
expose, the fix is to add it to AlterEgo, not to hand-roll it.

## Quick start

```java
byte[] ignored; // Incognito owns the secret salt internally and destroys it on completion.

AnonymisationPolicy policy = AnonymisationPolicy.builder()
        .table("customers", t -> t
                .column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                .column("email", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL)
                .column("dob", ColumnRole.QUASI_ID, QuasiIdStrategy.SYNTHESISE)
                .column("status", ColumnRole.PAYLOAD))            // operational data - kept real
        .build();

PipelineResult result = IncognitoPipeline.builder()
        .source(productionDataSource)   // read-only
        .target(testDataSource)         // schema-identical, empty
        .ephemeralSalt()                // >= 128-bit, generated per run, destroyed on completion
        .policy(policy)
        .build()                        // default stages (discover, transform+load, verify) auto-assembled
        .execute();
```

`execute()` streams every table in topological order, fabricates the classified columns, translates
primary keys to fresh surrogates and rewrites foreign keys to match, bulk-loads the target, and
verifies the result. It returns a `PipelineResult` carrying an `AnonymisationReport` (a DPIA
artifact). Check `result.success()`: it is `false`, with no exception, if the loaded copy failed
verification.

### Configuring in YAML

The same policy can live in a YAML file instead of Java, so classification is data you can review
and diff rather than code. `YamlPolicyParser` reads it into the identical `AnonymisationPolicy`:

```yaml
tables:
  customers:
    columns:
      id: { role: PRIMARY_KEY, surrogateStrategy: SEQUENTIAL_LONG }
      email: { role: DIRECT_ID,   directIdStrategy: EMAIL }
      dob: { role: QUASI_ID,    quasiIdStrategy: SYNTHESISE }
      status: { role: PAYLOAD }   # operational data - kept real
```

```java
AnonymisationPolicy policy;
try(
var in = Files.newInputStream(Path.of("incognito-policy.yaml"))){
policy =new

YamlPolicyParser().

parse(in);
}
```

Every field of the Java builder has a key (`role`, `surrogateStrategy`, `directIdStrategy`,
`quasiIdStrategy`, `distinguishing`, `jitterDays`, `references`, `derivedFrom`, `coherenceGroup`,
...). All five benchmark end-to-end tests drive the pipeline from a `policy.yaml` resource, so the
YAML path is exercised against every real-schema scenario (composite and self-referential keys,
opaque column types, table omission).

## How it works

Every fabricated value is a deterministic function of a per-run secret salt, a domain, and the input
value - via AlterEgo's HMAC-SHA256 keyed generation. Direct identifiers and quasi-identifiers are
replaced with fictional values (RFC 2606 reserved e-mail domains, wide date jitter, and so on), so a
clone can never accidentally reference a real mailbox or single out a real person. Because
identifiers are fabricated, **operational data can be kept real** for realistic testing, and a
**low-cardinality sensitive flag can be kept real** too - once a row cannot be tied to a person, a
boolean discloses nothing about anyone.

Relational coherence is Incognito's job: primary keys become fresh surrogates and foreign keys are
rewritten to the same mapping ([key translation]); related dates shift by one shared, salt-keyed
delta per entity so parent-child windows and orderings survive ([coherent jitter]); denormalised
attributes are resolved from their root ancestor's fabricated value ([inherited attributes]); and
cyclic / self-referential foreign keys load via a placeholder row plus a second-pass update step
([cyclic FKs]).

[coherent jitter]: ../docs/decisions/0018-coherent-temporal-jitter.md
[cyclic FKs]: ../docs/decisions/0019-cyclic-fk-two-pass-load.md
[inherited attributes]: ../docs/decisions/0020-inherited-attribute-root-ancestor.md
[key translation]: ../docs/spec/incognito.md

## Fail-closed by design

An unclassified column **aborts the run** - Incognito never copies a column it was not told how to
handle, because an unspotted identifier is the one mistake that leaks real data
([ADR-0017](../docs/decisions/0017-fail-closed-classification.md)). Auto-inference only _suggests_
roles; it never silently assigns one. Whether a `SENSITIVE` column is kept real or fabricated is a
one-word **declaration** (`distinguishing: true | false`), checked before any row is read, not
guessed from the data ([ADR-0016](../docs/decisions/0016-declared-distinguishing-flag.md)).

## This is pseudonymisation-grade severing, and the salt is a secret

Fabrication severs the linkage between the clone and real subjects, and the fictionality guarantee
stops the clone being mistaken for real data. The per-run salt is generated fresh, never persisted
or logged, and destroyed when the run completes. A salt you supply (`persistentSalt` or
`reproducible`) is a credential: use 32 random bytes, because a guessable one can be found by trial.

## Memory and speed

Rows are streamed, but the new keys of every table that a foreign key refers to are held in memory
until the run ends. Allow 1 GB of heap for every 5 million rows, or 2 GB if the policy uses
`INHERITED_ATTRIBUTE`. Leave out tables that no foreign key refers to, unless the policy uses
`coherenceGroup` or `INHERITED_ATTRIBUTE`. Set the heap with `-Xmx`: by default Java uses a quarter
of the machine's memory.

Measured with 1 million rows in three tables, where the largest table has 80% of the rows and no
foreign key refers to it:

| What the database or policy has                               | Heap held per row |
| ------------------------------------------------------------- | ----------------- |
| `bigint` keys                                                 | 20 bytes          |
| A two-column key on the largest table                         | 20 bytes          |
| `uuid` keys                                                   | 23 bytes          |
| A foreign key from each row of one table to a later row of it | 31 bytes          |
| Dates sharing a `coherenceGroup` on the two largest tables    | 106 bytes         |
| `INHERITED_ATTRIBUTE` on the largest table, two parents away  | 186 bytes         |

With `bigint` keys, 25 million rows loaded in 4 minutes with a 1 GB heap, and verification took 3
seconds. That was on a laptop (Intel i7-13620H) with PostgreSQL in Docker on the same machine.
Repeated runs of 1 million rows loaded between 40,000 and 106,000 rows a second.
[`docs/testing.md`](../docs/testing.md) says how to repeat the measurements.

## Building

The integration tests use [Testcontainers](https://testcontainers.com/) and require Docker; they
skip gracefully where Docker is unavailable.

For best bulk-load throughput, configure the **target** `DataSource`'s JDBC URL with
`reWriteBatchedInserts=true` (a PostgreSQL driver setting that collapses a batch into a single
multi-row insert). Incognito batches its inserts but cannot set this on a `DataSource` you supply,
so it's a connection-config recommendation on your side.

## Licence

MIT - see the [root LICENCE](../LICENCE).

### Benchmark test data

The Phase-7 benchmark fixtures under `src/test/resources/benchmarks/` are third-party sample
databases used only in tests (never bundled into the published JAR). Each is redistributed under its
own permissive licence - Spring PetClinic (Apache-2.0), Pagila (PostgreSQL License), Northwind
(Ms-PL). Full provenance, download and licence URLs are in
[`benchmarks/SOURCES.md`](src/test/resources/benchmarks/SOURCES.md), attribution in
[`benchmarks/NOTICE`](src/test/resources/benchmarks/NOTICE), and verbatim licence texts under
`benchmarks/LICENCES/`.
