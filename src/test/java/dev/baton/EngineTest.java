package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineTest {
  @TempDir Path dir;

  private static Engine memory() throws IOException { return new Engine(null, 16, 1000, null); }

  private static JsonNode await(Engine e, String id, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode r = e.run(id);
      if (r.get("status").asText().equals(status)) return r;
      if (System.currentTimeMillis() > deadline) { fail("run stayed " + r.get("status").asText() + ", expected " + status + ": " + r); }
      Thread.sleep(10);
    }
  }

  private static JsonNode awaitStep(Engine e, String id, String step, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode s = step(e.run(id), step);
      if (s.get("status").asText().equals(status)) return s;
      if (System.currentTimeMillis() > deadline) { fail("step " + step + " stayed " + s.get("status").asText() + ", expected " + status); }
      Thread.sleep(10);
    }
  }

  private static JsonNode step(JsonNode run, String id) {
    for (JsonNode s : run.get("steps")) if (s.get("id").asText().equals(id)) return s;
    throw new AssertionError("no step " + id);
  }

  private static String start(Engine e, String wf, String input) { return e.start(wf, Json.parse(input), null).run().get("id").asText(); }

  @Test void runsStepsInOrderAndPassesResultsAlong() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"chain","steps":[
            {"id":"a","type":"transform","params":{"output":{"n":"{{input.n}}","who":"{{input.who}}"}}},
            {"id":"b","type":"transform","needs":["a"],"params":{"output":{"greeting":"hello {{steps.a.output.who}}","n":"{{steps.a.output.n}}"}}},
            {"id":"c","type":"transform","needs":["b"],"params":{"output":"{{steps.b.output}}"}}]}"""));
      JsonNode r = await(e, start(e, "chain", "{\"n\":41,\"who\":\"Ada\"}"), "COMPLETED");
      assertEquals("hello Ada", step(r, "c").get("output").get("greeting").asText());
      assertEquals(41, step(r, "c").get("output").get("n").asInt());
      assertEquals(3, r.get("steps_done").asInt());
      assertTrue(step(r, "a").get("ended_at").asLong() <= step(r, "b").get("started_at").asLong());
    }
  }

  @Test void stepsWithNoLinkBetweenThemRunAtTheSameTime() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"fan","steps":[
            {"id":"start","type":"simulate"},
            {"id":"left","type":"simulate","needs":["start"],"params":{"latency_ms":300}},
            {"id":"right","type":"simulate","needs":["start"],"params":{"latency_ms":300}},
            {"id":"join","type":"simulate","needs":["left","right"]}]}"""));
      JsonNode r = await(e, start(e, "fan", "{}"), "COMPLETED");
      assertTrue(r.get("duration_ms").asLong() < 550, "took " + r.get("duration_ms"));
      assertTrue(step(r, "join").get("started_at").asLong() >= Math.max(step(r, "left").get("ended_at").asLong(), step(r, "right").get("ended_at").asLong()));
    }
  }

  @Test void retriesAFailingStepWithGrowingDelays() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"flaky","steps":[{"id":"a","type":"simulate","retry":{"max_attempts":4,"backoff_ms":60,"multiplier":2},
            "params":{"fail_first":2,"error":"503 from upstream","output":{"ok":true}}}]}"""));
      JsonNode a = step(await(e, start(e, "flaky", "{}"), "COMPLETED"), "a");
      assertEquals(3, a.get("attempts").size());
      assertEquals("503 from upstream", a.get("attempts").get(0).get("error").asText());
      assertFalse(a.get("attempts").get(2).has("error"));
      long gap1 = a.get("attempts").get(1).get("start").asLong() - a.get("attempts").get(0).get("end").asLong();
      long gap2 = a.get("attempts").get(2).get("start").asLong() - a.get("attempts").get(1).get("end").asLong();
      assertTrue(gap1 >= 55 && gap2 >= 115, gap1 + " then " + gap2);
      assertTrue(a.get("output").get("ok").asBoolean());
    }
  }

  @Test void givesUpAfterTheLastAttemptAndCanBeRetriedFromThere() throws Exception {
    AtomicInteger firstRan = new AtomicInteger();
    Steps.Handler counting = ctx -> { firstRan.incrementAndGet(); return Json.obj().put("done", true); };
    try (Engine e = new Engine(null, 8, 100, Map.of("count", counting))) {
      e.saveWorkflow(Json.parse("""
          {"name":"gives-up","steps":[
            {"id":"first","type":"count"},
            {"id":"second","type":"simulate","needs":["first"],"retry":{"max_attempts":2,"backoff_ms":20},"params":{"fail_first":3,"error":"still down"}},
            {"id":"third","type":"simulate","needs":["second"]}]}"""));
      String id = start(e, "gives-up", "{}");
      JsonNode r = await(e, id, "FAILED");
      assertEquals("step 'second' failed: still down", r.get("error").asText());
      assertEquals(2, step(r, "second").get("attempts").size());
      assertEquals("CANCELLED", step(r, "third").get("status").asText());
      assertThrows(Engine.Conflict.class, () -> e.signal(id, "x", null));

      e.retry(id);  // attempts 3 and 4: the third still fails, the fourth works
      r = await(e, id, "COMPLETED");
      assertEquals(4, step(r, "second").get("attempts").size());
      assertEquals("COMPLETED", step(r, "third").get("status").asText());
      assertEquals(1, firstRan.get(), "a completed step must not run again on retry");
      assertThrows(Engine.Conflict.class, () -> e.retry(id));
    }
  }

  @Test void aFatalErrorIsNotRetried() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"fatal","steps":[{"id":"a","type":"simulate","retry":{"max_attempts":5,"backoff_ms":10},"params":{"fatal":true,"error":"bad request"}}]}"""));
      JsonNode r = await(e, start(e, "fatal", "{}"), "FAILED");
      assertEquals(1, step(r, "a").get("attempts").size());
    }
  }

  @Test void aStepTypeThatThrowsAnErrorFailsTheStepInsteadOfLeavingItRunning() throws Exception {
    Steps.Handler broken = ctx -> { throw new AssertionError("the handler's own check failed"); };
    try (Engine e = new Engine(null, 8, 100, Map.of("broken", broken))) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"broken\"}]}"));
      JsonNode r = await(e, start(e, "w", "{}"), "FAILED");
      assertTrue(r.get("error").asText().contains("the handler's own check failed"), r.get("error").asText());
    }
  }

  @Test void anHttpStepWhoseUrlNamesNoHostFailsAtOnce() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[{"id":"call","type":"http","retry":{"max_attempts":3,"backoff_ms":10},
            "params":{"url":"http://{{input.host}}/orders"}}]}"""));
      JsonNode r = await(e, start(e, "w", "{\"host\":\"\"}"), "FAILED");
      assertEquals(1, step(r, "call").get("attempts").size());
      assertTrue(r.get("error").asText().contains("'http:///orders' is not an http or https URL"), r.get("error").asText());
    }
  }

  @Test void aValueMissingFromLongerTextFailsTheStepAndNamesWhatIsMissing() throws Exception {
    try (Engine e = new Engine(null, 16, 1000, null, Reach.allowing("127.0.0.1"))) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[
            {"id":"whole","type":"transform","params":{"output":{"note":"{{input.note}}"}}},
            {"id":"call","type":"http","needs":["whole"],"retry":{"max_attempts":3,"backoff_ms":10},
             "params":{"url":"http://127.0.0.1:9/orders/{{input.order_id}}"}}]}"""));
      // 'order_id' was misspelt by the caller. Written out, the step would have asked for /orders/null.
      JsonNode r = await(e, start(e, "w", "{\"orderid\":\"A7\"}"), "FAILED");
      // A placeholder that is the whole value is still allowed to be nothing.
      assertTrue(step(r, "whole").get("output").get("note").isNull());
      assertEquals(1, step(r, "call").get("attempts").size());
      String error = r.get("error").asText();
      assertTrue(error.contains("{{input.order_id}} has no value") && error.contains("/orders/{{input.order_id}}"), error);
      assertFalse(Json.text(r).contains("orders/null"));
    }
  }

  @Test void anEngineThatHasBeenClosedSaysSoAndChangesNothing() throws Exception {
    Engine e = memory();
    e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}"));
    String id = start(e, "w", "{}");
    e.close();
    // Each of these used to change what the engine remembered without writing it down, or fail with an error from the thread pool.
    assertThrows(Engine.Closed.class, () -> e.start("w", Json.obj(), null));
    assertThrows(Engine.Closed.class, () -> e.signal(id, "go", null));
    assertThrows(Engine.Closed.class, () -> e.cancel(id));
    assertThrows(Engine.Closed.class, () -> e.saveWorkflow(Json.parse("{\"name\":\"other\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}")));
    assertThrows(Engine.Closed.class, () -> e.pauseEngine("test"));
    assertEquals("RUNNING", e.run(id).get("status").asText());
    assertEquals(1, e.listRuns(null, null, null, 10).get("total").asInt());
    assertFalse(e.hasWorkflow("other"));
    e.close();
  }

  @Test void aStepThatTakesTooLongIsStopped() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"slow","steps":[{"id":"a","type":"simulate","timeout_ms":80,"params":{"latency_ms":5000}}]}"""));
      JsonNode r = await(e, start(e, "slow", "{}"), "FAILED");
      assertTrue(r.get("error").asText().contains("timed out after 80 ms"), r.get("error").asText());
      assertTrue(r.get("duration_ms").asLong() < 2000);
    }
  }

  @Test void anHttpStepWaitsForAnAnswerAsLongAsItsOwnTimeLimit() throws Exception {
    // It used to give up after 30 seconds whatever the step allowed, so a slow report could never be fetched.
    java.util.concurrent.ConcurrentHashMap<String, Long> seen = new java.util.concurrent.ConcurrentHashMap<>();
    Steps.Handler look = ctx -> { seen.put(ctx.stepId() + (ctx.undo() ? "/undo" : ""), ctx.timeoutMs()); return null; };
    try (Engine e = new Engine(null, 8, 100, Map.of("look", look))) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","compensation":"manual","steps":[
            {"id":"slow","type":"look","timeout_ms":120000,"undo":{"type":"look","timeout_ms":45000}},
            {"id":"plain","type":"look","needs":["slow"]},
            {"id":"stop","type":"simulate","needs":["plain"],"params":{"fatal":true}}]}"""));
      String id = start(e, "w", "{}");
      await(e, id, "FAILED");
      e.compensate(id);
      await(e, id, "COMPENSATED");
    }
    assertEquals(Map.of("slow", 120_000L, "plain", 0L, "slow/undo", 45_000L), seen);
    assertEquals(java.time.Duration.ofMinutes(2), Steps.Http.patience(new Steps.Ctx("r", "s", 1, Json.obj(), false, 120_000)));
    assertEquals(java.time.Duration.ofSeconds(5), Steps.Http.patience(new Steps.Ctx("r", "s", 1, Json.obj(), false, 5_000)));
    assertEquals(java.time.Duration.ofSeconds(30), Steps.Http.patience(new Steps.Ctx("r", "s", 1, Json.obj())));
  }

  @Test void whenDecidesWhichBranchRuns() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"branch","steps":[
            {"id":"check","type":"transform","params":{"output":{"big":"{{input.big}}"}}},
            {"id":"review","type":"transform","needs":["check"],"when":"steps.check.output.big == true","params":{"output":"reviewed"}},
            {"id":"fast-path","type":"transform","needs":["check"],"when":"steps.check.output.big != true","params":{"output":"fast"}},
            {"id":"finish","type":"transform","needs":["review","fast-path"],"params":{"output":{"review":"{{steps.review.status}}","fast":"{{steps.fast-path.status}}"}}}]}"""));
      JsonNode big = await(e, start(e, "branch", "{\"big\":true}"), "COMPLETED");
      assertEquals("COMPLETED", step(big, "review").get("status").asText());
      assertEquals("SKIPPED", step(big, "fast-path").get("status").asText());
      assertEquals("SKIPPED", step(big, "finish").get("output").get("fast").asText());
      JsonNode small = await(e, start(e, "branch", "{\"big\":false}"), "COMPLETED");
      assertEquals("SKIPPED", step(small, "review").get("status").asText());
      assertEquals("fast", step(small, "fast-path").get("output").asText());
    }
  }

  private static final String APPROVAL = """
      {"name":"approval","steps":[
        {"id":"ask","type":"wait","params":{"signal":"approve","timeout_ms":%d}},
        {"id":"act","type":"transform","needs":["ask"],"params":{"output":{"by":"{{steps.ask.output.by}}"}}}]}""";

  @Test void waitsForASignalFromOutside() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse(APPROVAL.formatted(0)));
      String id = start(e, "approval", "{}");
      JsonNode ask = awaitStep(e, id, "ask", "WAITING");
      assertEquals("approve", ask.get("signal").asText());
      assertEquals(1, e.waiting().size());
      assertEquals("approve", e.run(id).get("waiting_for").asText());
      // A name no step waits for was accepted, kept and never used, and the sender was told it had worked.
      String why = assertThrows(IllegalArgumentException.class, () -> e.signal(id, "aprove", null)).getMessage();
      assertEquals("no step of this run waits for a signal called 'aprove'; it waits for 'approve'", why);
      assertEquals("RUNNING", e.run(id).get("status").asText());
      assertEquals(0, e.run(id).get("history").findValues("name").size());
      e.signal(id, "approve", Json.parse("{\"by\":\"dana\"}"));
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals("dana", step(r, "act").get("output").get("by").asText());
      assertEquals(0, e.waiting().size());
    }
  }

  @Test void aSignalNoStepCouldTakeIsRefused() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"plain\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"params\":{\"latency_ms\":5000}}]}"));
      String plain = start(e, "plain", "{}");
      assertEquals("no step of this run waits for a signal, so 'go' could not be delivered",
          assertThrows(IllegalArgumentException.class, () -> e.signal(plain, "go", null)).getMessage());
      // A name built from the run's data is not known until the step starts, so anything is kept for it.
      e.saveWorkflow(Json.parse("""
          {"name":"named","steps":[{"id":"nap","type":"sleep","params":{"duration_ms":150}},
            {"id":"ask","type":"wait","needs":["nap"],"params":{"signal":"paid-{{input.order}}"}},
            {"id":"also","type":"wait","params":{"signal":"checked"}}]}"""));
      String named = start(e, "named", "{\"order\":\"A7\"}");
      e.signal(named, "paid-A7", Json.obj().put("ok", true));
      e.signal(named, "checked", null);
      assertTrue(step(await(e, named, "COMPLETED"), "ask").get("output").get("ok").asBoolean());
    }
  }

  @Test void aSignalThatWasAcceptedIsDeliveredWhereverTheProcessStopped() throws Exception {
    Path whole = dir.resolve("whole");
    String id;
    try (Engine e = new Engine(whole, 4, 100, null)) {
      e.saveWorkflow(Json.parse("""
          {"name":"early","steps":[
            {"id":"work","type":"simulate","params":{"latency_ms":60}},
            {"id":"ask","type":"wait","needs":["work"],"params":{"signal":"go"}}]}"""));
      id = start(e, "early", "{}");
      e.signal(id, "go", Json.parse("{\"n\":7}"));
      await(e, id, "COMPLETED");
    }
    List<byte[]> records = new java.util.ArrayList<>();
    Journal.open(whole.resolve("journal.log"), records::add).close();
    int given = 0;
    while (!Json.parse(records.get(given)).get("t").asText().equals("signal")) given++;
    for (int kept = given + 1; kept <= records.size(); kept++) {
      Path cut = dir.resolve("cut" + kept);
      try (Journal j = Journal.open(cut.resolve("journal.log"), r -> { })) { for (byte[] r : records.subList(0, kept)) j.append(r); }
      try (Engine e = new Engine(cut, 4, 100, null)) {
        assertEquals(7, step(await(e, id, "COMPLETED"), "ask").get("output").get("n").asInt(), "stopped after " + kept + " records");
      }
    }
  }

  @Test void aSignalThatComesAfterItsStepHasHadOneIsRefused() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[
            {"id":"ask","type":"wait","params":{"signal":"approve"}},
            {"id":"never","type":"wait","when":"input.big == true","params":{"signal":"second-look"}},
            {"id":"nap","type":"sleep","needs":["ask"],"params":{"duration_ms":60000}},
            {"id":"ship","type":"wait","needs":["nap"],"params":{"signal":"shipped"}}]}"""));
      String id = start(e, "w", "{\"big\":false}");
      e.signal(id, "approve", Json.obj().put("approved", true));
      awaitStep(e, id, "nap", "WAITING");
      // Two people decide at once: the second must not be told that their refusal was taken.
      assertEquals("step 'ask' has already had its 'approve' signal, so this one was not delivered",
          assertThrows(Engine.Conflict.class, () -> e.signal(id, "approve", Json.obj().put("approved", false))).getMessage());
      assertEquals("step 'never' waits for 'second-look' but was skipped, so this one was not delivered",
          assertThrows(Engine.Conflict.class, () -> e.signal(id, "second-look", null)).getMessage());
      e.signal(id, "shipped", null);   // its step has not started, so it is kept
      assertTrue(step(e.run(id), "ask").get("output").get("approved").asBoolean());
    }
  }

  private static final String BOUNDED = """
      {"name":"bounded","timeout_ms":%d,"compensation":"%s","steps":[
        {"id":"charge","type":"transform","undo":{"type":"transform","params":{"output":"refunded"}}},
        {"id":"ask","type":"wait","needs":["charge"],"params":{"signal":"approve"}},
        {"id":"slow","type":"simulate","needs":["charge"],"params":{"latency_ms":60000}}]}""";

  @Test void aRunThatTakesTooLongIsFailedAndCanBeRetriedWithItsTimeAfresh() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse(BOUNDED.formatted(300, "manual")));
      String id = start(e, "bounded", "{}");
      assertEquals(e.run(id).get("started_at").asLong() + 300, e.run(id).get("deadline").asLong());
      JsonNode r = await(e, id, "FAILED");
      assertEquals("the run took longer than the 300 ms it may", r.get("error").asText());
      assertTrue(r.get("duration_ms").asLong() >= 300 && r.get("duration_ms").asLong() < 2000, r.get("duration_ms").asText());
      assertEquals("CANCELLED", step(r, "ask").get("status").asText());
      assertEquals("CANCELLED", step(r, "slow").get("status").asText());
      assertEquals("COMPLETED", step(r, "charge").get("status").asText());
      long until = System.currentTimeMillis() + 2000;
      while (e.limits().get("running").asInt() > 0) { if (System.currentTimeMillis() > until) fail("the slow step was not interrupted"); Thread.sleep(5); }

      e.retry(id);
      assertTrue(e.run(id).get("deadline").asLong() > System.currentTimeMillis());
      assertEquals("WAITING", step(e.run(id), "ask").get("status").asText());
      assertEquals("the run took longer than the 300 ms it may", await(e, id, "FAILED").get("error").asText());

      e.saveWorkflow(Json.parse(BOUNDED.formatted(300, "automatic")));
      r = await(e, start(e, "bounded", "{}"), "COMPENSATED");
      assertEquals("the run took longer than the 300 ms it may", r.get("error").asText());
      assertEquals("refunded", step(r, "charge").get("undo_state").get("output").asText());
    }
  }

  @Test void aRunsTimeLimitCountsWhileTheEngineIsStopped() throws Exception {
    String late, inTime;
    try (Engine e = new Engine(dir, 4, 100, null)) {
      e.saveWorkflow(Json.parse(BOUNDED.formatted(400, "manual")));
      late = start(e, "bounded", "{}");
      e.saveWorkflow(Json.parse(BOUNDED.formatted(1500, "manual")));
      inTime = start(e, "bounded", "{}");
      awaitStep(e, late, "ask", "WAITING");
      awaitStep(e, inTime, "ask", "WAITING");
    }
    Thread.sleep(450);
    try (Engine e = new Engine(dir, 4, 100, null)) {
      JsonNode r = e.run(late);
      assertEquals("FAILED", r.get("status").asText());
      assertEquals(1, step(r, "slow").get("attempts").size(), "a run that was out of time was started on again");
      assertEquals("RUNNING", e.run(inTime).get("status").asText());
      r = await(e, inTime, "FAILED");
      assertTrue(r.get("duration_ms").asLong() >= 1500 && r.get("duration_ms").asLong() < 3000, r.get("duration_ms").asText());
    }
  }

  @Test void aRunThatFinishesInTimeLeavesNoTimerBehind() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"quick\",\"timeout_ms\":86400000,\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}"));
      for (int i = 0; i < 50; i++) await(e, start(e, "quick", "{}"), "COMPLETED");
      assertTrue(e.timersSet() < 5, e.timersSet() + " timers are still set");
    }
  }

  @Test void drainingLetsRunningStepsFinishAndLeavesTheRestForTheNextStart() throws Exception {
    AtomicInteger sent = new AtomicInteger();
    Map<String, Steps.Handler> mail = Map.of("mail", ctx -> { Thread.sleep(300); sent.incrementAndGet(); return null; });
    String first, second;
    try (Engine e = new Engine(dir, 1, 100, mail)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"mail\"},{\"id\":\"b\",\"type\":\"mail\",\"needs\":[\"a\"]}]}"));
      first = start(e, "w", "{}");
      while (e.limits().get("running").asInt() < 1) Thread.sleep(5);
      second = start(e, "w", "{}");   // waits for the one place there is
      assertTrue(e.drain(5000));
      assertEquals(1, sent.get());
      assertEquals("COMPLETED", step(e.run(first), "a").get("status").asText());
      assertEquals("PENDING", step(e.run(first), "b").get("status").asText());
    }
    try (Engine e = new Engine(dir, 1, 100, mail)) {
      assertEquals(1, step(await(e, first, "COMPLETED"), "a").get("attempts").size(), "a step that had finished was done again");
      await(e, second, "COMPLETED");
      assertEquals(4, sent.get());
      start(e, "w", "{}");
      while (e.limits().get("running").asInt() < 1) Thread.sleep(5);
      assertFalse(e.drain(20), "a step that takes longer than there is time for");
    }
  }

  @Test void aSignalsPayloadIsHeldToTheLimitOnAStepsOutput() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}"));
      String id = start(e, "w", "{}");
      awaitStep(e, id, "ask", "WAITING");
      String why = assertThrows(IllegalArgumentException.class, () -> e.signal(id, "go", Json.obj().put("blob", "x".repeat(300_000)))).getMessage();
      assertTrue(why.contains("payload is larger than 256 KB"), why);
      assertTrue(assertThrows(IllegalArgumentException.class, () -> e.signal(id, "g".repeat(201), null)).getMessage().contains("at most 200 characters"));
      // Nothing was recorded for either, and the step is still waiting for a payload it can hold.
      assertEquals(2, e.run(id).get("history").size());
      e.signal(id, "go", Json.obj().put("blob", "x".repeat(200_000)));
      assertEquals(200_000, step(await(e, id, "COMPLETED"), "ask").get("output").get("blob").asText().length());
    }
  }

  @Test void aSignalThatArrivesEarlyIsKept() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"early","steps":[
            {"id":"work","type":"simulate","params":{"latency_ms":250}},
            {"id":"ask","type":"wait","needs":["work"],"params":{"signal":"go"}}]}"""));
      String id = start(e, "early", "{}");
      e.signal(id, "go", Json.parse("{\"n\":1}"));
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals(1, step(r, "ask").get("output").get("n").asInt());
    }
  }

  @Test void aWaitCanRunOutOfTime() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse(APPROVAL.formatted(120)));
      JsonNode r = await(e, start(e, "approval", "{}"), "FAILED");
      assertTrue(r.get("error").asText().contains("no 'approve' signal arrived within 120 ms"), r.get("error").asText());
    }
  }

  @Test void sleepsForTheTimeAsked() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"nap","steps":[{"id":"nap","type":"sleep","params":{"duration_ms":200}},{"id":"after","type":"simulate","needs":["nap"]}]}"""));
      JsonNode r = await(e, start(e, "nap", "{}"), "COMPLETED");
      long slept = step(r, "nap").get("ended_at").asLong() - step(r, "nap").get("started_at").asLong();
      assertTrue(slept >= 195 && slept < 1500, "slept " + slept);
    }
  }

  @Test void cancelStopsARunAndWhatItWasDoing() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
    Steps.Handler blocking = ctx -> {
      entered.countDown();
      try { Thread.sleep(60_000); } catch (InterruptedException ie) { interrupted.countDown(); throw ie; }
      return null;
    };
    try (Engine e = new Engine(null, 8, 100, Map.of("block", blocking))) {
      e.saveWorkflow(Json.parse("{\"name\":\"long\",\"steps\":[{\"id\":\"a\",\"type\":\"block\"},{\"id\":\"b\",\"type\":\"simulate\",\"needs\":[\"a\"]}]}"));
      String id = start(e, "long", "{}");
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id);
      JsonNode r = e.run(id);
      assertEquals("CANCELLED", r.get("status").asText());
      assertEquals("CANCELLED", step(r, "a").get("status").asText());
      assertEquals("CANCELLED", step(r, "b").get("status").asText());
      assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the running step should have been interrupted");
      assertThrows(Engine.Conflict.class, () -> e.cancel(id));
      assertThrows(Engine.NotFound.class, () -> e.cancel("run_nope"));
    }
  }

  @Test void theSameKeyStartsOnlyOneRun() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"once\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}"));
      Engine.Started first = e.start("once", Json.obj(), "order-77");
      Engine.Started again = e.start("once", Json.obj(), "order-77");
      Engine.Started other = e.start("once", Json.obj(), "order-78");
      assertTrue(first.created());
      assertFalse(again.created());
      assertEquals(first.run().get("id"), again.run().get("id"));
      assertTrue(other.created());
      assertThrows(Engine.NotFound.class, () -> e.start("missing", Json.obj(), null));
    }
  }

  @Test void aKeyIsRememberedAcrossARestartAndFreedWhenItsRunIsForgotten() throws Exception {
    AtomicInteger firstRan = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of("count", ctx -> { firstRan.incrementAndGet(); return Json.obj(); });
    String def = """
        {"name":"pay","steps":[{"id":"first","type":"count"},
          {"id":"second","type":"simulate","needs":["first"],"params":{"fail_first":1,"error":"card declined"}}]}""";
    String id;
    try (Engine e = new Engine(dir, 8, 2, extra)) {
      e.saveWorkflow(Json.parse(def));
      id = e.start("pay", Json.obj(), "order-9").run().get("id").asText();
      await(e, id, "FAILED");
    }
    try (Engine e = new Engine(dir, 8, 2, extra)) {
      Engine.Started again = e.start("pay", Json.obj(), "order-9");
      assertFalse(again.created(), "the key must still point at the first run after a restart");
      assertEquals(id, again.run().get("id").asText());
      assertEquals("FAILED", again.run().get("status").asText());
      e.retry(id);
      await(e, id, "COMPLETED");
      assertEquals(1, firstRan.get(), "a step that completed before the restart must not run again");

      // Two newer finished runs push the first out of the two that are kept; its key can then start a new run.
      await(e, e.start("pay", Json.obj(), null).run().get("id").asText(), "FAILED");
      await(e, e.start("pay", Json.obj(), null).run().get("id").asText(), "FAILED");
      assertThrows(Engine.NotFound.class, () -> e.run(id));
      Engine.Started fresh = e.start("pay", Json.obj(), "order-9");
      assertTrue(fresh.created());
      assertFalse(fresh.run().get("id").asText().equals(id));
    }
  }

  @Test void aWaitThatRanOutOfTimeCanBeRetriedAndThenAnswered() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse(APPROVAL.formatted(400)));
      String id = start(e, "approval", "{}");
      await(e, id, "FAILED");
      e.retry(id);
      assertEquals("WAITING", step(e.run(id), "ask").get("status").asText());
      e.signal(id, "approve", Json.obj().put("by", "sam"));
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals("sam", step(r, "act").get("output").get("by").asText());
      assertEquals(2, step(r, "ask").get("attempts").size());
    }
  }

  @Test void aRunKeepsTheVersionItStartedWith() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"v\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}"));
      String old = start(e, "v", "{}");
      ObjectNode v2 = e.saveWorkflow(Json.parse("{\"name\":\"v\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}},{\"id\":\"extra\",\"type\":\"simulate\",\"needs\":[\"ask\"]}]}"));
      assertEquals(2, v2.get("version").asInt());
      // Saving the same definition again does not make a third version.
      assertEquals(2, e.saveWorkflow(Json.parse("{\"name\":\"v\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}},{\"id\":\"extra\",\"type\":\"simulate\",\"needs\":[\"ask\"]}]}")).get("version").asInt());
      String fresh = start(e, "v", "{}");
      e.signal(old, "go", null);
      e.signal(fresh, "go", null);
      assertEquals(1, await(e, old, "COMPLETED").get("steps_total").asInt());
      assertEquals(2, await(e, fresh, "COMPLETED").get("steps_total").asInt());
    }
  }

  @Test void anOlderVersionOfAWorkflowCanStillBeRead() throws Exception {
    try (Engine e = memory()) {
      String one = "{\"name\":\"v\",\"description\":\"first\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}";
      e.saveWorkflow(Json.parse(one));
      assertEquals("it has only version 1", assertThrows(Engine.NotFound.class, () -> e.workflow("v", 2)).getMessage().replaceAll(".*; ", ""));
      e.saveWorkflow(Json.parse("{\"name\":\"v\",\"description\":\"second\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"},{\"id\":\"b\",\"type\":\"simulate\"}]}"));
      e.saveWorkflow(Json.parse("{\"name\":\"v\",\"description\":\"third\",\"steps\":[{\"id\":\"c\",\"type\":\"simulate\"}]}"));
      JsonNode first = e.workflow("v", 1);
      assertEquals(1, first.get("version").asInt());
      assertEquals(3, first.get("latest_version").asInt());
      assertEquals(3, first.get("versions").asInt());
      assertEquals(Json.parse(one), first.get("definition"));
      assertEquals(2, e.workflow("v", 2).get("steps").size());
      assertEquals("third", e.workflow("v").get("description").asText());
      assertEquals(3, e.workflow("v").get("latest_version").asInt());
      assertTrue(assertThrows(Engine.NotFound.class, () -> e.workflow("v", 4)).getMessage().contains("has no version 4; it has versions 1 to 3"));
      // Saving an old definition again brings it back as the newest version.
      assertEquals(4, e.saveWorkflow(first.get("definition")).get("version").asInt());
    }
  }

  @Test void limitsHowManyStepsRunAtOnce() throws Exception {
    AtomicInteger now = new AtomicInteger(), peak = new AtomicInteger();
    Steps.Handler tracked = ctx -> {
      peak.accumulateAndGet(now.incrementAndGet(), Math::max);
      Thread.sleep(40);
      now.decrementAndGet();
      return null;
    };
    try (Engine e = new Engine(null, 3, 100, Map.of("tracked", tracked))) {
      e.saveWorkflow(Json.parse("{\"name\":\"t\",\"steps\":[{\"id\":\"a\",\"type\":\"tracked\"}]}"));
      String last = null;
      for (int i = 0; i < 20; i++) last = start(e, "t", "{}");
      await(e, last, "COMPLETED");
      Thread.sleep(200);
      assertEquals(3, peak.get());
      assertEquals(20, e.stats().get("totals").get("completed").asInt());
    }
  }

  // ---------------------------------------------------------------- surviving a stop

  @Test void picksUpWhereItStoppedAfterARestart() throws Exception {
    AtomicInteger firstRan = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of("count", ctx -> { firstRan.incrementAndGet(); return Json.obj().put("n", 7); });
    String def = """
        {"name":"durable","steps":[
          {"id":"first","type":"count"},
          {"id":"nap","type":"sleep","needs":["first"],"params":{"duration_ms":400}},
          {"id":"ask","type":"wait","needs":["first"],"params":{"signal":"go"}},
          {"id":"last","type":"transform","needs":["nap","ask"],"params":{"output":{"n":"{{steps.first.output.n}}","who":"{{steps.ask.output.who}}"}}}]}""";
    String id;
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      e.saveWorkflow(Json.parse(def));
      id = start(e, "durable", "{\"x\":1}");
      awaitStep(e, id, "ask", "WAITING");
      awaitStep(e, id, "nap", "WAITING");
    }
    Thread.sleep(500);  // the sleep's time passes while nothing is running
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      JsonNode r = e.run(id);
      assertEquals("RUNNING", r.get("status").asText());
      assertEquals(1, r.get("input").get("x").asInt());
      awaitStep(e, id, "nap", "COMPLETED");        // its timer was due, so it fires at once
      assertEquals("WAITING", step(e.run(id), "ask").get("status").asText());
      e.signal(id, "go", Json.parse("{\"who\":\"sam\"}"));
      r = await(e, id, "COMPLETED");
      assertEquals(7, step(r, "last").get("output").get("n").asInt());
      assertEquals("sam", step(r, "last").get("output").get("who").asText());
      assertEquals(1, firstRan.get(), "a step that had completed must not run again after a restart");
      assertTrue(e.openingReport().contains("resumed 1 in progress"), e.openingReport());
    }
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      assertEquals("COMPLETED", e.run(id).get("status").asText());
      assertEquals(1, firstRan.get());
    }
  }

  @Test void aStepCutOffByAStopRunsAgainWithoutUsingUpARetry() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    Steps.Handler hangs = ctx -> { entered.countDown(); Thread.sleep(60_000); return null; };
    String def = "{\"name\":\"cut\",\"steps\":[{\"id\":\"a\",\"type\":\"work\"},{\"id\":\"b\",\"type\":\"simulate\",\"needs\":[\"a\"]}]}";
    String id;
    try (Engine e = new Engine(dir, 8, 100, Map.of("work", hangs))) {
      e.saveWorkflow(Json.parse(def));
      id = start(e, "cut", "{}");
      assertTrue(entered.await(5, TimeUnit.SECONDS));
    }
    Steps.Handler works = ctx -> Json.obj().put("attempt", ctx.attempt());
    try (Engine e = new Engine(dir, 8, 100, Map.of("work", works))) {
      JsonNode r = await(e, id, "COMPLETED");
      JsonNode a = step(r, "a");
      assertEquals(2, a.get("attempts").size());
      assertTrue(a.get("attempts").get(0).get("interrupted").asBoolean());
      assertEquals(0, a.get("failures").asInt(), "max_attempts is 1, so a counted failure would have failed the run");
      assertEquals(2, a.get("output").get("attempt").asInt());
    }
  }

  @Test void aRetryThatWasPendingStillHappensAfterARestart() throws Exception {
    String def = """
        {"name":"backoff","steps":[{"id":"a","type":"simulate","retry":{"max_attempts":3,"backoff_ms":600,"multiplier":1},"params":{"fail_first":1}}]}""";
    String id;
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse(def));
      id = start(e, "backoff", "{}");
      awaitStep(e, id, "a", "RETRYING");
    }
    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertEquals("RETRYING", step(e.run(id), "a").get("status").asText());
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals(2, step(r, "a").get("attempts").size());
    }
  }

  @Test void parametersThatFillInTooLargeFailTheStepInsteadOfBreakingTheJournal() throws Exception {
    // Each placeholder is replaced by a 200 KB output, so the step's parameters come to about 20 MB: more than one
    // journal record may hold. Written anyway, the record would be taken for damage at the next start and everything
    // after it dropped.
    StringBuilder copies = new StringBuilder();
    for (int i = 0; i < 100; i++) copies.append(i == 0 ? "" : ",").append("\"{{steps.big.output}}\"");
    String id, later;
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"big\",\"type\":\"transform\",\"params\":{\"output\":\"{{input.blob}}\"}},"
          + "{\"id\":\"fan\",\"type\":\"transform\",\"needs\":[\"big\"],\"params\":{\"output\":[" + copies + "]}}]}"));
      e.saveWorkflow(Json.parse("{\"name\":\"small\",\"steps\":[{\"id\":\"s\",\"type\":\"transform\"}]}"));
      id = e.start("w", Json.obj().put("blob", "x".repeat(200_000)), null).run().get("id").asText();
      JsonNode r = await(e, id, "FAILED");
      assertEquals("COMPLETED", step(r, "big").get("status").asText());
      assertTrue(r.get("error").asText().contains("step 'fan' failed: its parameters, once filled in, are larger than 1 MB"), r.get("error").asText());
      assertEquals(1, step(r, "fan").get("attempts").size());
      later = start(e, "small", "{}");
      await(e, later, "COMPLETED");
    }
    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertFalse(e.openingReport().contains("dropped") || e.openingReport().contains("damaged"), e.openingReport());
      assertEquals("FAILED", e.run(id).get("status").asText());
      assertEquals("COMPLETED", e.run(later).get("status").asText());
    }
  }

  @Test void recoversFromAJournalCutShort() throws Exception {
    String a, b;
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"s\",\"type\":\"simulate\"}]}"));
      a = start(e, "w", "{}");
      await(e, a, "COMPLETED");
      b = start(e, "w", "{}");
      await(e, b, "COMPLETED");
    }
    Path journal = dir.resolve("journal.log");
    byte[] all = Files.readAllBytes(journal);
    Files.write(journal, java.util.Arrays.copyOf(all, all.length - 9));  // the last event, run b finishing, is torn
    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertTrue(e.openingReport().contains("dropped"), e.openingReport());
      assertEquals("COMPLETED", e.run(a).get("status").asText());
      // Run b's steps were all done; only the note that it finished was lost. It is finished again, not rerun.
      JsonNode r = await(e, b, "COMPLETED");
      assertEquals(1, step(r, "s").get("attempts").size());
    }
  }

  @Test void aSavedWorkflowStillLoadsWhenItsStepTypeHasBecomeStricter() throws Exception {
    Steps.Handler lenient = ctx -> ctx.params().get("to");
    Steps.Handler strict = new Steps.Handler() {
      @Override public JsonNode run(Steps.Ctx ctx) { return ctx.params().get("to"); }
      @Override public void validate(JsonNode p) {
        if (!p.path("to").asText().contains("@")) throw new IllegalArgumentException("params.to must be an email address");
      }
    };
    String def = "{\"name\":\"w\",\"steps\":[{\"id\":\"s\",\"type\":\"notify\",\"params\":{\"to\":\"ops\"}}]}";
    String id;
    try (Engine e = new Engine(dir, 8, 100, Map.of("notify", lenient))) {
      e.saveWorkflow(Json.parse(def));
      id = start(e, "w", "{}");
      await(e, id, "COMPLETED");
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("notify", strict))) {
      assertEquals("COMPLETED", e.run(id).get("status").asText());
      assertEquals(1, e.workflows().get("workflows").size());
      // Saving it again is a new request, so the stricter check applies.
      assertThrows(Defs.Invalid.class, () -> e.saveWorkflow(Json.parse(def.replace("ops", "noc"))));
    }
  }

  @Test void forgetsOldFinishedRunsAndShrinksTheJournal() throws Exception {
    String keep = null;
    long before;
    try (Engine e = new Engine(dir, 8, 5, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"s\",\"type\":\"transform\",\"params\":{\"output\":\"{{input.i}}\"}}]}"));
      String waiting = null;
      e.saveWorkflow(Json.parse("{\"name\":\"held\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}"));
      waiting = start(e, "held", "{}");
      for (int i = 0; i < 40; i++) { keep = start(e, "w", "{\"i\":" + i + "}"); await(e, keep, "COMPLETED"); }
      assertEquals(6, e.listRuns(null, null, null, 500).get("total").asInt(), "5 finished runs and the one still waiting");
      assertEquals("RUNNING", e.run(waiting).get("status").asText());
      e.sync();
      before = Files.size(dir.resolve("journal.log"));
      e.compact();
      assertTrue(Files.size(dir.resolve("journal.log")) < before / 3, "journal should shrink");
      String afterCompaction = start(e, "w", "{\"i\":99}");
      await(e, afterCompaction, "COMPLETED");
    }
    try (Engine e = new Engine(dir, 8, 5, null)) {
      JsonNode list = e.listRuns(null, null, null, 500);
      assertEquals(6, list.get("total").asInt());
      assertEquals(99, step(e.run(list.get("runs").get(0).get("id").asText()), "s").get("output").asInt());
      assertEquals(1, list.get("counts").get("WAITING").asInt());
    }
  }

  @Test void typicalAndSlowDurationsAreNotPushedUpByOne() {
    assertEquals(0, Engine.percentile(List.of(), 0.5));
    assertEquals(70, Engine.percentile(List.of(70L), 0.95));
    // Half of two runs took 10 ms or less; the old answer was the slower one.
    assertEquals(10, Engine.percentile(List.of(20L, 10L), 0.5));
    assertEquals(20, Engine.percentile(List.of(40L, 10L, 30L, 20L), 0.5));
    List<Long> twenty = LongStream.rangeClosed(1, 20).boxed().toList();
    assertEquals(19, Engine.percentile(twenty, 0.95));
    assertEquals(20, Engine.percentile(twenty, 1.0));
  }

  @Test void listsAndCounts() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"ok\",\"steps\":[{\"id\":\"s\",\"type\":\"simulate\"}]}"));
      e.saveWorkflow(Json.parse("{\"name\":\"bad\",\"steps\":[{\"id\":\"s\",\"type\":\"simulate\",\"params\":{\"fatal\":true}}]}"));
      String a = start(e, "ok", "{\"customer\":\"Northwind\"}");
      String b = start(e, "bad", "{}");
      await(e, a, "COMPLETED");
      await(e, b, "FAILED");
      assertEquals(1, e.listRuns("FAILED", null, null, 10).get("runs").size());
      assertEquals(1, e.listRuns(null, "ok", null, 10).get("runs").size());
      assertEquals(a, e.listRuns(null, null, "northwind", 10).get("runs").get(0).get("id").asText());
      assertEquals(2, e.listRuns(null, null, null, 1).get("matched").asInt());
      assertEquals(1, e.listRuns(null, null, null, 1).get("runs").size());
      // A page at a time, newest first: the second page of one is the older run, and past the end there is nothing.
      assertEquals(b, e.listRuns(null, null, null, 1, 0).get("runs").get(0).get("id").asText());
      assertEquals(a, e.listRuns(null, null, null, 1, 1).get("runs").get(0).get("id").asText());
      assertEquals(2, e.listRuns(null, null, null, 1, 1).get("matched").asInt());
      assertEquals(0, e.listRuns(null, null, null, 1, 2).get("runs").size());
      assertEquals(0, e.listRuns("FAILED", null, null, 10, 1).get("runs").size());
      JsonNode stats = e.stats();
      assertEquals(1, stats.get("totals").get("completed").asInt());
      assertEquals(1, stats.get("totals").get("failed").asInt());
      assertEquals(1, stats.get("recent_failures").size());
      assertEquals("bad", stats.get("flaky_steps").get(0).get("workflow").asText());
      assertEquals(2, e.workflows().get("workflows").size());
    }
  }

  @Test void theSampleWorkflowsAreValid() throws Exception {
    try (Engine e = memory()) {
      Demo.install(e);
      assertEquals(Demo.WORKFLOWS.size(), e.workflows().get("workflows").size());
      String id = start(e, "trial-reminder", "{\"account\":\"acct_1\",\"plan\":\"team\"}");
      awaitStep(e, id, "trial-period", "WAITING");
    }
  }

  @Test void theSampleThatCallsThisServerNamesThePortItIsReallyOn() throws Exception {
    try (Engine e = new Engine(dir, 8, 100, null)) {
      Demo.install(e, 9123);
      assertEquals("http://127.0.0.1:9123/api/meta", e.workflow("uptime-probe").get("example_input").get("url").asText());
      Demo.install(e, 9123);
      assertEquals(1, e.workflow("uptime-probe").get("version").asInt(), "the same port again changes nothing");
    }
    // Started again on another port: the example follows, as a new version, and the other samples are left alone.
    try (Engine e = new Engine(dir, 8, 100, null)) {
      Demo.install(e, 9200);
      assertEquals("http://127.0.0.1:9200/api/meta", e.workflow("uptime-probe").get("example_input").get("url").asText());
      assertEquals(2, e.workflow("uptime-probe").get("version").asInt());
      assertEquals(1, e.workflow("order-checkout").get("version").asInt());
      // Someone pointed the example somewhere else: that is theirs now, and stays.
      ObjectNode edited = (ObjectNode) e.workflow("uptime-probe").get("definition");
      ((ObjectNode) edited.get("example_input")).put("url", "https://status.example/health");
      e.saveWorkflow(edited);
      Demo.install(e, 9300);
      assertEquals("https://status.example/health", e.workflow("uptime-probe").get("example_input").get("url").asText());
    }
  }

  @Test void aDecimalReachesTheNextStepExactlyAsItWasGiven() throws Exception {
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[{"id":"a","type":"transform","params":{"output":{"n":"{{input.n}}","text":"total {{input.price}}"}}},
            {"id":"b","type":"transform","needs":["a"],"when":"steps.a.output.n > 1.5 && input.price == 1.1","params":{"output":"{{steps.a.output}}"}}]}"""));
      String id = start(e, "w", "{\"n\":123456789012345678.91,\"price\":1.10}");
      await(e, id, "COMPLETED");
    }
    try (Engine e = new Engine(dir, 8, 100, null)) {   // and as it was after it has been through the journal
      JsonNode out = step(e.run(e.listRuns(null, null, null, 1).get("runs").get(0).get("id").asText()), "b").get("output");
      assertEquals("{\"n\":123456789012345678.91,\"text\":\"total 1.10\"}", Json.text(out));
    }
    assertEquals("[1E+999]", Json.text(Json.parse("[1e999]")));
  }

  @Test void whatIsNestedTooDeepToBeReadBackIsNeverWritten() throws Exception {
    Map<String, Steps.Handler> deep = Map.of("deep", ctx -> Json.parse("[".repeat(998) + "]".repeat(998)));
    try (Engine e = new Engine(dir, 8, 100, deep)) {
      e.saveWorkflow(Json.parse("""
          {"name":"wrap","steps":[{"id":"a","type":"transform","params":{"output":{"x":{"y":"{{input}}"}}}},
            {"id":"b","type":"transform","needs":["a"],"params":{"output":{"x":{"y":"{{steps.a.output}}"}}}}]}"""));
      e.saveWorkflow(Json.parse("{\"name\":\"fetch\",\"steps\":[{\"id\":\"a\",\"type\":\"deep\",\"retry\":{\"max_attempts\":3}}]}"));
      String most = "[".repeat(497) + "]".repeat(497);
      assertTrue(assertThrows(IllegalArgumentException.class, () -> start(e, "wrap", "[[[[" + most + "]]]]")).getMessage().contains("nested more than 500 levels deep"));
      JsonNode r = await(e, start(e, "wrap", most), "FAILED");   // 'a' is just within the limit, and 'b' would put it inside two more
      assertEquals("step 'b' failed: its parameters, once filled in, are nested more than 500 levels deep", r.get("error").asText());
      JsonNode f = await(e, start(e, "fetch", "{}"), "FAILED");
      assertEquals(1, step(f, "a").get("attempts").size());
      assertTrue(f.get("error").asText().contains("output is nested more than 500"), f.get("error").asText());
    }
    // Written out, the output of 'fetch' would have kept the folder from being opened again.
    try (Engine e = new Engine(dir, 8, 100, deep)) { assertEquals(2, e.listRuns(null, null, null, 10).get("total").asInt()); }
  }

  @Test void aWaitThatIsAnsweredOrCancelledLeavesNoTimerBehind() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"ask\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\",\"timeout_ms\":2592000000}}]}"));
      e.saveWorkflow(Json.parse("""
          {"name":"later","steps":[{"id":"nap","type":"sleep","params":{"duration_ms":2592000000}},
            {"id":"again","type":"simulate","retry":{"max_attempts":5,"backoff_ms":3600000,"max_backoff_ms":3600000},"params":{"fail_first":4}}]}"""));
      for (int i = 0; i < 20; i++) {
        String id = start(e, "ask", "{}");
        e.signal(id, "go", null);
        await(e, id, "COMPLETED");
        String other = start(e, "later", "{}");
        awaitStep(e, other, "again", "RETRYING");
        e.cancel(other);
      }
      // Each used to keep its timer, and what the timer refers to, for the whole month.
      assertTrue(e.timersSet() < 5, e.timersSet() + " timers are still set");
    }
  }

  @Test void aLongRunThatHasJustFinishedIsNotTheFirstForgottenAfterCompactionAndARestart() throws Exception {
    String slow;
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"ask\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}"));
      slow = start(e, "ask", "{}");
      for (int i = 0; i < 4; i++) {
        String id = start(e, "ask", "{}");
        e.signal(id, "go", null);
        await(e, id, "COMPLETED");
        Thread.sleep(2);
      }
      e.signal(slow, "go", null);
      await(e, slow, "COMPLETED");
      e.compact();
    }
    try (Engine e = new Engine(dir, 8, 2, null)) {
      assertEquals(2, e.listRuns(null, null, null, 10).get("total").asInt());
      assertEquals("COMPLETED", e.run(slow).get("status").asText());
    }
  }

  @Test void aWaitForASignalWithNoNameFailsInsteadOfWaitingForEver() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"{{input.team}}\"}}]}"));
      for (String input : new String[] {"{}", "{\"team\":\" \"}", "{\"team\":null}"})
        assertEquals("step 'a' failed: the name of the signal to wait for, '{{input.team}}', came out as nothing", await(e, start(e, "w", input), "FAILED").get("error").asText());
      assertTrue(await(e, start(e, "w", "{\"team\":[1]}"), "FAILED").get("error").asText().endsWith("came out as an object or a list"));
      assertTrue(await(e, start(e, "w", "{\"team\":\"" + "x".repeat(201) + "\"}"), "FAILED").get("error").asText().endsWith("longer than 200 characters"));
      String id = start(e, "w", "{\"team\":42}");   // a number is a name like any other
      e.signal(id, "42", null);
      await(e, id, "COMPLETED");
      assertThrows(Defs.Invalid.class, () -> e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"" + "x".repeat(201) + "\"}}]}")));
    }
  }

  @Test void aSecondEarlySignalDoesNotReplaceTheFirst() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[{"id":"open","type":"wait","params":{"signal":"open"}},
            {"id":"ask","type":"wait","needs":["open"],"params":{"signal":"approve"}}]}"""));
      String id = start(e, "w", "{}");
      e.signal(id, "approve", Json.parse("{\"approved\":false}"));
      String why = assertThrows(Engine.Conflict.class, () -> e.signal(id, "approve", Json.parse("{\"approved\":true}"))).getMessage();
      assertTrue(why.contains("already being kept"), why);
      e.signal(id, "open", null);
      assertFalse(step(await(e, id, "COMPLETED"), "ask").get("output").get("approved").asBoolean());
    }
  }

  @Test void theFailuresThatHappenedLastAreListedFirst() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[{"id":"ask","type":"wait","params":{"signal":"go"}},
            {"id":"stop","type":"simulate","needs":["ask"],"params":{"fatal":true}}]}"""));
      String oldest = start(e, "w", "{}");
      for (int i = 0; i < 9; i++) {
        String id = start(e, "w", "{}");
        e.signal(id, "go", null);
        await(e, id, "FAILED");
      }
      Thread.sleep(5);
      e.signal(oldest, "go", null);
      await(e, oldest, "FAILED");
      JsonNode recent = e.stats().get("recent_failures");
      assertEquals(8, recent.size());
      assertEquals(oldest, recent.get(0).get("id").asText());
    }
  }

  @Test void runsAreFoundByTheirError() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"params\":{\"fatal\":true,\"error\":\"{{input.why}}\"}}]}"));
      String one = start(e, "w", "{\"why\":\"Payments refused the card\"}"), two = start(e, "w", "{\"why\":\"no courier\"}");
      await(e, one, "FAILED");
      await(e, two, "FAILED");
      JsonNode found = e.listRuns(null, null, "step 'a' failed: payments", 10);
      assertEquals(1, found.get("matched").asInt());
      assertEquals(one, found.get("runs").get(0).get("id").asText());
    }
  }

  @Test void aSecretReachesTheCallAndNothingThatIsKept() throws Exception {
    java.util.List<String> sent = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    // Repeats what it was given in its answer, or in its error, as some servers do.
    Steps.Handler echo = ctx -> {
      String token = ctx.params().get("token").asText();
      sent.add(ctx.params().get("note").asText() + "|" + token);
      if (ctx.params().path("refuse").asBoolean()) throw new Steps.Fatal("bad token '" + token + "'");
      return Json.obj().set("got", Json.arr().add("you sent " + token));
    };
    java.util.function.UnaryOperator<String> vault = name -> name.equals("PAY") ? "hunter2" : null;
    String def = """
        {"name":"%s","steps":[{"id":"a","type":"echo","params":{"token":"Bearer {{secret.%s}}","note":"{{input.note}}","refuse":"{{input.refuse}}"},
          "undo":{"type":"echo","params":{"token":"{{secret.PAY}}","note":"undo"}}},
          {"id":"b","type":"simulate","needs":["a"],"params":{"fatal":"{{input.stop}}"}}]}""";
    try (Engine e = new Engine(dir, 8, 100, Map.of("echo", echo), vault)) {
      e.saveWorkflow(Json.parse(def.formatted("w", "PAY")));
      e.saveWorkflow(Json.parse(def.formatted("unset", "NOPE")));
      JsonNode r = await(e, start(e, "w", "{\"note\":\"{{secret.PAY}}\",\"stop\":true}"), "COMPENSATED");
      // What a run was given is text, and is not filled in a second time.
      assertEquals(List.of("{{secret.PAY}}|Bearer hunter2", "undo|hunter2"), sent);
      assertEquals("Bearer {{secret.PAY}}", step(r, "a").get("resolved_params").get("token").asText());
      assertEquals("you sent Bearer {{secret.PAY}}", step(r, "a").get("output").get("got").get(0).asText());
      JsonNode refused = await(e, start(e, "w", "{\"refuse\":true}"), "FAILED");
      assertEquals("step 'a' failed: bad token 'Bearer {{secret.PAY}}'", refused.get("error").asText());
      assertEquals("step 'a' failed: the secret 'NOPE' is not set; start the server with BATON_SECRET_NOPE in its environment", await(e, start(e, "unset", "{}"), "FAILED").get("error").asText());
    }
    assertFalse(Files.readString(dir.resolve("journal.log"), java.nio.charset.StandardCharsets.ISO_8859_1).contains("hunter2"));
  }

  @Test void theListOfWorkflowsCountsTheRunsOfEach() throws Exception {
    try (Engine e = memory()) {
      for (String name : new String[] {"quick", "held", "idle"})
        e.saveWorkflow(Json.parse("{\"name\":\"" + name + "\",\"steps\":[{\"id\":\"a\",\"type\":" + (name.equals("held") ? "\"wait\",\"params\":{\"signal\":\"go\"}" : "\"transform\"") + "}]}"));
      await(e, start(e, "quick", "{}"), "COMPLETED");
      await(e, start(e, "quick", "{}"), "COMPLETED");
      start(e, "held", "{}");
      Map<String, String> seen = new java.util.TreeMap<>();
      e.workflows().get("workflows").forEach(w -> seen.put(w.get("name").asText(), w.get("runs").asInt() + " runs, " + w.get("active").asInt() + " active"));
      assertEquals(Map.of("quick", "2 runs, 0 active", "held", "1 runs, 1 active", "idle", "0 runs, 0 active"), seen);
    }
  }

  @Test void theFiguresCountEveryWaitingStepButListOnlyTheOldest() throws Exception {
    try (Engine e = memory()) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}},{\"id\":\"b\",\"type\":\"wait\",\"params\":{\"signal\":\"ok\"}}]}"));
      String first = start(e, "w", "{}");
      for (int i = 0; i < Engine.MAX_WAITING_LISTED; i++) start(e, "w", "{}");
      long give = System.currentTimeMillis() + 10_000;
      while (e.waiting().size() < 2 * Engine.MAX_WAITING_LISTED + 2 && System.currentTimeMillis() < give) Thread.sleep(5);
      JsonNode s = e.stats();
      assertEquals(2 * Engine.MAX_WAITING_LISTED + 2, s.get("waiting_count").asInt());
      assertEquals(Engine.MAX_WAITING_LISTED, s.get("waiting").size());
      assertEquals(first, s.get("waiting").get(0).get("run").asText());
    }
  }
}
