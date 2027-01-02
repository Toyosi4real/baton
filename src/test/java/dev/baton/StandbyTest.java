package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A primary and a standby, each an engine with an API on a port of its own and a data folder of its own. */
class StandbyTest {
  @TempDir Path dir;
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<Server> all = new ArrayList<>();

  /** What the steps of every server here did, in one place, as an outside service would see it: idempotency key, then who called with it. */
  private final Map<String, List<String>> calls = new ConcurrentHashMap<>();
  private volatile boolean hang;      // a step called 'slow' works until it is interrupted, having had its effect
  private volatile boolean broken;    // a step called 'shaky' fails

  @AfterEach void stopAll() { all.forEach(Server::stop); }

  private final class Server {
    final String name;
    final Engine engine;
    Api api;

    Server(String name, int port, Engine.Following following, String key) throws IOException {
      this.name = name;
      Steps.Handler work = ctx -> {
        calls.computeIfAbsent(ctx.idempotencyKey(), k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(name);
        if (ctx.stepId().equals("slow") && hang) Thread.sleep(60_000);
        if (ctx.stepId().equals("slow")) Thread.sleep(ctx.params().path("ms").asLong(0));
        if (ctx.stepId().equals("shaky") && broken) throw new IllegalStateException("not now");
        return Json.obj().put("by", name);
      };
      engine = new Engine(dir.resolve(name), 16, 1000, Map.of("work", work), n -> null, new Reach(), following);
      try { api = new Api(engine, "127.0.0.1", port, key, false, "test"); } catch (IOException | RuntimeException e) { engine.close(); throw e; }
      all.add(this);
    }

    int port() { return api.port(); }
    URI url() { return URI.create("http://127.0.0.1:" + port()); }

    /** As near as an engine in this process gets to being killed: nothing it was doing is recorded. */
    void stop() { api.close(); engine.close(); }

    JsonNode call(String method, String path, String body, int status) throws Exception { return StandbyTest.this.call(url() + path, method, body, null, status); }
    String role() { return engine.standing().get("role").asText(); }
  }

  private JsonNode call(String url, String method, String body, String key, int status) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    if (key != null) b.header("Authorization", "Bearer " + key);
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), method + " " + url + ": " + r.body());
    return r.body().isEmpty() ? Json.obj() : Json.parse(r.body());
  }

  private Server primary(String name) throws IOException { return new Server(name, 0, null, null); }
  private Server primary(String name, int port) throws IOException { return new Server(name, port, null, null); }
  private Server standbyOf(Server p, String name) throws IOException { return standbyAt(p.url(), name, 0); }
  private Server standbyAt(URI url, String name, int port) throws IOException { return new Server(name, port, new Engine.Following(url, null), null); }

  private interface Check { boolean ok() throws Exception; }

  private static void until(String what, Check c) throws Exception {
    long deadline = System.currentTimeMillis() + 15_000;
    while (!c.ok()) {
      if (System.currentTimeMillis() > deadline) fail("waited too long until " + what);
      Thread.sleep(5);
    }
  }

  private static long seq(Server s) { return s.engine.standing().get("records").asLong(); }

  private static void level(Server p, Server s) throws Exception {
    p.engine.sync();
    until("the standby has caught up", () -> seq(s) == seq(p) && s.engine.standing().path("primary").path("connected").asBoolean());
  }

  private static JsonNode done(Server s, String run, String status) throws Exception {
    until(run + " is " + status, () -> s.engine.run(run).get("status").asText().equals(status));
    return s.engine.run(run);
  }

  private static String stepStatus(Server s, String run, String step) { return step(s.engine.run(run), step).get("status").asText(); }

  private static JsonNode step(JsonNode run, String id) {
    for (JsonNode s : run.get("steps")) if (s.get("id").asText().equals(id)) return s;
    throw new AssertionError("no step " + id);
  }

  /** A run as it reads, without what depends on when it is looked at. */
  private static String still(Engine e, String run) { return Json.text(e.run(run).without(List.of("now", "duration_ms"))); }

  private static List<String> ids(Engine e) {
    List<String> out = new ArrayList<>();
    e.listRuns(null, null, null, 500).get("runs").forEach(r -> out.add(r.get("id").asText()));
    return out;
  }

  private static String start(Server s, String workflow) { return s.engine.start(workflow, Json.obj().put("n", 1), null).run().get("id").asText(); }

  private static void save(Server s, String def) { s.engine.saveWorkflow(Json.parse(def)); }

  private static final String STOPPED = "{\"other_stopped\":true}";
  private static final String ASK = """
      {"name":"ask","steps":[{"id":"before","type":"work"},{"id":"go","type":"wait","needs":["before"],"params":{"signal":"go"}},{"id":"after","type":"work","needs":["go"]}]}""";
  private static final String SLOW = """
      {"name":"slow","steps":[{"id":"before","type":"work"},{"id":"slow","type":"work","needs":["before"],"params":{"ms":300}},{"id":"after","type":"work","needs":["slow"]}]}""";
  private static final String SHAKY = """
      {"name":"shaky","steps":[{"id":"shaky","type":"work","retry":{"max_attempts":50,"backoff_ms":400,"multiplier":1}}]}""";
  private static final String NAP = """
      {"name":"nap","steps":[{"id":"before","type":"work"},{"id":"nap","type":"sleep","needs":["before"],"params":{"duration_ms":1200}},{"id":"after","type":"work","needs":["nap"]}]}""";

  // ---------------------------------------------------------------- following

  @Test void aStandbyHasTheSameRunsAndStateAndDoesNothingItself() throws Exception {
    Server a = primary("a");
    save(a, ASK);
    String early = start(a, "ask");
    until("it waits", () -> stepStatus(a, early, "go").equals("WAITING"));
    a.engine.compact();   // what is there when the standby joins may have been rewritten already

    Server b = standbyOf(a, "b");
    level(a, b);
    save(a, NAP);
    save(a, SHAKY);
    broken = true;
    String nap = start(a, "nap"), shaky = start(a, "shaky"), finished = start(a, "ask");
    until("it waits", () -> stepStatus(a, finished, "go").equals("WAITING"));
    a.engine.signal(finished, "go", Json.obj().put("yes", true));
    done(a, finished, "COMPLETED");
    a.engine.setLimit("ask", 3, "ada");
    a.engine.pauseWorkflow("nap", "ada");
    done(a, nap, "COMPLETED");   // the standby knows of the sleep and must not be the one to end it
    until("it was tried a few times", () -> step(a.engine.run(shaky), "shaky").get("attempt").asInt() > 3);
    a.engine.cancel(shaky);
    level(a, b);

    assertEquals(ids(a.engine), ids(b.engine));
    for (String run : ids(a.engine)) assertEquals(still(a.engine, run), still(b.engine, run));
    assertEquals(Json.text(a.engine.workflows()), Json.text(b.engine.workflows()));
    assertEquals(Json.text(a.engine.audit(100)), Json.text(b.engine.audit(100)));
    assertEquals(3, b.engine.limits().get("workflows").get("ask").get("max_steps").asInt());
    for (List<String> who : calls.values()) assertFalse(who.contains("b"), "the standby ran a step");

    // Every call that would change something is refused, and says where to send it. Looking is allowed.
    String[][] changes = {{"POST", "/api/workflows", ASK}, {"DELETE", "/api/workflows/nap", null}, {"POST", "/api/workflows/ask/runs", "{}"}, {"POST", "/api/runs/" + early + "/signal", "{\"name\":\"go\"}"},
        {"POST", "/api/runs/" + early + "/cancel", null}, {"POST", "/api/runs/" + shaky + "/retry", null}, {"POST", "/api/runs/" + shaky + "/compensate", null}, {"POST", "/api/admin/engine/pause", null},
        {"POST", "/api/admin/compact", null}, {"POST", "/api/admin/keys", "{\"name\":\"x\"}"}, {"POST", "/api/admin/retention", "{\"days\":0}"}, {"DELETE", "/api/admin/standby", null},
        {"POST", "/api/admin/limits", "{\"max_steps\":1}"}, {"POST", "/api/admin/bulk", "{\"action\":\"cancel_waiting\",\"workflow\":\"ask\"}"}, {"POST", "/api/runs/run_unknown/cancel", null}};
    long before = seq(b);
    for (String[] c : changes) assertTrue(b.call(c[0], c[1], c[2], 503).get("error").asText().contains("is a standby: it follows " + a.url()), c[1]);
    assertThrows(Engine.NotPrimary.class, () -> b.engine.start("ask", Json.obj(), null));
    assertEquals(before, seq(b));
    assertEquals("WAITING", step(b.call("GET", "/api/runs/" + early, null, 200), "go").get("status").asText());
    assertEquals("standby", b.call("GET", "/api/health", null, 503).get("status").asText());
    assertEquals("ok", a.call("GET", "/api/health", null, 200).get("status").asText());
    assertTrue(a.engine.standing().get("standby").get("connected").asBoolean());
  }

  @Test void aStandbyThatWasStoppedCatchesUp() throws Exception {
    Server a = primary("a");
    save(a, ASK);
    Server b = standbyOf(a, "b");
    start(a, "ask");
    level(a, b);
    b.stop();
    String missed = start(a, "ask");
    // A record it had not finished writing when it was killed.
    Files.write(dir.resolve("b/journal.log"), new byte[] {0, 0, 1, 0, 9, 9, 9, 9, '{', '"'}, StandardOpenOption.APPEND);
    Server again = standbyOf(a, "b");
    level(a, again);
    assertEquals(still(a.engine, missed), still(again.engine, missed));
    assertEquals(Files.readAllLines(dir.resolve("a/journal.log"), java.nio.charset.StandardCharsets.ISO_8859_1), Files.readAllLines(dir.resolve("b/journal.log"), java.nio.charset.StandardCharsets.ISO_8859_1),
        "record for record, and not copied anew");
  }

  @Test void aStandbyTooFarBehindGetsAFullCopyAndSoDoesAnEmptyOne() throws Exception {
    Server a = primary("a");
    save(a, ASK);
    Server b = standbyOf(a, "b");
    level(a, b);
    b.stop();
    // More than goes into one answer.
    for (int i = 0; i < 30; i++) a.engine.start("ask", Json.obj().put("text", "x".repeat(200_000)).put("i", i), "k" + i);
    until("all wait", () -> a.engine.waiting().size() == 30);
    a.engine.compact();   // the records after those the standby had are no longer in the file as they were
    assertTrue(Files.size(dir.resolve("a/journal.log")) > Standby.BATCH);
    Server again = standbyOf(a, "b");
    level(a, again);
    assertEquals(30, ids(again.engine).size());
    for (String run : ids(a.engine)) assertEquals(still(a.engine, run), still(again.engine, run));

    // A connected standby goes on from where it was when the primary rewrites its journal, and may rewrite its own.
    a.engine.compact();
    again.engine.compact();
    start(a, "ask");
    level(a, again);
    assertEquals(ids(a.engine), ids(again.engine));
    try (var files = Files.list(dir.resolve("b"))) {
      assertEquals(List.of("journal.log", "standing.json"), files.map(f -> f.getFileName().toString()).sorted().toList());
    }

    again.stop();
    a.engine.forgetStandby("ada");
    Server empty = standbyOf(a, "c");
    level(a, empty);
    assertEquals(ids(a.engine), ids(empty.engine));
  }

  @Test void aStandbyWithAFullDiskGoesOnWhenThereIsRoom() throws Exception {
    Server a = primary("a");
    save(a, ASK);
    Server b = standbyOf(a, "b");
    level(a, b);
    RandomAccessFile[] old = new RandomAccessFile[1];
    FullDisk disk = FullDisk.under(b.engine.journal(), dir.resolve("b/journal.log"), old);
    disk.full = true;
    String run = start(a, "ask");
    until("it says so", () -> b.engine.standing().get("primary").path("problem").asText().contains("cannot write its journal"));
    disk.full = false;
    level(a, b);
    assertEquals(still(a.engine, run), still(b.engine, run));
    old[0].close();
  }

  // ---------------------------------------------------------------- the primary is gone

  @Test void afterAPromotionEveryRunGoesOnWhereItWas() throws Exception {
    Server a = primary("a");
    for (String def : List.of(ASK, NAP, SHAKY, SLOW)) save(a, def);
    Server b = standbyOf(a, "b");
    hang = broken = true;
    String ask = start(a, "ask"), nap = start(a, "nap"), shaky = start(a, "shaky"), slow = start(a, "slow");
    until("each is in the middle of something", () -> stepStatus(a, ask, "go").equals("WAITING") && stepStatus(a, nap, "nap").equals("WAITING")
        && step(a.engine.run(shaky), "shaky").get("attempt").asInt() >= 2 && calls.containsKey(slow + "/slow"));
    a.engine.sync();
    until("the standby knows", () -> stepStatus(b, slow, "slow").equals("RUNNING") && stepStatus(b, ask, "go").equals("WAITING") && stepStatus(b, nap, "nap").equals("WAITING"));
    a.stop();
    // Killed in the middle of writing a record: half of it is in the file, and was never sent.
    Files.write(dir.resolve("a/journal.log"), new byte[] {0, 0, 1, 0, 9, 9, 9, 9, '{', '"'}, StandardOpenOption.APPEND);
    hang = broken = false;

    String why = b.call("POST", "/api/admin/promote", null, 409).get("error").asText();
    assertTrue(why.contains("was not reached") && why.contains("other_stopped"), why);
    assertEquals("standby", b.role(), "it is not promoted without somebody's word that the other one is stopped");
    JsonNode out = b.call("POST", "/api/admin/promote", STOPPED, 200);
    assertEquals("primary", out.get("role").asText());
    assertEquals(4, out.get("resumed_runs").asInt());
    assertEquals("ok", b.call("GET", "/api/health", null, 200).get("status").asText());

    b.call("POST", "/api/runs/" + ask + "/signal", "{\"name\":\"go\"}", 200);
    for (String run : List.of(ask, nap, shaky, slow)) done(b, run, "COMPLETED");
    for (String run : List.of(ask, nap, slow)) {
      assertEquals(List.of("a"), calls.get(run + "/before"), "what was done is not done again");
      assertEquals(List.of("b"), calls.get(run + "/after"));
    }
    // The step that was in flight was called again with the key it had, so the service it calls can tell.
    assertEquals(List.of("a", "b"), calls.get(slow + "/slow"));
    JsonNode tries = step(b.engine.run(slow), "slow").get("attempts");
    assertEquals(2, tries.size());
    assertTrue(tries.get(0).get("interrupted").asBoolean());
    assertEquals("engine.promote", b.engine.audit(1).get(0).get("action").asText());
  }

  /** The records of a journal, each as it is written. */
  private static List<byte[]> records(Path file, Path scratch) throws IOException {
    Files.createDirectories(scratch);
    Files.copy(file, scratch.resolve("journal.log"));
    List<byte[]> out = new ArrayList<>();
    Journal.open(scratch.resolve("journal.log"), out::add).close();
    return out;
  }

  @Test void whereverTheLineBreaksTheRestIsDoneExactlyOnce() throws Exception {
    Server a = primary("a");
    save(a, """
        {"name":"all","steps":[{"id":"one","type":"work"},
          {"id":"each","type":"map","needs":["one"],"params":{"over":[1,2],"max_at_once":1},"each":{"type":"work"}},
          {"id":"nap","type":"sleep","needs":["each"],"params":{"duration_ms":1}},
          {"id":"two","type":"work","needs":["nap"]},{"id":"three","type":"work","needs":["one"]}]}""");
    Server b = standbyOf(a, "b");
    level(a, b);
    long joined = seq(a);
    String run = start(a, "all");
    done(a, run, "COMPLETED");
    a.engine.sync();
    a.stop();
    b.stop();
    List<byte[]> records = records(dir.resolve("a/journal.log"), dir.resolve("read"));
    List<String> work = List.of("one", "each/0", "each/1", "two", "three");
    for (int n = (int) joined + 1; n <= records.size(); n++) {
      Path folder = dir.resolve("cut" + n);
      Files.createDirectories(folder);
      try (Journal j = Journal.open(folder.resolve("journal.log"), r -> { })) { for (byte[] r : records.subList(0, n)) j.append(r); }
      new Mark("standby", "srv_0123456789abcdef", a.url().toString(), 0).write(folder);
      java.util.Set<String> recorded = new java.util.HashSet<>();
      for (byte[] r : records.subList(0, n)) { JsonNode e = Json.parse(r); if (e.get("t").asText().equals("step_completed")) recorded.add(e.get("step").asText()); }
      calls.clear();
      Server c = standbyAt(a.url(), "cut" + n, 0);
      c.engine.promote(true, "ada");
      JsonNode r = done(c, run, "COMPLETED");
      for (String step : work) assertEquals(recorded.contains(step) ? 0 : 1, calls.getOrDefault(run + "/" + step, List.of()).size(), step + " after " + n + " records");
      assertEquals(2, step(r, "each").get("output").size());
      c.stop();
    }
  }

  @Test void aPrimaryKilledAsAProcessIsReplaced() throws Exception { replaced(true); }

  /** Stopped as a service manager does it, it finishes the step it is running and sends the result on before it goes. */
  @Test void aPrimaryThatIsStoppedInAnOrderlyWaySendsItsLastResults() throws Exception { replaced(false); }

  private void replaced(boolean killed) throws Exception {
    Map<String, Integer> seen = new ConcurrentHashMap<>();
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    HttpServer service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    service.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    service.createContext("/", x -> {
      int n = seen.merge(x.getRequestHeaders().getFirst("Idempotency-Key"), 1, Integer::sum);
      try (x) {
        if (x.getRequestURI().getPath().equals("/charge") && n == 1) release.await(20, TimeUnit.SECONDS);   // it took effect, and the answer never arrives
        x.sendResponseHeaders(204, -1);
      } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    });
    service.start();
    int there = service.getAddress().getPort(), port;
    try (java.net.ServerSocket free = new java.net.ServerSocket(0)) { port = free.getLocalPort(); }
    Process p = new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-cp", System.getProperty("java.class.path"), "dev.baton.Main", "serve",
        "--port", "" + port, "--data", dir.resolve("a").toString(), "--allow-http", "127.0.0.1:" + there).redirectErrorStream(true).redirectOutput(dir.resolve("a.log").toFile()).start();
    Engine engine = null;
    try {
      String url = "http://127.0.0.1:" + port;
      until("it listens", () -> { try { call(url + "/api/health", "GET", null, null, 200); return true; } catch (IOException e) { return false; } });
      call(url + "/api/workflows", "POST", """
          {"name":"pay","steps":[{"id":"reserve","type":"http","params":{"method":"POST","url":"http://127.0.0.1:%d/reserve"}},
            {"id":"charge","type":"http","needs":["reserve"],"params":{"method":"POST","url":"http://127.0.0.1:%d/charge"}},
            {"id":"ok","type":"wait","needs":["charge"],"params":{"signal":"ok"}},
            {"id":"ship","type":"http","needs":["ok"],"params":{"method":"POST","url":"http://127.0.0.1:%d/ship"}}]}""".formatted(there, there, there), null, 201);
      engine = new Engine(dir.resolve("b"), 8, 1000, null, n -> null, Reach.allowing("127.0.0.1:" + there), new Engine.Following(URI.create(url), null));
      String run = call(url + "/api/workflows/pay/runs", "POST", "{}", null, 201).get("id").asText();
      Engine b = engine;
      until("the charge is being made, and the standby knows", () -> seen.containsKey(run + "/charge") && b.listRuns(null, null, null, 9).get("runs").size() == 1
          && step(b.run(run), "charge").get("status").asText().equals("RUNNING"));
      if (killed) {
        p.destroyForcibly().waitFor();
      } else {
        p.destroy();
        until("it takes no more", () -> { try { call(url + "/api/workflows/pay/runs", "POST", "{}", null, 503); return true; } catch (AssertionError e) { return false; } });
        release.countDown();
        assertTrue(p.waitFor(20, TimeUnit.SECONDS));
        assertEquals("COMPLETED", step(b.run(run), "charge").get("status").asText(), Files.readString(dir.resolve("a.log")));
      }
      b.promote(true, "ada");
      until("it waits", () -> step(b.run(run), "ok").get("status").asText().equals("WAITING"));
      b.signal(run, "ok", null);
      until("it is done", () -> b.run(run).get("status").asText().equals("COMPLETED"));
      assertEquals(Map.of(run + "/reserve", 1, run + "/charge", killed ? 2 : 1, run + "/ship", 1), seen);
    } finally {
      release.countDown();
      p.destroyForcibly();
      if (engine != null) engine.close();
      service.stop(0);
    }
  }

  /** What the README says about the window: records the primary had confirmed to a client, but not yet sent to the standby. */
  @Test void whatThePrimaryHadNotSentIsMissingAfterwardsAndIsKeptInItsOwnFolder() throws Exception {
    Server a = primary("a");
    int port = a.port();
    save(a, ASK);
    Server b = standbyOf(a, "b");
    String known = start(a, "ask");
    until("it waits", () -> stepStatus(a, known, "go").equals("WAITING"));
    level(a, b);
    b.stop();
    JsonNode lost = a.call("POST", "/api/workflows/ask/runs", "{\"key\":\"order-7\"}", 201);   // confirmed, and the client believes it
    String id = lost.get("id").asText();
    a.engine.signal(known, "go", null);
    done(a, known, "COMPLETED");
    a.stop();

    Server b2 = standbyAt(URI.create("http://127.0.0.1:" + port), "b", 0);
    b2.call("POST", "/api/admin/promote", STOPPED, 200);
    b2.call("GET", "/api/runs/" + id, null, 404);
    assertEquals("WAITING", stepStatus(b2, known, "go"), "the signal is lost as well, so the run waits for it again");
    JsonNode second = b2.call("POST", "/api/workflows/ask/runs", "{\"key\":\"order-7\"}", 201);   // sent again with its key, it is started once here
    assertFalse(second.get("id").asText().equals(id));
    b2.call("POST", "/api/runs/" + known + "/signal", "{\"name\":\"go\"}", 200);
    done(b2, known, "COMPLETED");
    assertEquals(List.of("a", "b"), calls.get(known + "/after"), "done by both, under the same idempotency key");

    // Nothing is destroyed: the old primary still shows what it had, and keeps it when it becomes the standby.
    Server a2 = primary("a", port);
    assertEquals(200, a2.call("GET", "/api/runs/" + id, null, 200).isObject() ? 200 : 0);
    a2.stop();
    Server a3 = standbyOf(b2, "a");
    level(b2, a3);
    assertEquals(ids(b2.engine), ids(a3.engine));
    Path aside;
    try (var files = Files.list(dir.resolve("a"))) { aside = files.filter(f -> f.getFileName().toString().startsWith("journal.log.superseded-")).findFirst().orElseThrow(); }
    assertTrue(Files.readString(aside, java.nio.charset.StandardCharsets.ISO_8859_1).contains(id));
  }

  // ---------------------------------------------------------------- the old primary comes back

  @Test void anOldPrimaryThatComesBackDoesNoWorkAndChangesNothing() throws Exception {
    Server a = primary("a");
    int port = a.port();
    save(a, NAP);
    save(a, ASK);
    Server b = standbyOf(a, "b");
    String nap = start(a, "nap"), ask = start(a, "ask");
    until("it sleeps", () -> stepStatus(a, nap, "nap").equals("WAITING") && stepStatus(a, ask, "go").equals("WAITING"));
    level(a, b);
    a.stop();
    // Cut off from the new primary it cannot know, and still does not begin.
    Server cut = primary("a", 0);
    assertEquals("held", cut.role());
    Thread.sleep(1300);   // the sleep would have ended
    assertEquals("WAITING", stepStatus(cut, nap, "nap"));
    assertTrue(cut.call("POST", "/api/workflows/ask/runs", "{}", 503).get("error").asText().contains("does not know whether the standby was promoted"));
    cut.call("POST", "/api/runs/" + ask + "/signal", "{\"name\":\"go\"}", 503);
    assertEquals("held", cut.call("GET", "/api/health", null, 503).get("status").asText());
    assertEquals(409, 409 + cut.call("POST", "/api/admin/promote", null, 409).path("none").asInt());
    cut.stop();

    b.engine.promote(true, "ada");
    done(b, nap, "COMPLETED");
    String later = start(b, "ask");
    // Where the new primary can reach it, it is told, and remembers across restarts.
    Server back = primary("a", port);
    until("it has been told", () -> back.role().equals("superseded"));
    assertTrue(back.call("POST", "/api/workflows/ask/runs", "{}", 503).get("error").asText().contains("promoted in place of this one"));
    back.stop();
    Server still = primary("a", 0);
    assertEquals("superseded", still.role());
    still.call("POST", "/api/runs/" + ask + "/signal", "{\"name\":\"go\"}", 503);
    // A server that was replaced cannot be followed either, so its older journal does not spread.
    Server c = standbyOf(still, "c");
    until("it is refused", () -> c.engine.standing().get("primary").path("problem").asText().contains("promoted in place"));
    c.stop();
    still.stop();
    assertEquals(List.of("a"), calls.get(nap + "/before"));
    assertEquals(List.of("b"), calls.get(nap + "/after"), "done by one of the two, once");

    Server a2 = standbyAt(b.url(), "a", port);
    level(b, a2);
    assertEquals(ids(b.engine), ids(a2.engine));
    assertEquals(still(b.engine, later), still(a2.engine, later));

    // The new primary, started just as it was when it was the standby, does not go back to following.
    b.stop();
    Server b2 = standbyAt(URI.create("http://127.0.0.1:" + port), "b", b.port());
    until("its standby has called", () -> b2.role().equals("primary"));
    b2.engine.signal(ask, "go", null);
    done(b2, ask, "COMPLETED");
    level(b2, a2);
    // And back again.
    a2.call("POST", "/api/admin/promote", null, 200);
    assertEquals("superseded", b2.role());
    assertEquals(3, a2.engine.standing().get("era").asInt());
    a2.engine.signal(later, "go", null);
    done(a2, later, "COMPLETED");
  }

  @Test void aPrimaryThatWasOnlyCutOffStopsWhenItIsTold() throws Exception {
    Server a = primary("a");
    int port = a.port();
    save(a, SLOW);
    Server b = standbyOf(a, "b");
    hang = true;
    String run = start(a, "slow");
    until("the step runs", () -> calls.containsKey(run + "/slow"));
    level(a, b);
    a.api.close();   // the engine goes on; nobody can reach it
    hang = false;
    b.engine.promote(true, "ada");
    done(b, run, "COMPLETED");
    assertEquals("primary", a.role(), "until it is told it cannot know");
    a.api = new Api(a.engine, "127.0.0.1", port, null, false, "test");
    until("it has been told", () -> a.role().equals("superseded"));
    until("its step has been interrupted", () -> a.engine.working() == 0);
    assertEquals("RUNNING", stepStatus(a, run, "slow"), "and recorded nothing more");
    assertThrows(Engine.NotPrimary.class, () -> a.engine.start("slow", null, null));
    until("the new one knows", () -> !b.engine.standing().has("other_not_told"));
  }

  @Test void aPrimaryThatRestartsGoesOnOnceItsStandbyCalls() throws Exception {
    Server a = primary("a");
    int port = a.port();
    save(a, SLOW);
    Server b = standbyOf(a, "b");
    hang = true;
    String run = start(a, "slow");
    until("the step runs", () -> calls.containsKey(run + "/slow"));
    level(a, b);
    a.stop();
    hang = false;
    Server a2 = primary("a", port);
    done(a2, run, "COMPLETED");
    assertEquals(List.of("a", "a"), calls.get(run + "/slow"));
    level(a2, b);
    assertEquals(still(a2.engine, run), still(b.engine, run));

    // With the standby gone as well, a person has to say so.
    b.stop();
    a2.stop();
    Server a3 = primary("a", port);
    assertEquals("held", a3.role());
    a3.call("POST", "/api/admin/promote", STOPPED, 200);
    assertEquals("primary", a3.role());
    done(a3, start(a3, "slow"), "COMPLETED");
    // The standby that was missing finds its place again.
    Server b2 = standbyAt(URI.create("http://127.0.0.1:" + port), "b", 0);
    level(a3, b2);
    assertEquals(ids(a3.engine), ids(b2.engine));
  }

  // ---------------------------------------------------------------- changing places

  @Test void aPrimaryThatCanBeReachedStepsDownFirstAndNothingIsMissing() throws Exception {
    Server a = primary("a");
    save(a, SLOW);
    save(a, ASK);
    Server b = standbyOf(a, "b");
    level(a, b);
    String slow = start(a, "slow"), ask = start(a, "ask");
    until("the step runs", () -> calls.containsKey(slow + "/slow"));
    JsonNode out = b.call("POST", "/api/admin/promote", null, 200);
    assertTrue(out.get("handed_over").asBoolean());
    assertEquals("superseded", a.role());
    done(b, slow, "COMPLETED");
    assertEquals(List.of("a"), calls.get(slow + "/slow"), "it was let finish, and was not done again");
    assertEquals(List.of("b"), calls.get(slow + "/after"));
    b.engine.signal(ask, "go", null);
    done(b, ask, "COMPLETED");
    a.call("POST", "/api/workflows/ask/runs", "{}", 503);
    b.call("POST", "/api/admin/promote", null, 409);
  }

  @Test void aPromotionThatCouldNotFetchEverythingIsTriedAgain() throws Exception {
    Server a = primary("a");
    save(a, ASK);
    Server b = standbyOf(a, "b");
    level(a, b);
    String run = start(a, "ask");
    until("it waits", () -> stepStatus(a, run, "go").equals("WAITING"));
    level(a, b);
    // It steps down, and the line breaks before the standby has heard.
    a.engine.stepDown(Mark.read(dir.resolve("b")).server(), a.engine.history(), 0);
    until("the standby says so", () -> b.engine.standing().get("primary").path("problem").asText().contains("stepped down for this server"));
    assertEquals("standby", b.role());
    assertTrue(b.engine.promote(false, "ada").get("handed_over").asBoolean());
    b.engine.signal(run, "go", null);
    done(b, run, "COMPLETED");
  }

  // ---------------------------------------------------------------- what is refused

  @Test void followingTakesAnAdminKey() throws Exception {
    Server a = new Server("a", 0, null, "start-up");
    save(a, ASK);
    String admin = a.engine.createKey("standby", Engine.Role.ADMIN, true, "ada").get("key").asText();
    for (Engine.Role less : List.of(Engine.Role.READ, Engine.Role.OPERATE)) {
      String key = a.engine.createKey(less.word(), less, true, "ada").get("key").asText();
      Server b = new Server("b" + less.word(), 0, new Engine.Following(a.url(), key), null);
      until("it is refused", () -> b.engine.standing().get("primary").path("problem").asText().contains("needs a key with the role admin"));
      assertEquals(0, b.engine.workflows().get("workflows").size());
      b.stop();
    }
    Server none = new Server("none", 0, new Engine.Following(a.url(), null), null);
    until("it is refused", () -> none.engine.standing().get("primary").path("problem").asText().contains("needs a key"));
    none.stop();
    assertFalse(a.engine.standing().has("standby"));

    Server b = new Server("b", 0, new Engine.Following(a.url(), admin), null);
    level(a, b);
    // The keys came with the journal: whoever could administer the primary can promote the standby, and nobody else.
    call(b.url() + "/api/admin/promote", "POST", null, null, 401);
    call(b.url() + "/api/admin/promote", "POST", null, admin, 200);
    for (String file : List.of("a", "b")) assertFalse(Files.readString(dir.resolve(file + "/journal.log"), java.nio.charset.StandardCharsets.ISO_8859_1).contains(admin));
    assertFalse(Files.exists(dir.resolve("b/standing.json")));
    assertFalse(Files.readString(dir.resolve("a/standing.json")).contains(admin));
  }

  @Test void oneStandbyAtATimeAndOnlyOfTheSameJournal() throws Exception {
    Server a = primary("a");
    save(a, ASK);
    Server b = standbyOf(a, "b");
    level(a, b);
    Server c = standbyOf(a, "c");
    until("it is refused", () -> c.engine.standing().get("primary").path("problem").asText().contains("already has a standby"));
    assertTrue(assertThrows(Engine.Conflict.class, () -> c.engine.promote(true, "ada")).getMessage().contains("nothing to carry on with"));
    b.stop();
    a.call("DELETE", "/api/admin/standby", null, 200);
    level(a, c);
    c.stop();

    // A standby's folder is not started as an engine by mistake.
    assertTrue(assertThrows(IOException.class, () -> primary("c")).getMessage().contains("--follow " + a.url()));
    // Nor does following replace a journal that has nothing to do with the primary's.
    Server other = primary("other");
    save(other, ASK);
    String own = start(other, "ask");
    other.stop();
    assertTrue(assertThrows(IOException.class, () -> standbyOf(a, "other")).getMessage().contains("has never had a standby"));
    Server o = primary("other");
    assertNotNull(o.engine.run(own));
    Server p = standbyOf(o, "p");
    level(o, p);
    p.stop();
    a.call("DELETE", "/api/admin/standby", null, 200);
    Server wrong = standbyOf(a, "p");
    until("it is refused", () -> wrong.engine.standing().get("primary").path("problem").asText().contains("not the one this standby has a copy of"));
    assertNotNull(wrong.engine.run(own));
  }

  @Test void aPrimaryPutBackToAnOlderCopyOfItsDiskDoesNotUndoTheStandby() throws Exception {
    Server a = primary("a");
    int port = a.port();
    save(a, ASK);
    Server b = standbyOf(a, "b");
    level(a, b);
    a.stop();
    byte[] older = Files.readAllBytes(dir.resolve("a/journal.log"));
    Server a2 = primary("a", port);
    until("it goes on", () -> a2.role().equals("primary"));
    String run = start(a2, "ask");
    until("it waits", () -> stepStatus(a2, run, "go").equals("WAITING"));
    level(a2, b);
    a2.stop();
    Files.write(dir.resolve("a/journal.log"), older);
    Server a3 = primary("a", port);
    until("the standby sees it", () -> b.engine.standing().get("primary").path("problem").asText().contains("lacks records that this standby has"));
    assertEquals("held", a3.role(), "and it does not go to work with what it has");
    assertNotNull(b.engine.run(run));
  }
}
