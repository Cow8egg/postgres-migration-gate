package gate;

import static gate.Database.*;
import static gate.Oracle.require;
import static gate.Traffic.finish;

import gate.Oracle.Write;
import java.nio.file.*;
import java.sql.*;
import java.util.concurrent.*;
import java.util.logging.*;

/** Disposable PostgreSQL migration drill. No external targets or database arguments. */
public final class Main {
  private final Connection admin;
  private final Database owner;
  private final Database legacy;
  private final Database next;
  private static final Write RACE = new Write(241, 16, -7);
  private static final Write DRAIN = new Write(242, 16, 99);
  private static final String INVALID = "503/42703";

  private Main(Connection c) throws SQLException {
    admin = c;
    owner = Database.create(c, "gate_owner");
    legacy = Database.create(c, "gate_v1");
    next = Database.create(c, "gate_v2");
    execute(
        c,
        "REVOKE CREATE ON SCHEMA public FROM PUBLIC; GRANT CREATE ON DATABASE postgres TO"
            + " gate_owner;CREATE SCHEMA approval; CREATE TABLE approval.deadline (id boolean"
            + " PRIMARY KEY CHECK(id),expires_at timestamptz NOT NULL);GRANT USAGE ON SCHEMA"
            + " approval TO gate_owner; GRANT SELECT ON approval.deadline TO gate_owner");
  }

  private void direct() throws Exception {
    owner.migrate("direct", 1);
    String replace =
        "ALTER TABLE direct.account ALTER COLUMN amount TYPE bigint USING amount*100; ALTER TABLE"
            + " direct.account RENAME COLUMN amount TO cents; GRANT SELECT, UPDATE(cents) ON"
            + " direct.account TO gate_v2";
    try (Connection blocker = legacy.open();
        Connection ddl = owner.open();
        Traffic traffic = new Traffic(legacy, next, "direct")) {
      blocker.setAutoCommit(false);
      execute(blocker, "SELECT id FROM direct.account WHERE id=1");
      execute(ddl, "SET lock_timeout='300ms'");
      long start = System.nanoTime();
      try {
        execute(ddl, replace);
        throw new IllegalStateException("expected conflicting lock");
      } catch (SQLException ex) {
        long ms = (System.nanoTime() - start) / 1000000;
        require(
            "55P03".equals(ex.getSQLState()) && ms >= 280 && ms < 3000,
            "lock timeout missing or outside bounds");
        System.out.printf(
            "BLOCK ALTER TABLE TYPE + RENAME amount: SELECT holds AccessShareLock, SQLSTATE 55P03"
                + " after %d ms%n",
            ms);
      }
      blocker.rollback();
      execute(ddl, replace);
      traffic.matrix("direct", INVALID, "ok");
      traffic.oracle.check(admin, "direct", "cents");
    }
  }

  private void baseline() throws Exception {
    owner.migrate("baseline", 1);
    try (Traffic t = new Traffic(legacy, next, "baseline")) {
      var v = t.oldApi;
      finish(t.start(0, v, v));
      t.expect(v, RACE);
      finish(t.start(1, v, v));
      t.expect(v, DRAIN);
      finish(t.start(2, v, v));
      finish(t.start(3, v, v));
      t.oracle.check(admin, "baseline", "amount*100");
      t.oracle.report("baseline");
    }
  }

  private void waitForWrite(long pid) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    try (PreparedStatement p =
        admin.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity WHERE usename IN ('gate_v1','gate_v2') AND ? ="
                + " ANY(pg_blocking_pids(pid))")) {
      p.setLong(1, pid);
      while (System.nanoTime() < end) {
        try (ResultSet rs = p.executeQuery()) {
          rs.next();
          if (rs.getInt(1) > 0) return;
        }
        Thread.sleep(5);
      }
    }
    throw new IllegalStateException("no HTTP writer observed waiting");
  }

  private static int batch(Connection c) throws SQLException {
    try (Statement st = c.createStatement()) {
      return st.executeUpdate(
          """
          WITH chunk AS (
            SELECT id FROM ledger.account WHERE cents IS NULL
            ORDER BY id LIMIT 16 FOR UPDATE SKIP LOCKED
          )
          UPDATE ledger.account a SET cents=a.amount*100 FROM chunk
          WHERE a.id=chunk.id AND a.cents IS NULL
          """);
    }
  }

  private void interruptBackfill(Traffic t) throws Exception {
    try (Connection worker = owner.open()) {
      require(batch(worker) == 16, "initial batch");
      worker.setAutoCommit(false);
      long pid = number(worker, "SELECT pg_backend_pid()");
      require(batch(worker) == 16, "second batch");
      var writing = t.async(t.oldApi, RACE);
      waitForWrite(pid);
      require(
          number(admin, "SELECT pg_terminate_backend(" + pid + ",2000)::int") == 1,
          "worker not terminated");
      writing.get(10, TimeUnit.SECONDS);
      require(
          number(admin, "SELECT count(*) FROM ledger.account WHERE cents IS NOT NULL") == 17,
          "unexpected rollback extent");
      require(
          number(admin, "SELECT cents FROM ledger.account WHERE id=16") == -91,
          "racing refund missing");
      System.out.println(
          "KILL backfill: 16 committed, 16 interrupted, blocked v1 refund committed");
    }
    var concurrent = t.start(0, t.oldApi, t.oldApi);
    try (Connection restart = owner.open()) {
      for (int i = 0; i < 100; i++) {
        batch(restart);
        if (number(restart, "SELECT count(*) FROM ledger.account WHERE cents IS NULL") == 0) break;
        Thread.sleep(10);
      }
      require(
          number(
                  restart,
                  "SELECT count(*) FROM ledger.account WHERE cents IS DISTINCT FROM amount*100")
              == 0,
          "backfill incomplete");
      execute(restart, "ALTER TABLE ledger.account VALIDATE CONSTRAINT consistent");
    }
    finish(concurrent);
  }

  private void denied(String state) {
    try {
      owner.migrate("ledger", 3);
    } catch (RuntimeException ex) {
      for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
        if (cause instanceof SQLException sql && state.equals(sql.getSQLState())) {
          System.out.println(
              "BLOCK cleanup "
                  + state
                  + (state.equals("P0101") ? " legacy writer" : " rollback window"));
          return;
        }
      }
      throw ex;
    }
    throw new IllegalStateException("premature contract migration");
  }

  private void rollback(Traffic t) throws Exception {
    try (Connection lock = owner.open()) {
      lock.setAutoCommit(false);
      execute(lock, "SELECT id FROM ledger.account WHERE id=16 FOR UPDATE");
      var pending = t.async(t.newApi, DRAIN);
      waitForWrite(number(lock, "SELECT pg_backend_pid()"));
      var group = t.start(2, t.oldApi, t.oldApi);
      // One legacy lane finishes while a v2 write is still being drained.
      group.getFirst().get(6, TimeUnit.SECONDS);
      require(!pending.isDone(), "v2 write finished before rollback");
      lock.commit();
      pending.get(10, TimeUnit.SECONDS);
      finish(group);
      System.out.println("ROLLBACK v2 -> v1: v1 served traffic before final v2 commit");
    }
  }

  private void verifyPrivileges() throws SQLException {
    try (Connection c = legacy.open()) {
      c.setAutoCommit(false);
      try {
        execute(c, "ALTER TABLE ledger.account ADD COLUMN forbidden integer");
        throw new IllegalStateException("service role can run DDL");
      } catch (SQLException ex) {
        require("42501".equals(ex.getSQLState()), "expected service DDL denial");
      } finally {
        c.rollback();
      }
    }
    require(
        number(
                admin,
                """
                SELECT (has_column_privilege('gate_v1','ledger.account','amount','UPDATE')
                  AND NOT has_column_privilege('gate_v1','ledger.account','cents','UPDATE')
                  AND has_column_privilege('gate_v2','ledger.account','cents','UPDATE')
                  AND NOT has_column_privilege('gate_v2','ledger.account','amount','UPDATE'))::int
                """)
            == 1,
        "write privileges too broad");
  }

  private void migrate() throws Exception {
    owner.migrate("ledger", 1);
    try (Traffic t = new Traffic(legacy, next, "ledger")) {
      t.invalid();
      t.matrix("legacy", "ok", INVALID);
      owner.migrate("ledger", 2);
      t.matrix("expanded", "ok", "409/pending");
      verifyPrivileges();
      interruptBackfill(t);
      t.matrix("backfilled", "ok", "ok");
      finish(t.start(1, t.oldApi, t.newApi));
      require(t.post(t.newApi, RACE).equals("409/23505"), "duplicate accepted");
      denied("P0101");
      rollback(t);
      t.oracle.check(admin, "ledger", "amount*100,cents");
      execute(
          admin,
          "INSERT INTO approval.deadline VALUES(true,clock_timestamp()+interval '1 hour'); REVOKE"
              + " UPDATE(amount) ON ledger.account FROM gate_v1");
      denied("P0101");
      try (Connection retired = legacy.open()) {
        execute(admin, "ALTER ROLE gate_v1 NOLOGIN");
        require(retired.isValid(1), "expected legacy session");
        denied("P0101");
      }
      denied("P0102");
      execute(admin, "UPDATE approval.deadline SET expires_at=clock_timestamp()");
      owner.migrate("ledger", 3);
      // Reopen login only for the negative compatibility probe in this isolated lab.
      execute(admin, "ALTER ROLE gate_v1 LOGIN");
      try {
        t.matrix("contracted", INVALID, "ok");
      } finally {
        execute(admin, "ALTER ROLE gate_v1 NOLOGIN");
      }
      finish(t.start(3, t.newApi, t.newApi));
      t.oracle.check(admin, "ledger", "cents");
      t.oracle.report("ledger");
    }
  }

  /**
   * Runs the isolated drill after initdb. Exits nonzero on any unexpected SQL or HTTP result.
   *
   * @param args exactly one argument, demo
   */
  public static void main(String[] args) {
    if (args.length != 1 || !"demo".equals(args[0])) {
      System.err.println("Usage: ./run demo");
      System.exit(2);
    }
    Logger.getLogger("").setLevel(Level.OFF);
    try {
      Path bootstrap = Path.of("/tmp/bootstrap");
      var root = new Database("postgres", Files.readString(bootstrap));
      Files.delete(bootstrap);
      try (Connection admin = root.open()) {
        var lab = new Main(admin);
        lab.direct();
        lab.baseline();
        lab.migrate();
      }
      System.out.println("PASS clean rollback before contract; v1 blocked afterward");
    } catch (Exception | LinkageError failure) {
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        String detail =
            cause instanceof SQLException sql
                ? " SQLSTATE=" + sql.getSQLState()
                : cause instanceof IllegalStateException ? " " + cause.getMessage() : "";
        System.err.println("FAIL " + cause.getClass().getSimpleName() + detail);
        if (cause.getStackTrace().length > 0) System.err.println(cause.getStackTrace()[0]);
      }
      System.exit(1);
    }
  }
}
