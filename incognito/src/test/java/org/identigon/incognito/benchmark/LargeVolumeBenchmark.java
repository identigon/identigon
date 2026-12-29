package org.identigon.incognito.benchmark;

import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.identigon.incognito.TestPostgres;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.PipelineResult;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.core.SchemaDiscoveryStage;
import org.identigon.incognito.core.TableTransformLoadStage;
import org.identigon.incognito.core.VerificationStage;
import org.identigon.incognito.policy.YamlPolicyParser;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Measures how the heap a run needs, and its speed, change with the number of rows. It generates
 * customers with four orders each and five lines on each order, in one of the {@link Shape}s.
 *
 * <p>Not a test: {@code ./gradlew :incognito:largeVolumeBenchmark} runs it (see {@code
 * docs/testing.md}). {@code LargeVolumeBenchmarkE2ETest} keeps it working, at a small size.
 */
public final class LargeVolumeBenchmark {

  private static final int ROWS_PER_CUSTOMER = 25;
  private static final long MEBIBYTE = 1024L * 1024L;

  private LargeVolumeBenchmark() {}

  /** What the run has to remember for each row, which decides the heap it needs. */
  enum Shape {
    /** Single-column {@code bigint} keys: one key translation for each row. */
    BIGINT,
    /** The same with {@code uuid} keys. */
    UUID,
    /** {@code order_line} has a key of two columns. */
    COMPOSITE,
    /** Dates that move together, on {@code customer_order} and {@code order_line}. */
    LINKED_DATES,
    /** {@code order_line} copies the customer's name, two foreign keys away. */
    INHERITED,
    /** Each order names a later one, so every order is updated in the second pass. */
    CYCLIC;

    private String ddl() {
      String key = this == UUID ? "UUID" : "BIGINT";
      return "CREATE TABLE customer (id "
          + key
          + " PRIMARY KEY, name TEXT NOT NULL, email TEXT NOT NULL, born DATE NOT NULL);"
          + "CREATE TABLE customer_order (id "
          + key
          + " PRIMARY KEY, customer_id "
          + key
          + " NOT NULL REFERENCES customer (id), placed_on DATE NOT NULL, status TEXT NOT NULL"
          + (this == CYCLIC ? ", next_order_id BIGINT REFERENCES customer_order (id)" : "")
          + ");"
          + "CREATE INDEX ON customer_order (customer_id);"
          + "CREATE TABLE order_line ("
          + (this == COMPOSITE ? "" : "id " + key + " PRIMARY KEY, ")
          + "order_id "
          + key
          + " NOT NULL REFERENCES customer_order (id), line_no INTEGER NOT NULL, sku TEXT NOT NULL,"
          + " price NUMERIC(10, 2) NOT NULL, shipped_on DATE NOT NULL"
          + (this == INHERITED ? ", customer_name TEXT NOT NULL" : "")
          + (this == COMPOSITE ? ", PRIMARY KEY (order_id, line_no)" : "")
          + ");"
          + (this == COMPOSITE ? "" : "CREATE INDEX ON order_line (order_id);");
    }

    private String data(long customers) {
      long orders = customers * 4;
      long lines = orders * 5;
      return "INSERT INTO customer SELECT "
          + key("c", "n")
          + ", 'Customer ' || n, 'customer' || n || '@corp.test', DATE '1950-01-01' + (n % 18000)"
          + "::int FROM generate_series(1, "
          + customers
          + ") n;"
          + "INSERT INTO customer_order SELECT "
          + key("o", "n")
          + ", "
          + key("c", "(n - 1) % " + customers + " + 1")
          + ", DATE '2015-01-01' + (n % 3650)::int, 'shipped'"
          + (this == CYCLIC ? ", CASE WHEN n < " + orders + " THEN n + 1 END" : "")
          + " FROM generate_series(1, "
          + orders
          + ") n;"
          + "INSERT INTO order_line SELECT "
          + (this == COMPOSITE ? "" : key("l", "n") + ", ")
          + key("o", "(n - 1) / 5 + 1")
          + ", (n - 1) % 5 + 1, 'SKU-' || n % 5000, (n % 10000) / 100.0,"
          + " DATE '2015-01-04' + (((n - 1) / 5 + 1) % 3650)::int"
          + (this == INHERITED ? ", 'Customer ' || ((n - 1) / 5) % " + customers + " + 1" : "")
          + " FROM generate_series(1, "
          + lines
          + ") n;"
          + "ANALYZE";
    }

    private String key(String prefix, String number) {
      return this == UUID ? "md5('" + prefix + "' || (" + number + "))::uuid" : number;
    }

    private String policy() {
      String primaryKey =
          "{ role: PRIMARY_KEY, surrogateStrategy: "
              + (this == UUID ? "UUID_V4" : "SEQUENTIAL_LONG")
              + " }\n";
      String date =
          this == LINKED_DATES
              ? "{ role: QUASI_ID, quasiIdStrategy: JITTER_DAYS, jitterDays: 30,"
                  + " coherenceGroup: order }\n"
              : "{ role: PAYLOAD }\n";
      return "tables:\n"
          + "  customer:\n    columns:\n"
          + ("      id: " + primaryKey)
          + "      name: { role: DIRECT_ID, directIdStrategy: LAST_NAME }\n"
          + "      email: { role: DIRECT_ID, directIdStrategy: EMAIL }\n"
          + "      born: { role: QUASI_ID, quasiIdStrategy: SYNTHESISE }\n"
          + "  customer_order:\n    columns:\n"
          + ("      id: " + primaryKey)
          + "      customer_id: { role: FOREIGN_KEY,"
          + " references: { table: customer, column: id } }\n"
          + ("      placed_on: " + date)
          + "      status: { role: PAYLOAD }\n"
          + (this == CYCLIC
              ? "      next_order_id: { role: FOREIGN_KEY,"
                  + " references: { table: customer_order, column: id } }\n"
              : "")
          + "  order_line:\n    columns:\n"
          + (this == COMPOSITE ? "" : "      id: " + primaryKey)
          + "      order_id: { role: FOREIGN_KEY,"
          + " references: { table: customer_order, column: id } }\n"
          + "      line_no: { role: PAYLOAD }\n"
          + "      sku: { role: PAYLOAD }\n"
          + "      price: { role: PAYLOAD }\n"
          + ("      shipped_on: " + date)
          + (this == INHERITED
              ? "      customer_name: { role: INHERITED_ATTRIBUTE,"
                  + " derivedFrom: { table: customer, column: name } }\n"
              : "");
    }
  }

  /**
   * One run's measurements.
   *
   * @param rows the rows loaded
   * @param loadSeconds the time the load took
   * @param verifySeconds the time verification took
   * @param heldBytes the most live heap seen during the load, less the live heap before it; 0
   *     unless it was sampled
   */
  record Measurement(long rows, double loadSeconds, double verifySeconds, long heldBytes) {}

  /**
   * Runs one measurement and prints it.
   *
   * @param args the shape, the approximate number of rows, and whether to sample the live heap.
   *     Sampling collects garbage repeatedly, so a run that samples says nothing about speed.
   */
  public static void main(String[] args) throws Exception {
    Shape shape = Shape.valueOf(args[0].toUpperCase(Locale.ROOT));
    long rows = Long.parseLong(args[1]);
    boolean sampleHeap = Boolean.parseBoolean(args[2]);
    try (PostgreSQLContainer pg = startPostgres()) {
      Measurement m = measure(pg, shape, rows, sampleHeap);
      String maxHeap = Runtime.getRuntime().maxMemory() / MEBIBYTE + " MiB";
      IO.println(
          sampleHeap
              ? String.format(
                  Locale.ROOT,
                  "%s: %,d rows, max heap %s, held %,d MiB (%d bytes a row)",
                  shape,
                  m.rows(),
                  maxHeap,
                  m.heldBytes() / MEBIBYTE,
                  m.heldBytes() / m.rows())
              : String.format(
                  Locale.ROOT,
                  "%s: %,d rows, max heap %s, load %.1f s (%,.0f rows/s), verify %.1f s",
                  shape,
                  m.rows(),
                  maxHeap,
                  m.loadSeconds(),
                  m.rows() / m.loadSeconds(),
                  m.verifySeconds()));
    }
  }

  /** A PostgreSQL server that writes to disk as a real one does; Testcontainers' own does not. */
  static PostgreSQLContainer startPostgres() {
    PostgreSQLContainer pg =
        new PostgreSQLContainer(TestPostgres.IMAGE)
            .withUsername("test")
            .withPassword("test")
            .withSharedMemorySize(1024 * MEBIBYTE)
            .withCommand("postgres", "-c", "max_wal_size=4GB");
    pg.start();
    return pg;
  }

  /**
   * Generates a source of about {@code rows} rows, clones it, and checks that the clone passed
   * verification.
   */
  static Measurement measure(PostgreSQLContainer pg, Shape shape, long rows, boolean sampleHeap)
      throws Exception {
    String name = shape.name().toLowerCase(Locale.ROOT);
    DataSource source = BenchmarkSupport.createTargetDatabase(pg, name + "_source");
    BenchmarkSupport.execute(source, shape.ddl());
    BenchmarkSupport.execute(source, shape.data(Math.max(1, rows / ROWS_PER_CUSTOMER)));
    BenchmarkSupport.execute(
        BenchmarkSupport.createTargetDatabase(pg, name + "_target"), shape.ddl());
    DataSource target =
        BenchmarkSupport.dataSource(
            "jdbc:postgresql://"
                + pg.getHost()
                + ":"
                + pg.getFirstMappedPort()
                + "/"
                + name
                + "_target?reWriteBatchedInserts=true",
            pg.getUsername(),
            pg.getPassword());

    TimedStage load = new TimedStage(new TableTransformLoadStage(), sampleHeap);
    TimedStage verify = new TimedStage(new VerificationStage(), false);
    PipelineResult result =
        IncognitoPipeline.builder()
            .source(source)
            .target(target)
            .ephemeralSalt()
            .policy(
                new YamlPolicyParser()
                    .parse(
                        new ByteArrayInputStream(shape.policy().getBytes(StandardCharsets.UTF_8))))
            .stage(new SchemaDiscoveryStage())
            .stage(load)
            .stage(verify)
            .build()
            .execute();
    if (!result.success()) {
      throw new IllegalStateException(shape + ": the clone failed verification");
    }
    requireAllRows(source, target);
    return new Measurement(result.totalRowsLoaded(), load.seconds, verify.seconds, load.heldBytes);
  }

  private static void requireAllRows(DataSource source, DataSource target) throws SQLException {
    try (Connection from = source.getConnection();
        Connection to = target.getConnection()) {
      for (String table : new String[] {"customer", "customer_order", "order_line"}) {
        String count = "SELECT COUNT(*) FROM " + table;
        if (BenchmarkSupport.scalar(from, count) != BenchmarkSupport.scalar(to, count)) {
          throw new IllegalStateException("rows are missing from " + table);
        }
      }
    }
  }

  /** Times a stage, and optionally samples the live heap while it runs. */
  private static final class TimedStage implements PipelineStage {
    private static final long SAMPLE_EVERY_MILLIS = 1000;

    private final PipelineStage stage;
    private final boolean sampleHeap;
    private double seconds;
    private long heldBytes;

    TimedStage(PipelineStage stage, boolean sampleHeap) {
      this.stage = stage;
      this.sampleHeap = sampleHeap;
    }

    @Override
    public StageResult process(org.identigon.incognito.api.PipelineContext context) {
      long before = sampleHeap ? liveHeap() : 0;
      AtomicLong most = new AtomicLong(before);
      AtomicBoolean running = new AtomicBoolean(sampleHeap);
      Thread sampler =
          Thread.ofPlatform()
              .daemon()
              .start(() -> {
                while (running.get()) {
                  most.accumulateAndGet(liveHeap(), Math::max);
                  java.util.concurrent.locks.LockSupport.parkNanos(SAMPLE_EVERY_MILLIS * 1_000_000);
                }
              });
      long start = System.nanoTime();
      try {
        return stage.process(context);
      } finally {
        seconds = (System.nanoTime() - start) / 1e9;
        running.set(false);
        try {
          sampler.join();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        if (sampleHeap) {
          heldBytes = Math.max(most.get(), liveHeap()) - before;
        }
      }
    }

    private static long liveHeap() {
      MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
      memory.gc();
      return memory.getHeapMemoryUsage().getUsed();
    }
  }
}
