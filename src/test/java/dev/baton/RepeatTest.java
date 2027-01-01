package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Steps that run again until what they return is what was waited for. */
class RepeatTest {
  @TempDir Path dir;
  private HttpServer server;
  private final List<String> keys = new CopyOnWriteArrayList<>();   // the Idempotency-Key of each call, in order
  /** What the server answers the nth call with: a state, or a status such as "503". */
  private volatile IntFunction<String> answers = n -> "pending";

  @BeforeEach void up() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", x -> {
      keys.add(x.getRequestHeaders().getFirst("Idempotency-Key"));
      String say = answers.apply(keys.size());
      boolean error = say.matches("\\d{3}");
      byte[] b = (error ? "no" : "{\"state\":\"" + say + "\",\"call\":" + keys.size() + "}").getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().set("Content-Type", "application/json");
      x.sendResponseHeaders(error ? Integer.parseInt(say) : 200, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    server.start();
  }

  @AfterEach void down() { server.stop(0); }

  private Engine engine(Path at) throws Exception { return new Engine(at, 8, 100, null, Reach.allowing("127.0.0.1")); }

  /** Polls the server until it says it is ready, then passes on which call that was. */
  private JsonNode poll(int most, long delayMs, String more) {
    return Json.parse("""
        {"name":"export","steps":[
          {"id":"poll","type":"http","params":{"url":"http://127.0.0.1:%d/export"}%s,
           "repeat":{"until":"steps.poll.output.body.state == input.want","max_times":%d,"delay_ms":%d}},
          {"id":"use","type":"transform","needs":["poll"],"params":{"output":"{{steps.poll.output.body.call}}"}}]}""".formatted(server.getAddress().getPort(), more, most, delayMs));
  }

  private static String start(Engine e) { return e.start("export", Json.parse("{\"want\":\"ready\"}"), null).run().get("id").asText(); }

  private interface Check { boolean of(JsonNode run); }

  private static JsonNode await(Engine e, String id, Check until) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (!until.of(e.run(id))) {
      if (System.currentTimeMillis() > deadline) fail("the run stayed as it was: " + e.run(id));
      Thread.sleep(5);
    }
    return e.run(id);
  }

  private static JsonNode await(Engine e, String id, String status) throws InterruptedException { return await(e, id, r -> r.get("status").asText().equals(status)); }

  private static List<String> events(JsonNode run, String step) {
    List<String> out = new ArrayList<>();
    for (JsonNode h : run.get("history")) if (h.path("step").asText().equals(step)) out.add(h.get("t").asText());
    return out;
  }

  @Test void anHttpStepIsPolledUntilItAnswersReady() throws Exception {
    answers = n -> n < 4 ? "pending" : "ready";
    try (Engine e = engine(null)) {
      e.saveWorkflow(poll(10, 40, ""));
      String id = start(e);
      JsonNode r = await(e, id, "COMPLETED"), poll = r.get("steps").get(0);
      assertEquals(4, keys.size());
      assertEquals(4, r.get("steps").get(1).get("output").asInt(), "the step after it gets the answer that was ready");
      assertEquals(4, poll.get("times").asInt());
      assertEquals(10, poll.get("repeat").get("max_times").asInt());
      // Recorded like any other step: every call is an attempt, with what it was answered.
      assertEquals(List.of("step_started", "step_repeated", "step_started", "step_repeated", "step_started", "step_repeated", "step_started", "step_completed"), events(r, "poll"));
      for (JsonNode h : r.get("history")) if (h.get("t").asText().equals("step_repeated")) assertEquals("pending", h.get("output").get("body").get("state").asText());
      JsonNode tries = poll.get("attempts");
      for (int i = 0; i < 4; i++) {
        assertEquals(i < 3, tries.get(i).path("repeated").asBoolean());
        if (i > 0) assertTrue(tries.get(i).get("start").asLong() - tries.get(i - 1).get("end").asLong() >= 38, tries.toString());
      }
      // Each time asks anew, and a server that keeps answers by key must not repeat the first one.
      assertEquals(List.of(id + "/poll", id + "/poll/2", id + "/poll/3", id + "/poll/4"), keys);
      assertEquals(0, e.stats().get("totals").get("retries").asInt(), "running again after a success is no retry");
    }
  }

  @Test void itStopsAtItsMaximumAndFailsTheRun() throws Exception {
    try (Engine e = engine(null)) {
      e.saveWorkflow(poll(3, 0, ""));
      String id = start(e);
      JsonNode r = await(e, id, "FAILED"), poll = r.get("steps").get(0);
      assertEquals("step 'poll' failed: it ran 3 times, the most it may, and its 'until' was still false: steps.poll.output.body.state == input.want", r.get("error").asText());
      assertEquals("pending", poll.get("output").get("body").get("state").asText(), "the last answer is kept to look at");
      assertEquals("CANCELLED", r.get("steps").get(1).get("status").asText());
      Thread.sleep(100);
      assertEquals(3, keys.size());

      // Retrying the run gives the step its whole number again, and the calls stay distinct.
      answers = n -> n == 5 ? "ready" : "pending";
      e.retry(id);
      assertEquals(2, await(e, id, "COMPLETED").get("steps").get(0).get("times").asInt());
      assertEquals(List.of(id + "/poll", id + "/poll/2", id + "/poll/3", id + "/poll/4", id + "/poll/5"), keys);
    }
  }

  @Test void aCallThatFailsIsRetriedWithoutCountingAsATime() throws Exception {
    answers = n -> switch (n) { case 1, 2, 4, 5 -> "503"; case 3 -> "pending"; default -> "ready"; };
    try (Engine e = engine(null)) {
      // Two failures before each answer: three attempts each time, and not three in all.
      e.saveWorkflow(poll(2, 0, ",\"retry\":{\"max_attempts\":3,\"backoff_ms\":5}"));
      String id = start(e);
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals(2, r.get("steps").get(0).get("times").asInt());
      assertEquals(List.of(id + "/poll", id + "/poll", id + "/poll", id + "/poll/2", id + "/poll/2", id + "/poll/2"), keys);
      assertEquals(4, e.stats().get("totals").get("retries").asInt());
      // When the retries of one time are used up the step has failed, however many times it had left.
      answers = n -> "503";
      assertTrue(await(e, start(e), "FAILED").get("error").asText().contains("HTTP 503"));
    }
  }

  @Test void itCarriesOnCountingAfterARestart() throws Exception {
    String id;
    try (Engine e = engine(dir)) {
      e.saveWorkflow(poll(3, 400, ""));
      id = start(e);
      JsonNode poll = await(e, id, r -> r.get("steps").get(0).path("times").asInt() == 1).get("steps").get(0);
      assertEquals("WAITING", poll.get("status").asText());
      assertEquals("repeat", poll.get("wait_kind").asText());
    }
    int before = keys.size();
    try (Engine e = engine(dir)) {
      JsonNode r = await(e, id, "FAILED");
      assertEquals(3, r.get("steps").get(0).get("times").asInt());
      assertEquals(1, before);
      assertEquals(List.of(id + "/poll", id + "/poll/2", id + "/poll/3"), keys);
      e.compact();
    }
    try (Engine e = engine(dir)) { assertEquals("FAILED", e.run(id).get("status").asText()); }
  }

  /** As if the process had died after each record in turn. */
  @Test void aStopAtAnyPointNeverLetsItRunMoreThanItsMaximum() throws Exception {
    Path whole = dir.resolve("whole");
    String id;
    try (Engine e = engine(whole)) {
      e.saveWorkflow(poll(3, 0, ""));
      id = start(e);
      await(e, id, "FAILED");
    }
    List<byte[]> records = new ArrayList<>();
    try (Journal j = Journal.open(whole.resolve("journal.log"), records::add)) { assertTrue(j.size() > 0); }
    for (int n = 2; n <= records.size(); n++) {
      Path cut = dir.resolve("cut" + n);
      Files.createDirectories(cut);
      try (Journal j = Journal.open(cut.resolve("journal.log"), b -> { })) { for (byte[] r : records.subList(0, n)) j.append(r); }
      try (Engine e = engine(cut)) {
        JsonNode r = await(e, id, "FAILED");
        assertEquals(3, r.get("steps").get(0).get("times").asInt(), "cut after " + n + " records");
        assertEquals(2, events(r, "poll").stream().filter("step_repeated"::equals).count());
      }
    }
  }

  @Test void aPausedEngineDoesNotRepeatUntilItIsResumed() throws Exception {
    try (Engine e = engine(null)) {
      e.saveWorkflow(poll(100, 150, ""));
      String id = start(e);
      await(e, id, r -> r.get("steps").get(0).path("times").asInt() == 1);
      e.pauseEngine("test");
      int calls = keys.size();
      Thread.sleep(400);
      assertEquals(calls, keys.size());
      answers = n -> "ready";
      e.resumeEngine("test");
      await(e, id, "COMPLETED");
      assertEquals(calls + 1, keys.size());
    }
  }

  @Test void cancellingOrRunningOutOfTimeEndsIt() throws Exception {
    try (Engine e = engine(null)) {
      e.saveWorkflow(poll(1000, 60_000, ""));
      String id = start(e);
      await(e, id, r -> r.get("steps").get(0).path("times").asInt() == 1);
      int timers = e.timersSet();
      e.cancel(id);
      assertEquals("CANCELLED", e.run(id).get("steps").get(0).get("status").asText());
      assertEquals(timers - 1, e.timersSet(), "its timer goes with it");

      e.saveWorkflow(((com.fasterxml.jackson.databind.node.ObjectNode) poll(1000, 20, "")).put("timeout_ms", 200));
      assertEquals("the run took longer than the 200 ms it may", await(e, start(e), "FAILED").get("error").asText());
    }
  }

  @Test void aStepOfOnesOwnIsToldWhichTimeItIs() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    Steps.Handler count = ctx -> { seen.add(ctx.attempt() + ":" + ctx.time()); return Json.obj().put("n", ctx.time()); };
    try (Engine e = new Engine(null, 4, 100, Map.of("count", count))) {
      e.saveWorkflow(Json.parse("{\"name\":\"export\",\"steps\":[{\"id\":\"a\",\"type\":\"count\",\"repeat\":{\"until\":\"steps.a.output.n >= 3\",\"max_times\":5,\"delay_ms\":0}}]}"));
      await(e, start(e), "COMPLETED");
      assertEquals(List.of("1:1", "2:2", "3:3"), seen);
    }
  }

  private static String refused(String type, String repeat) {
    String def = "{\"name\":\"w\",\"steps\":[{\"id\":\"z\",\"type\":\"transform\"},{\"id\":\"a\",\"type\":\"" + type + "\",\"params\":"
        + (type.equals("sleep") ? "{\"duration_ms\":1}" : "{}") + ",\"repeat\":" + repeat + "}]}";
    return assertThrows(Defs.Invalid.class, () -> Defs.parse(Json.parse(def), 1, Steps.builtins(new Reach())), repeat).getMessage();
  }

  @Test void aRepeatThatCouldNotWorkIsRefusedWhenSaved() {
    String until = "\"until\":\"steps.a.output.ok\"";
    String[][] cases = {
        {"{" + until + "}", "needs 'max_times', the most times the step may run, from 1 to 1000"},
        {"{" + until + ",\"max_times\":0}", "max_times must be a whole number from 1 to 1000"},
        {"{" + until + ",\"max_times\":1001}", "max_times must be a whole number from 1 to 1000"},
        {"{" + until + ",\"max_times\":5,\"delay_ms\":-1}", "delay_ms must be a whole number from 0"},
        {"{" + until + ",\"max_time\":5}", "did you mean 'max_times'?"},
        {"{\"max_times\":5}", "needs an 'until'"},
        {"{\"until\":\"steps.a.output ==\",\"max_times\":5}", "'until' is not valid"},
        {"{\"until\":\"input.ok\",\"max_times\":5}", "does not look at what the step returned"},
        {"{\"until\":\"steps.a.status == 'COMPLETED'\",\"max_times\":5}", "its own status, which is the same every time"},
        {"{\"until\":\"steps.a.output == steps.z.output\",\"max_times\":5}", "'z' is not certain to finish before 'a'"},
        {"{\"until\":\"steps.a.output == steps.b.output\",\"max_times\":5}", "there is no step 'b'"},
        {"{\"until\":\"steps.a.output == secret.KEY\",\"max_times\":5}", "a secret can only be used in params"},
        {"{\"until\":\"output.ok\",\"max_times\":5}", "a path starts with input, steps or run"},
        {"5", "'repeat' must be an object"}};
    for (String[] c : cases) assertTrue(refused("transform", c[0]).contains(c[1]), refused("transform", c[0]));
    assertTrue(refused("sleep", "{" + until + ",\"max_times\":5}").contains("a sleep step cannot have a 'repeat'"));
  }
}
