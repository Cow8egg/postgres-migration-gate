package gate;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Append-only HTTP acknowledgements. Expected balances never come from the API or SQL. */
final class Oracle {
  record Write(int operation, int account, int delta) {}

  private final Queue<Write> acknowledged = new ConcurrentLinkedQueue<>();
  private final Queue<Long> latency = new ConcurrentLinkedQueue<>();

  void append(Write write, long micros) {
    acknowledged.add(write);
    if (write.operation() < 9000) latency.add(micros);
  }

  static long percentile(long[] sorted, int percent) {
    return sorted[(sorted.length * percent + 99) / 100 - 1];
  }

  static void require(boolean ok, String reason) {
    if (!ok) throw new IllegalStateException(reason);
  }

  long[] expected(Set<Write> actual) {
    long[] balances = new long[257];
    for (int id = 0; id < balances.length; id++) balances[id] = id - 100;
    for (Write w : acknowledged) {
      require(actual.remove(w), "acknowledged write missing or changed");
      balances[w.account()] = Math.addExact(balances[w.account()], w.delta());
    }
    require(actual.isEmpty(), "unacknowledged write persisted");
    return balances;
  }

  void check(Connection db, String schema, String columns) throws SQLException {
    Set<Write> receipts = new HashSet<>();
    try (Statement st = db.createStatement();
        ResultSet rs =
            st.executeQuery("SELECT operation, account_id, delta FROM " + schema + ".receipt")) {
      while (rs.next()) receipts.add(new Write(rs.getInt(1), rs.getInt(2), rs.getInt(3)));
    }
    var balances = expected(receipts);
    int seen = 0, divergence = 0;
    try (Statement st = db.createStatement();
        ResultSet rs =
            st.executeQuery("SELECT id," + columns + " FROM " + schema + ".account ORDER BY id")) {
      while (rs.next()) {
        require(rs.getInt(1) == seen, "account gap");
        for (int i = 2; i <= rs.getMetaData().getColumnCount(); i++) {
          if (rs.getLong(i) != balances[seen] || rs.wasNull()) divergence++;
        }
        seen++;
      }
    }
    System.out.printf(
        "%s acknowledgements=%d missing=0 balances=%d divergence=%d%n",
        schema, acknowledged.size(), seen, divergence);
    require(seen == balances.length && divergence == 0, "incorrect balances");
  }

  void report(String schema) {
    long[] sorted = latency.stream().mapToLong(Long::longValue).sorted().toArray();
    require(sorted.length == 242, "incomplete workload");
    System.out.printf(
        "%s writes=%d latency_us p95=%d p99=%d max=%d%n",
        schema,
        sorted.length,
        percentile(sorted, 95),
        percentile(sorted, 99),
        percentile(sorted, 100));
  }
}
