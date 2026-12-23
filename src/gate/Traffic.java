package gate;

import static gate.Oracle.require;

import gate.Oracle.Write;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

final class Traffic implements AutoCloseable {
  final Oracle oracle = new Oracle();
  final AccountApi oldApi;
  final AccountApi newApi;
  private final HttpClient http =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(2))
          .build();
  private final ExecutorService lanes = Executors.newVirtualThreadPerTaskExecutor();
  private int probeId = 9000;

  Traffic(Database v1, Database v2, String schema) throws Exception {
    oldApi = new AccountApi(v1, true, schema);
    newApi = new AccountApi(v2, false, schema);
  }

  private String request(AccountApi api, String path, Write op) throws Exception {
    var builder = HttpRequest.newBuilder(api.url(path)).timeout(Duration.ofSeconds(12));
    if (op != null) builder.POST(HttpRequest.BodyPublishers.noBody());
    long start = System.nanoTime();
    var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) return response.statusCode() + "/" + response.body();
    if (op != null) oracle.append(op, (System.nanoTime() - start) / 1000);
    long result = Long.parseLong(response.body());
    if (path.equals("/account/0") || path.startsWith("/account/0/"))
      require(result == -100, "wrong HTTP amount");
    return "ok";
  }

  String post(AccountApi api, Write op) throws Exception {
    return request(api, "/account/" + op.account() + "/" + op.operation() + "/" + op.delta(), op);
  }

  void expect(AccountApi api, Write op) throws Exception {
    String status = post(api, op);
    require(status.equals("ok"), "write failed " + status);
  }

  private String probe(AccountApi api) throws Exception {
    String read = request(api, "/account/0", null);
    String write = post(api, new Write(probeId++, 0, 0));
    require(read.equals(write), "GET/POST disagree " + read + " " + write);
    return write;
  }

  void matrix(String stage, String v1, String v2) throws Exception {
    String left = probe(oldApi), right = probe(newApi);
    System.out.printf("%s GET+POST v1=%s v2=%s%n", stage, left, right);
    require(v1.equals(left) && v2.equals(right), "compatibility changed");
  }

  void invalid() throws Exception {
    for (String path :
        List.of(
            "/account/0/1/100001", "/account/999/1/10", "/account/1/2/0.1", "/account/-1/2/0")) {
      String status = request(oldApi, path, new Write(1, 1, 1));
      require(status.equals("400/range") || status.equals("400/invalid"), "bad payload accepted");
    }
  }

  Future<Void> async(AccountApi api, Write op) {
    return lanes.submit(
        () -> {
          expect(api, op);
          return null;
        });
  }

  // Fixed IDs, signs and hot accounts make the control workload identical across runs.
  List<Future<Void>> start(int phase, AccountApi first, AccountApi second) {
    List<Future<Void>> group = new ArrayList<>();
    for (int lane = 0; lane < 4; lane++) {
      final int index = lane;
      AccountApi api = lane % 2 == 0 ? first : second;
      group.add(
          lanes.submit(
              () -> {
                for (int i = 0; i < 15; i++) {
                  int id = phase * 60 + index * 15 + i + 1;
                  int account = i % 4 == 0 ? 5 : 1 + (id * 73) % 256;
                  expect(api, new Write(id, account, id % 3 == 0 ? -113 : 57));
                  require(request(api, "/account/" + account, null).equals("ok"), "read failed");
                }
                return null;
              }));
    }
    return group;
  }

  static void finish(List<Future<Void>> group) throws Exception {
    for (var f : group) f.get(60, TimeUnit.SECONDS);
  }

  @Override
  public void close() {
    lanes.shutdownNow();
    http.close();
    oldApi.close();
    newApi.close();
  }
}
