package gate;

import java.security.SecureRandom;
import java.sql.*;
import java.util.HexFormat;
import org.flywaydb.core.Flyway;

final class Database {
  private static final String URL =
      "jdbc:postgresql://127.0.0.1:5432/postgres?sslmode=disable&connectTimeout=3&socketTimeout=10&options=-c%20statement_timeout%3D8000";
  private final String user;
  private final String secret;

  Database(String user, String secret) {
    this.user = user;
    this.secret = secret;
  }

  Connection open() throws SQLException {
    return DriverManager.getConnection(URL, user, secret);
  }

  static Database create(Connection admin, String role) throws SQLException {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    String secret = HexFormat.of().formatHex(bytes);
    // CREATE ROLE cannot bind parameters. Names are compile-time constants and secrets hex.
    execute(admin, "CREATE ROLE " + role + " LOGIN PASSWORD '" + secret + "'");
    return new Database(role, secret);
  }

  static void execute(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  static long number(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      if (!rs.next()) throw new SQLException("missing result");
      return rs.getLong(1);
    }
  }

  void migrate(String schema, int stage) {
    var tool =
        Flyway.configure()
            .dataSource(URL, user, secret)
            .locations("classpath:sql")
            .schemas(schema)
            .defaultSchema(schema)
            .target(Integer.toString(stage))
            .initSql("SET lock_timeout = '2s'")
            .cleanDisabled(true)
            .load();
    tool.migrate();
    if (!tool.info().current().getVersion().toString().equals("" + stage))
      throw new IllegalStateException("wrong Flyway target");
  }
}
