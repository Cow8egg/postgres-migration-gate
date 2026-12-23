package gate;

import com.sun.net.httpserver.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Loopback lab API. Each successful POST commits the receipt and balance together. */
final class AccountApi implements AutoCloseable {
  private static final Pattern PATH =
      Pattern.compile("/account/([0-9]{1,3})(?:/([1-9][0-9]{0,7})/(-?[0-9]{1,6}))?");
  private final HttpServer server;
  private final ExecutorService pool = Executors.newFixedThreadPool(6);
  private final Database db;
  private final boolean legacy;
  private final String table;

  AccountApi(Database db, boolean legacy, String schema) throws IOException {
    this.db = db;
    this.legacy = legacy;
    this.table = schema + ".account";
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
    server.createContext("/", this::handle);
    server.setExecutor(pool);
    server.start();
  }

  URI url(String path) {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      var m = PATH.matcher(exchange.getRequestURI().toASCIIString());
      if (!m.matches()
          || !exchange.getRequestMethod().equals(m.group(2) == null ? "GET" : "POST")
          || exchange.getRequestBody().read() != -1) {
        reply(exchange, 400, "invalid");
        return;
      }
      int id = Integer.parseInt(m.group(1));
      boolean write = m.group(2) != null;
      int delta = write ? Integer.parseInt(m.group(3)) : 0;
      if (id > 256 || Math.abs(delta) > 100000) {
        reply(exchange, 400, "range");
        return;
      }
      String result;
      try (Connection c = db.open()) {
        c.setAutoCommit(false);
        try {
          if (write) record(c, Integer.parseInt(m.group(2)), id, delta);
          result = balance(c, id, write, delta);
          if (result == null) c.rollback();
          else c.commit();
        } catch (SQLException ex) {
          c.rollback();
          throw ex;
        }
      } catch (SQLException ex) {
        String state = ex.getSQLState();
        reply(exchange, "23505".equals(state) ? 409 : 503, state);
        return;
      }
      reply(exchange, result == null ? 409 : 200, result == null ? "pending" : result);
    }
  }

  private void record(Connection c, int op, int id, int delta) throws SQLException {
    String sql = "INSERT INTO " + table.replace(".account", ".receipt") + " VALUES (?,?,?)";
    try (PreparedStatement p = c.prepareStatement(sql)) {
      p.setInt(1, op);
      p.setInt(2, id);
      p.setInt(3, delta);
      p.executeUpdate();
    }
  }

  private String balance(Connection c, int id, boolean write, int delta) throws SQLException {
    String col = legacy ? "amount" : "cents";
    String sql =
        write
            ? "UPDATE " + table + " SET " + col + "=" + col + "+? WHERE id=? RETURNING " + col
            : "SELECT " + col + " FROM " + table + " WHERE id=?";
    try (PreparedStatement p = c.prepareStatement(sql)) {
      if (write) {
        if (legacy) p.setBigDecimal(1, BigDecimal.valueOf(delta, 2));
        else p.setLong(1, delta);
      }
      p.setInt(write ? 2 : 1, id);
      try (ResultSet rs = p.executeQuery()) {
        if (!rs.next()) throw new SQLException("missing account", "02000");
        BigDecimal value = rs.getBigDecimal(1);
        return value == null
            ? null
            : Long.toString(value.movePointRight(legacy ? 2 : 0).longValueExact());
      }
    }
  }

  private static void reply(HttpExchange e, int status, String message) throws IOException {
    byte[] data = message.getBytes(StandardCharsets.US_ASCII);
    e.sendResponseHeaders(status, data.length);
    e.getResponseBody().write(data);
  }

  @Override
  public void close() {
    server.stop(0);
    pool.shutdownNow();
  }
}
