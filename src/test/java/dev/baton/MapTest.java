package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Steps that do one thing for each item of a list, whose length is only known when the step begins. */
class MapTest {
  @TempDir Path dir;

  /** An earlier step makes the list, 'work' does something with each item, and a later step gets what came back. */
  private static JsonNode def(int atOnce, String more) {
    return Json.parse("""
        {"name":"fan","steps":[
          {"id":"list","type":"transform","params":{"output":{"items":"{{input.items}}"}}},
          {"id":"each","type":"map","needs":["list"],"params":{"over":"{{steps.list.output.items}}","max_at_once":%d},
           "each":{"type":"work","params":{"item":"{{item}}","text":"{{index}} of {{run.workflow}}"}%s}},
          {"id":"after","type":"transform","needs":["each"],"params":{"output":"{{steps.each.output}}"}}]}""".formatted(atOnce, more));
  }

  private static String start(Engine e, String items) { return e.start("fan", Json.parse("{\"items\":" + items + "}"), null).run().get("id").asText(); }

  private static String numbers(int n) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < n; i++) out.add(Integer.toString(i * 10));
    return out.toString();
  }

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

  private static JsonNode map(JsonNode run) { return run.get("steps").get(1); }

  private static int done(JsonNode run) {
    int n = 0;
    for (JsonNode i : map(run).path("items")) if (i.get("status").asText().equals("COMPLETED")) n++;
    return n;
  }

  /** What comes back says which item it was for, so that an answer in the wrong place would show. */
  private static JsonNode answer(Steps.Ctx ctx) { return Json.obj().put("for", ctx.params().get("item").asInt()).put("key", ctx.idempotencyKey().substring(ctx.runId().length())); }

  @Test void theLengthOfTheListMayDifferFromRunToRun() throws Exception {
    Steps.Handler work = ctx -> { Thread.sleep(40 - Math.min(40, ctx.params().get("item").asInt())); return answer(ctx); };   // the first take longest
    try (Engine e = new Engine(null, 64, 100, Map.of("work", work))) {
      e.saveWorkflow(def(3, ""));
      for (int n : new int[] {5, 0, 1, 12}) {
        JsonNode r = await(e, start(e, numbers(n)), "COMPLETED");
        JsonNode out = r.get("steps").get(2).get("output");
        assertEquals(n, out.size());
        for (int i = 0; i < n; i++) {
          assertEquals(i * 10, out.get(i).get("for").asInt(), "the outputs are in the order of the list, not the order they were done in");
          assertEquals("/each/" + i, out.get(i).get("key").asText(), "each item has an idempotency key of its own");
          assertEquals(i + " of fan", map(r).get("items").get(i).get("resolved_params").get("text").asText());
        }
        assertEquals(n, map(r).get("items").size());
        assertEquals(3, r.get("steps_total").asInt());
        assertEquals(n + 2, r.get("attempts").asInt());
      }
    }
  }

  @Test void noMoreItemsAreInProgressThanAllowed() throws Exception {
    AtomicInteger now = new AtomicInteger(), most = new AtomicInteger();
    Steps.Handler work = ctx -> {
      most.accumulateAndGet(now.incrementAndGet(), Math::max);
      try { Thread.sleep(15); } finally { now.decrementAndGet(); }
      return null;
    };
    try (Engine e = new Engine(null, 64, 100, Map.of("work", work))) {
      e.saveWorkflow(def(4, ""));
      await(e, start(e, numbers(30)), "COMPLETED");
      assertEquals(4, most.get());
      // The limits of the engine hold as well.
      most.set(0);
      e.setLimit("fan", 2, "test");
      await(e, start(e, numbers(12)), "COMPLETED");
      assertEquals(2, most.get());
    }
  }

  @Test void afterAStopOnlyTheItemsThatHadNotFinishedAreRun() throws Exception {
    List<Integer> first = new CopyOnWriteArrayList<>(), second = new CopyOnWriteArrayList<>();
    Steps.Handler stuck = ctx -> { int i = ctx.params().get("item").asInt(); first.add(i); if (i >= 50) Thread.sleep(60_000); return answer(ctx); };
    String id;
    try (Engine e = new Engine(dir, 64, 100, Map.of("work", stuck))) {
      e.saveWorkflow(def(3, ""));
      id = start(e, numbers(10));
      await(e, id, r -> done(r) == 5 && first.size() == 8);
    }
    try (Engine e = new Engine(dir, 64, 100, Map.of("work", ctx -> { second.add(ctx.params().get("item").asInt()); return answer(ctx); }))) {
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals(Set.of(50, 60, 70, 80, 90), new HashSet<>(second));
      assertEquals(5, second.size(), "each of them once");
      for (int i = 0; i < 10; i++) assertEquals(i * 10, r.get("steps").get(2).get("output").get(i).get("for").asInt());
      assertEquals(1, map(r).get("items").get(0).get("attempts").size());
      assertTrue(map(r).get("items").get(5).get("attempts").get(0).get("interrupted").asBoolean());
      e.compact();
    }
    try (Engine e = new Engine(dir, 64, 100, Map.of("work", stuck))) { assertEquals(10, map(e.run(id)).get("output").size()); }
  }

  /** As if the process had died after each record in turn. */
  @Test void aCrashAtAnyPointRunsExactlyTheItemsWithNoResultInTheJournal() throws Exception {
    Path whole = dir.resolve("whole");
    String id;
    try (Engine e = new Engine(whole, 8, 100, Map.of("work", MapTest::answer))) {
      e.saveWorkflow(def(2, ""));
      id = start(e, numbers(5));
      await(e, id, "COMPLETED");
    }
    List<byte[]> records = new ArrayList<>();
    try (Journal j = Journal.open(whole.resolve("journal.log"), records::add)) { assertTrue(j.size() > 0); }
    for (int n = 2; n <= records.size(); n++) {
      Path cut = dir.resolve("cut" + n);
      Files.createDirectories(cut);
      Set<Integer> left = new HashSet<>(Set.of(0, 10, 20, 30, 40));
      try (Journal j = Journal.open(cut.resolve("journal.log"), b -> { })) {
        for (byte[] r : records.subList(0, n)) {
          j.append(r);
          JsonNode ev = Json.parse(r);
          if (ev.get("t").asText().equals("step_completed") && ev.get("step").asText().startsWith("each/")) left.remove(ev.get("output").get("for").asInt());
        }
      }
      List<Integer> ran = new CopyOnWriteArrayList<>();
      try (Engine e = new Engine(cut, 8, 100, Map.of("work", ctx -> { ran.add(ctx.params().get("item").asInt()); return answer(ctx); }))) {
        JsonNode r = await(e, id, "COMPLETED");
        assertEquals(left, new HashSet<>(ran), "cut after " + n + " records");
        assertEquals(left.size(), ran.size());
        for (int i = 0; i < 5; i++) assertEquals(i * 10, r.get("steps").get(2).get("output").get(i).get("for").asInt());
      }
    }
  }

  @Test void anItemIsRetriedByItselfAndAFailedOneFailsTheRunUntilItIsRetried() throws Exception {
    List<Integer> ran = new CopyOnWriteArrayList<>();
    AtomicBoolean broken = new AtomicBoolean(true);
    Steps.Handler work = ctx -> {
      int i = ctx.params().get("item").asInt();
      ran.add(i);
      if (i == 10 && ctx.attempt() == 1) throw new Exception("busy");
      if (i == 30 && broken.get()) throw new Steps.Fatal("no such page");
      return answer(ctx);
    };
    try (Engine e = new Engine(null, 64, 100, Map.of("work", work))) {
      e.saveWorkflow(def(1, ",\"retry\":{\"max_attempts\":2,\"backoff_ms\":5}"));
      String id = start(e, numbers(6));
      JsonNode r = await(e, id, "FAILED");
      assertEquals("step 'each' failed: item 3 failed: no such page", r.get("error").asText());
      assertEquals(List.of(0, 10, 10, 20, 30), ran, "nothing is started after the failure");
      assertEquals("CANCELLED", map(r).get("items").get(5).get("status").asText());
      assertEquals(1, e.stats().get("totals").get("retries").asInt());
      assertEquals("each", e.stats().get("flaky_steps").get(0).get("step").asText());

      broken.set(false);
      e.retry(id);
      r = await(e, id, "COMPLETED");
      assertEquals(List.of(0, 10, 10, 20, 30, 30, 40, 50), ran, "the items that were done are not done again");
      assertEquals(6, map(r).get("output").size());
      assertFalse(map(r).has("error"));
    }
  }

  @Test void whatIsRunningWhenAnItemFailsIsLetFinish() throws Exception {
    CountDownLatch go = new CountDownLatch(1);
    Steps.Handler work = ctx -> {
      if (ctx.params().get("item").asInt() == 10) throw new Exception("down");
      go.await();
      return answer(ctx);
    };
    try (Engine e = new Engine(null, 64, 100, Map.of("work", work))) {
      e.saveWorkflow(def(2, ""));
      String id = start(e, numbers(4));
      await(e, id, r -> map(r).path("items").path(1).path("status").asText().equals("FAILED"));
      assertEquals("RUNNING", e.run(id).get("status").asText());
      go.countDown();
      JsonNode r = await(e, id, "FAILED");
      assertEquals("COMPLETED", map(r).get("items").get(0).get("status").asText());
      assertEquals(0, map(r).get("items").get(2).get("attempts").size());
    }
  }

  @Test void theItemsThatWereDoneAreUndoneNewestFirst() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    Steps.Handler work = ctx -> { if (ctx.params().get("item").asInt() == 30) throw new Steps.Fatal("refused"); return answer(ctx); };
    Steps.Handler back = ctx -> { undone.add(ctx.params().get("i").asInt() + ":" + ctx.params().get("had").asInt() + ":" + ctx.idempotencyKey().substring(ctx.runId().length())); return null; };
    String undo = ",\"undo\":{\"type\":\"back\",\"params\":{\"i\":\"{{index}}\",\"had\":\"{{steps.each.output.for}}\"}}";
    String id;
    JsonNode r;
    try (Engine e = new Engine(dir, 64, 100, Map.of("work", work, "back", back))) {
      e.saveWorkflow(def(1, undo));
      assertEquals("automatic", e.workflow("fan").get("compensation").asText());
      id = start(e, numbers(5));
      r = await(e, id, "COMPENSATED");
      assertEquals(List.of("2:20:/each/2/undo", "1:10:/each/1/undo", "0:0:/each/0/undo"), undone);
      assertEquals("[\"each/2\",\"each/1\",\"each/0\"]", r.get("compensation").get("order").toString());
      assertEquals("[null,\"COMPLETED\",null]", r.get("undo_progress").toString());
      assertEquals(3, map(r).get("items").get(0).get("undo_state").get("order").asInt());
      e.compact();
    }
    // Read back from the journal, it is the same.
    try (Engine e = new Engine(dir, 64, 100, Map.of("work", work, "back", back))) {
      assertEquals(r.get("steps"), e.run(id).get("steps"));
      assertEquals(3, undone.size());
    }
  }

  @Test void aPausedEngineStartsNoItemAndRecordsTheLastOne() throws Exception {
    AtomicInteger ran = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1);
    try (Engine e = new Engine(null, 64, 100, Map.of("work", ctx -> { ran.incrementAndGet(); go.await(); return null; }))) {
      e.saveWorkflow(def(2, ""));
      String two = start(e, numbers(2)), four = start(e, numbers(4));
      await(e, two, r -> ran.get() == 4);
      e.pauseEngine("test");
      go.countDown();
      await(e, two, r -> map(r).get("status").asText().equals("COMPLETED"));
      await(e, four, r -> done(r) == 2);
      Thread.sleep(50);
      assertEquals(4, ran.get());
      assertEquals("RUNNING", e.run(four).get("status").asText());
      e.resumeEngine("test");
      await(e, two, "COMPLETED");
      await(e, four, "COMPLETED");
      assertEquals(6, ran.get());
    }
  }

  @Test void cancellingInterruptsTheItemsAndStartsNoMore() throws Exception {
    AtomicInteger ran = new AtomicInteger(), cut = new AtomicInteger();
    Steps.Handler work = ctx -> { ran.incrementAndGet(); try { Thread.sleep(60_000); } catch (InterruptedException e) { cut.incrementAndGet(); throw e; } return null; };
    try (Engine e = new Engine(null, 64, 100, Map.of("work", work))) {
      e.saveWorkflow(def(3, ""));
      String id = start(e, numbers(9));
      await(e, id, r -> ran.get() == 3);
      e.cancel(id);
      await(e, id, r -> cut.get() == 3);
      JsonNode r = e.run(id);
      assertEquals("CANCELLED", r.get("status").asText());
      for (JsonNode i : map(r).get("items")) assertEquals("CANCELLED", i.get("status").asText());
      assertEquals(3, ran.get());
    }
  }

  @Test void whatIsNotAListFailsTheStep() throws Exception {
    try (Engine e = new Engine(null, 8, 100, Map.of("work", MapTest::answer))) {
      e.saveWorkflow(def(1, ",\"retry\":{\"max_attempts\":3,\"backoff_ms\":5}"));
      String[][] cases = {{"null", "came out as nothing, not a list"}, {"\"a,b\"", "came out as text"}, {"{\"a\":1}", "came out as an object"}, {"3", "came out as a number"},
          {numbers(1001), "has 1001 items; a map step takes at most 1000"}};
      for (String[] c : cases) {
        JsonNode r = await(e, start(e, c[0]), "FAILED");
        assertTrue(r.get("error").asText().contains(c[1]), r.get("error").asText());
        assertEquals(1, map(r).get("attempts").size());
      }
    }
  }

  @Test void anItemWhoseParametersCannotBeFilledInFailsAndSaysWhich() throws Exception {
    try (Engine e = new Engine(null, 8, 100, Map.of("work", MapTest::answer))) {
      e.saveWorkflow(Json.parse("""
          {"name":"fan","steps":[{"id":"each","type":"map","params":{"over":"{{input.items}}"},
            "each":{"type":"transform","params":{"output":"page {{item.name}}"}}}]}"""));
      assertEquals("[\"page a\",\"page b\"]", await(e, start(e, "[{\"name\":\"a\"},{\"name\":\"b\"}]"), "COMPLETED").get("steps").get(0).get("output").toString());
      String why = await(e, start(e, "[{\"name\":\"a\"},{}]"), "FAILED").get("error").asText();
      assertTrue(why.startsWith("step 'each' failed: item 1 failed: {{item.name}} has no value"), why);
    }
  }

  @Test void anHttpCallIsMadeForEachItem() throws Exception {
    List<String> calls = new CopyOnWriteArrayList<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", x -> {
      calls.add(x.getRequestURI().getPath() + " " + x.getRequestHeaders().getFirst("Idempotency-Key"));
      byte[] b = ("\"" + x.getRequestURI().getPath() + "\"").getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().set("Content-Type", "application/json");
      x.sendResponseHeaders(200, b.length);
      x.getResponseBody().write(b);
      x.close();
    });
    server.start();
    int port = server.getAddress().getPort();
    try (Engine e = new Engine(null, 8, 100, null, Reach.allowing("127.0.0.1:" + port))) {
      e.saveWorkflow(Json.parse("""
          {"name":"fan","steps":[{"id":"each","type":"map","params":{"over":"{{input.items}}"},
            "each":{"type":"http","timeout_ms":5000,"params":{"url":"http://127.0.0.1:%d/pages/{{item}}"}}}]}""".formatted(port)));
      String id = start(e, "[\"x\",\"y\"]");
      JsonNode out = await(e, id, "COMPLETED").get("steps").get(0).get("output");
      assertEquals("/pages/x", out.get(0).get("body").asText());
      assertEquals("/pages/y", out.get(1).get("body").asText());
      assertEquals(Set.of("/pages/x " + id + "/each/0", "/pages/y " + id + "/each/1"), new HashSet<>(calls));
    } finally {
      server.stop(0);
    }
  }

  private static String refused(String step) {
    String def = "{\"name\":\"w\",\"steps\":[{\"id\":\"z\",\"type\":\"transform\"},{\"id\":\"m\"," + step + "}]}";
    return assertThrows(Defs.Invalid.class, () -> Defs.parse(Json.parse(def), 1, Steps.builtins(new Reach())), step).getMessage();
  }

  @Test void aMapThatCouldNotWorkIsRefusedWhenSaved() {
    String map = "\"type\":\"map\",", over = "\"params\":{\"over\":\"{{input.l}}\"}", each = "\"each\":{\"type\":\"transform\"}";
    String reads = map + over + ",\"each\":{\"type\":\"transform\",\"params\":{\"output\":\"{{%s}}\"}}";
    String[][] cases = {
        {map + each, "a map step needs params.over"},
        {map + each + ",\"params\":{\"over\":\"input.l\"}", "a map step needs params.over"},
        {map + each + ",\"params\":{\"over\":\"{{input.l}}\",\"max_at_once\":0}", "max_at_once must be a whole number from 1 to 1000"},
        {map + each + ",\"params\":{\"over\":\"{{input.l}}\",\"at_once\":2}", "has a field 'at_once'"},
        {map + each + ",\"params\":{\"over\":\"{{steps.z.output}}\"}", "'z' is not certain to finish first"},
        {map + over, "a map step needs an 'each'"},
        {map + over + "," + each + ",\"retry\":{}", "put the 'retry' in 'each'"},
        {map + over + "," + each + ",\"timeout_ms\":5", "put one in 'each'"},
        {map + over + "," + each + ",\"undo\":{\"type\":\"transform\"}", "its 'undo' goes in 'each'"},
        {map + over + ",\"each\":{\"type\":\"wait\"}", "'each' cannot be a wait"},
        {map + over + ",\"each\":{\"type\":\"map\"}", "'each' cannot be a map"},
        {map + over + ",\"each\":{\"type\":\"nope\"}", "'each' has unknown type 'nope'"},
        {map + over + ",\"each\":{\"type\":\"transform\",\"when\":\"item\"}", "'each' cannot have 'when'"},
        {map + over + ",\"each\":{\"type\":\"transform\",\"parms\":{}}", "did you mean 'params'?"},
        {map + over + ",\"each\":{\"type\":\"http\"}", "needs params.url"},
        {reads.formatted("steps.m.output"), "does not exist until every item is done"},
        {reads.formatted("steps.z.output"), "'z' is not certain to finish before 'm'"},
        {reads.formatted("index.x"), "index is a number"},
        {reads.formatted("thing"), "a path starts with item, index, input"},
        {reads.formatted("secret.KEY"), "would write to the journal"},
        {"\"type\":\"transform\"," + each, "only a map step can have an 'each'"},
        {"\"type\":\"transform\",\"params\":{\"output\":\"{{item}}\"}", "a path starts with input, steps, run or secret"}};
    for (String[] c : cases) assertTrue(refused(c[0]).contains(c[1]), refused(c[0]));
    assertThrows(IllegalArgumentException.class, () -> new Engine(null, 1, 1, Map.of("map", MapTest::answer)));
  }
}
