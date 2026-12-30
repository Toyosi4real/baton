package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Undoing the completed steps of a run that failed or was cancelled. */
class CompensationTest {
  @TempDir Path dir;

  private static JsonNode await(Engine e, String id, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode r = e.run(id);
      if (r.get("status").asText().equals(status)) return r;
      if (System.currentTimeMillis() > deadline) { fail("run stayed " + r.get("status").asText() + ", expected " + status + ": " + r); }
      Thread.sleep(10);
    }
  }

  private static JsonNode step(JsonNode run, String id) {
    for (JsonNode s : run.get("steps")) if (s.get("id").asText().equals(id)) return s;
    throw new AssertionError("no step " + id);
  }

  private static JsonNode undo(JsonNode run, String id) { return step(run, id).get("undo_state"); }

  private static String start(Engine e, String wf) { return e.start(wf, Json.parse("{\"order\":\"A7\"}"), null).run().get("id").asText(); }

  private static List<String> texts(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.asText()));
    return out;
  }

  private static List<String> events(JsonNode run, String type) {
    List<String> out = new ArrayList<>();
    for (JsonNode e : run.get("history")) if (e.get("t").asText().equals(type)) out.add(e.path("step").asText());
    return out;
  }

  /** An undo that writes down the name it was given, so a test can see which ran and in what order. */
  private static Steps.Handler noting(List<String> log) {
    return ctx -> { log.add(ctx.params().path("name").asText()); return Json.obj().put("undid", ctx.params().path("name").asText()); };
  }

  private static final String THREE_THEN_FAIL = """
      {"name":"saga","steps":[
        {"id":"reserve","type":"transform","params":{"output":{"ref":"rsv-{{input.order}}"}},
         "undo":{"type":"note","params":{"name":"reserve","ref":"{{steps.reserve.output.ref}}"}}},
        {"id":"charge","type":"transform","needs":["reserve"],"params":{"output":{"id":"ch-{{input.order}}"}},
         "undo":{"type":"note","params":{"name":"charge","id":"{{steps.charge.output.id}}","held":"{{steps.reserve.output.ref}}"}}},
        {"id":"audit","type":"transform","needs":["charge"]},
        {"id":"points","type":"transform","needs":["audit"],"undo":{"type":"note","params":{"name":"points"}}},
        {"id":"courier","type":"simulate","needs":["points"],"params":{"fatal":true,"error":"no courier"},
         "undo":{"type":"note","params":{"name":"courier"}}},
        {"id":"email","type":"transform","needs":["courier"],"undo":{"type":"note","params":{"name":"email"}}}]}""";

  @Test void aFailedRunUndoesItsCompletedStepsNewestFirst() throws Exception {
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    try (Engine e = new Engine(null, 8, 100, Map.of("note", noting(log)))) {
      e.saveWorkflow(Json.parse(THREE_THEN_FAIL));
      String id = start(e, "saga");
      JsonNode r = await(e, id, "COMPENSATED");

      assertEquals(List.of("points", "charge", "reserve"), log);
      assertEquals("step 'courier' failed: no courier", r.get("error").asText(), "the run keeps the reason it did not complete");
      JsonNode c = r.get("compensation");
      assertEquals("FAILED", c.get("reason").asText());
      assertEquals(List.of("points", "charge", "reserve"), texts(c.get("order")));
      assertEquals(3, c.get("total").asInt());
      assertEquals(3, c.get("done").asInt());
      assertFalse(c.has("error"));

      // An undo is filled in from its own step's output, and from the steps before it.
      assertEquals("ch-A7", undo(r, "charge").get("resolved_params").get("id").asText());
      assertEquals("rsv-A7", undo(r, "charge").get("resolved_params").get("held").asText());
      assertEquals("charge", undo(r, "charge").get("output").get("undid").asText());
      assertEquals(2, undo(r, "charge").get("order").asInt());
      assertEquals("COMPLETED", undo(r, "reserve").get("status").asText());

      // Only steps that completed and have an undo are undone: not the one that failed, nor the one that never ran.
      assertEquals("FAILED", step(r, "courier").get("status").asText());
      assertNull(undo(r, "courier"));
      assertEquals("CANCELLED", step(r, "email").get("status").asText());
      assertNull(undo(r, "email"));
      assertNull(undo(r, "audit"));
      assertEquals("COMPLETED", step(r, "charge").get("status").asText(), "the step did complete; that it was undone is recorded beside it");

      // Every transition is in the history, in the order it happened.
      List<String> types = new ArrayList<>();
      r.get("history").forEach(ev -> types.add(ev.get("t").asText()));
      int began = types.indexOf("compensation_started");
      assertTrue(began > types.indexOf("step_failed"));
      assertEquals(List.of("undo_started", "undo_completed", "undo_started", "undo_completed", "undo_started", "undo_completed", "run_finished"),
          types.subList(began + 1, types.size()));
      assertEquals(List.of("points", "charge", "reserve"), events(r, "undo_completed"));

      // There is nothing left to continue from, and nothing left to undo.
      assertTrue(assertThrows(Engine.Conflict.class, () -> e.retry(id)).getMessage().contains("have been undone"));
      assertThrows(Engine.Conflict.class, () -> e.compensate(id));
      assertThrows(Engine.Conflict.class, () -> e.cancel(id));
      assertThrows(Engine.Conflict.class, () -> e.signal(id, "x", null));
      assertEquals(1, e.listRuns("COMPENSATED", null, null, 10).get("runs").size());
      assertEquals(1, e.stats().get("totals").get("compensated").asInt());
    }
  }

  @Test void theOrderIsTheOrderStepsCompletedInNotTheOrderTheyWereWritten() throws Exception {
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    try (Engine e = new Engine(null, 8, 100, Map.of("note", noting(log)))) {
      e.saveWorkflow(Json.parse("""
          {"name":"race","steps":[
            {"id":"slow","type":"simulate","params":{"latency_ms":250},"undo":{"type":"note","params":{"name":"slow"}}},
            {"id":"quick","type":"simulate","params":{"latency_ms":20},"undo":{"type":"note","params":{"name":"quick"}}},
            {"id":"boom","type":"simulate","needs":["quick"],"params":{"latency_ms":60,"fatal":true}}]}"""));
      // 'boom' fails while 'slow' is still running. The run lets it finish, and so it is the last to complete and the first undone.
      JsonNode r = await(e, start(e, "race"), "COMPENSATED");
      assertEquals(List.of("slow", "quick"), log);
      assertEquals(1, undo(r, "slow").get("order").asInt());
    }
  }

  @Test void anUndoIsRetriedLikeAStep() throws Exception {
    List<String> keys = Collections.synchronizedList(new ArrayList<>());
    Steps.Handler flaky = ctx -> {
      keys.add(ctx.idempotencyKey());
      if (ctx.attempt() < 3) throw new Exception("refund API returned 502");
      return Json.obj().put("refunded", true);
    };
    try (Engine e = new Engine(null, 8, 100, Map.of("refund", flaky))) {
      e.saveWorkflow(Json.parse("""
          {"name":"flaky-undo","steps":[
            {"id":"charge","type":"transform","undo":{"type":"refund","retry":{"max_attempts":4,"backoff_ms":40,"multiplier":2}}},
            {"id":"ship","type":"simulate","needs":["charge"],"params":{"fatal":true}}]}"""));
      String id = start(e, "flaky-undo");
      JsonNode r = await(e, id, "COMPENSATED");
      JsonNode u = undo(r, "charge");
      assertEquals(3, u.get("attempts").size());
      assertEquals("refund API returned 502", u.get("attempts").get(0).get("error").asText());
      assertFalse(u.get("attempts").get(2).has("error"));
      long gap1 = u.get("attempts").get(1).get("start").asLong() - u.get("attempts").get(0).get("end").asLong();
      long gap2 = u.get("attempts").get(2).get("start").asLong() - u.get("attempts").get(1).get("end").asLong();
      assertTrue(gap1 >= 35 && gap2 >= 75, gap1 + " then " + gap2);
      assertEquals(List.of(id + "/charge/undo", id + "/charge/undo", id + "/charge/undo"), keys, "every attempt of an undo has the same key, and not the step's");
      assertEquals(5, r.get("attempts").asInt(), "one for each of the two steps, and three for the undo");
    }
  }

  @Test void anUndoThatFailsForGoodStopsTheRestUntilAPersonResumes() throws Exception {
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    AtomicBoolean refundsDown = new AtomicBoolean(true);
    Steps.Handler note = noting(log);
    Steps.Handler refund = ctx -> {
      if (refundsDown.get()) throw new Exception("refunds are down");
      return note.run(ctx);
    };
    try (Engine e = new Engine(null, 8, 100, Map.of("note", note, "refund", refund))) {
      e.saveWorkflow(Json.parse("""
          {"name":"stuck","steps":[
            {"id":"reserve","type":"transform","undo":{"type":"note","params":{"name":"reserve"}}},
            {"id":"charge","type":"transform","needs":["reserve"],
             "undo":{"type":"refund","retry":{"max_attempts":2,"backoff_ms":10},"params":{"name":"charge"}}},
            {"id":"points","type":"transform","needs":["charge"],"undo":{"type":"note","params":{"name":"points"}}},
            {"id":"courier","type":"simulate","needs":["points"],"params":{"fatal":true,"error":"no courier"}}]}"""));
      String id = start(e, "stuck");
      JsonNode r = await(e, id, "COMPENSATION_FAILED");
      assertEquals(List.of("points"), log);
      assertEquals("step 'courier' failed: no courier", r.get("error").asText());
      JsonNode c = r.get("compensation");
      assertEquals("the undo of step 'charge' failed: refunds are down", c.get("error").asText());
      assertEquals("charge", c.get("failed").asText());
      assertEquals(1, c.get("done").asInt());
      assertEquals("FAILED", undo(r, "charge").get("status").asText());
      assertEquals(2, undo(r, "charge").get("attempts").size());
      assertEquals("PENDING", undo(r, "reserve").get("status").asText(), "an earlier step is not undone past a later one that is still in place");
      assertEquals(0, undo(r, "reserve").get("attempts").size());
      assertEquals(1, e.stats().get("recent_failures").size());
      assertThrows(Engine.Conflict.class, () -> e.compensate(id));

      // Still down: resuming gives the failed undo its attempts again, and stops in the same place.
      e.retry(id);
      r = await(e, id, "COMPENSATION_FAILED");
      assertEquals(4, undo(r, "charge").get("attempts").size());
      assertEquals(List.of("points"), log);

      refundsDown.set(false);
      e.retry(id);
      r = await(e, id, "COMPENSATED");
      assertEquals(List.of("points", "charge", "reserve"), log, "an undo that had completed is not run again when the rest resume");
      assertEquals(1, undo(r, "points").get("attempts").size());
      assertEquals(5, undo(r, "charge").get("attempts").size());
      assertFalse(r.get("compensation").has("error"));
      assertEquals(2, events(r, "compensation_resumed").size());
    }
  }

  @Test void anUndoWithAFatalErrorIsNotRetried() throws Exception {
    try (Engine e = new Engine(null, 8, 100, null)) {
      e.saveWorkflow(Json.parse("""
          {"name":"fatal-undo","steps":[
            {"id":"a","type":"transform","undo":{"type":"simulate","retry":{"max_attempts":5,"backoff_ms":10},"params":{"fatal":true,"error":"already settled"}}},
            {"id":"b","type":"simulate","needs":["a"],"params":{"fatal":true}}]}"""));
      JsonNode r = await(e, start(e, "fatal-undo"), "COMPENSATION_FAILED");
      assertEquals(1, undo(r, "a").get("attempts").size());
      assertEquals("the undo of step 'a' failed: already settled", r.get("compensation").get("error").asText());
    }
  }

  @Test void anUndoWhoseParametersFillInTooLargeFailsAndLeavesTheRestInPlace() throws Exception {
    StringBuilder copies = new StringBuilder();
    for (int i = 0; i < 10; i++) copies.append(i == 0 ? "" : ",").append("\"{{steps.a.output}}\"");
    try (Engine e = new Engine(null, 8, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"big-undo\",\"steps\":["
          + "{\"id\":\"first\",\"type\":\"transform\",\"undo\":{\"type\":\"transform\"}},"
          + "{\"id\":\"a\",\"type\":\"transform\",\"needs\":[\"first\"],\"params\":{\"output\":\"{{input.blob}}\"},"
          + "\"undo\":{\"type\":\"transform\",\"retry\":{\"max_attempts\":4,\"backoff_ms\":10},\"params\":{\"output\":[" + copies + "]}}},"
          + "{\"id\":\"b\",\"type\":\"simulate\",\"needs\":[\"a\"],\"params\":{\"fatal\":true}}]}"));
      String id = e.start("big-undo", Json.obj().put("blob", "x".repeat(200_000)), null).run().get("id").asText();
      JsonNode r = await(e, id, "COMPENSATION_FAILED");
      assertEquals("the undo of step 'a' failed: its parameters, once filled in, are larger than 1 MB", r.get("compensation").get("error").asText());
      assertEquals(1, undo(r, "a").get("attempts").size());
      assertEquals("PENDING", undo(r, "first").get("status").asText());
    }
  }

  @Test void aRunWithNothingToUndoFailsAsItAlwaysDid() throws Exception {
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    try (Engine e = new Engine(null, 8, 100, Map.of("note", noting(log)))) {
      e.saveWorkflow(Json.parse("""
          {"name":"early","steps":[
            {"id":"check","type":"transform"},
            {"id":"charge","type":"simulate","needs":["check"],"params":{"fail_first":1,"error":"card declined"},"undo":{"type":"note","params":{"name":"charge"}}},
            {"id":"skipped","type":"transform","needs":["check"],"when":"input.order == 'never'","undo":{"type":"note","params":{"name":"skipped"}}},
            {"id":"ship","type":"simulate","needs":["charge","skipped"],"params":{"fatal":true,"error":"no courier"}}]}"""));
      String id = start(e, "early");
      JsonNode r = await(e, id, "FAILED");
      assertFalse(r.has("compensation"));
      assertFalse(r.get("can_undo").asBoolean());
      assertTrue(log.isEmpty());
      assertTrue(assertThrows(Engine.Conflict.class, () -> e.compensate(id)).getMessage().contains("has an undo"));

      // Retrying from the failure still works. This time 'charge' completes, so the later failure undoes it; the skipped step is left alone.
      e.retry(id);
      r = await(e, id, "COMPENSATED");
      assertEquals(List.of("charge"), log);
      assertEquals("step 'ship' failed: no courier", r.get("error").asText());
    }
  }

  @Test void cancellingARunUndoesWhatItHadDone() throws Exception {
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    String def = """
        {"name":"held","steps":[
          {"id":"reserve","type":"transform","undo":{"type":"note","params":{"name":"reserve"}}},
          {"id":"ask","type":"wait","needs":["reserve"],"params":{"signal":"go"}},
          {"id":"ship","type":"transform","needs":["ask"],"undo":{"type":"note","params":{"name":"ship"}}}]}""";
    try (Engine e = new Engine(null, 8, 100, Map.of("note", noting(log)))) {
      e.saveWorkflow(Json.parse(def));
      String id = start(e, "held");
      while (!step(e.run(id), "ask").get("status").asText().equals("WAITING")) Thread.sleep(5);
      assertTrue(e.run(id).get("can_undo").asBoolean());
      e.cancel(id);
      JsonNode r = await(e, id, "COMPENSATED");
      assertEquals(List.of("reserve"), log);
      assertEquals("CANCELLED", r.get("compensation").get("reason").asText());
      assertFalse(r.has("error"));
      assertEquals("CANCELLED", step(r, "ask").get("status").asText());

      // Asked not to, the cancel leaves things as they are; a person can still ask for the undo afterwards.
      String second = start(e, "held");
      while (!step(e.run(second), "ask").get("status").asText().equals("WAITING")) Thread.sleep(5);
      e.cancel(second, false);
      r = e.run(second);
      assertEquals("CANCELLED", r.get("status").asText());
      assertTrue(r.get("can_undo").asBoolean());
      assertEquals(1, log.size());
      assertThrows(Engine.Conflict.class, () -> e.retry(second));
      e.compensate(second);
      r = await(e, second, "COMPENSATED");
      assertEquals(List.of("reserve", "reserve"), log);
      assertEquals("CANCELLED", r.get("compensation").get("reason").asText());
    }
  }

  @Test void aManualWorkflowStopsAsFailedAndLeavesTheChoiceToAPerson() throws Exception {
    List<String> log = Collections.synchronizedList(new ArrayList<>());
    AtomicBoolean courierDown = new AtomicBoolean(true);
    Steps.Handler courier = ctx -> { if (courierDown.get()) throw new Steps.Fatal("no courier"); return Json.obj().put("booked", true); };
    String def = """
        {"name":"by-hand","compensation":"manual","steps":[
          {"id":"charge","type":"transform","undo":{"type":"note","params":{"name":"charge"}}},
          {"id":"courier","type":"courier","needs":["charge"]},
          {"id":"handover","type":"wait","needs":["courier"],"params":{"signal":"collected"}}]}""";
    try (Engine e = new Engine(null, 8, 100, Map.of("note", noting(log), "courier", courier))) {
      e.saveWorkflow(Json.parse(def));
      assertEquals("manual", e.workflow("by-hand").get("compensation").asText());

      // One choice: put right what was wrong and carry on from the failure. Nothing was undone, so nothing is repeated.
      String fixed = start(e, "by-hand");
      JsonNode r = await(e, fixed, "FAILED");
      assertTrue(r.get("can_undo").asBoolean());
      assertTrue(log.isEmpty());
      courierDown.set(false);
      e.retry(fixed);
      while (!step(e.run(fixed), "handover").get("status").asText().equals("WAITING")) Thread.sleep(5);
      e.signal(fixed, "collected", null);
      await(e, fixed, "COMPLETED");
      assertTrue(log.isEmpty());
      assertTrue(assertThrows(Engine.Conflict.class, () -> e.compensate(fixed)).getMessage().contains("only a failed or cancelled run"));

      // The other: give up on it and undo what it did.
      courierDown.set(true);
      String dropped = start(e, "by-hand");
      await(e, dropped, "FAILED");
      e.compensate(dropped);
      r = await(e, dropped, "COMPENSATED");
      assertEquals(List.of("charge"), log);
      assertEquals("FAILED", r.get("compensation").get("reason").asText());
      assertEquals("step 'courier' failed: no courier", r.get("error").asText());

      // Cancelling follows the workflow's setting, so here it undoes nothing unless told to.
      courierDown.set(false);
      String left = start(e, "by-hand");
      while (!step(e.run(left), "handover").get("status").asText().equals("WAITING")) Thread.sleep(5);
      e.cancel(left);
      assertEquals("CANCELLED", e.run(left).get("status").asText());
      assertEquals(1, log.size());
      String told = start(e, "by-hand");
      while (!step(e.run(told), "handover").get("status").asText().equals("WAITING")) Thread.sleep(5);
      e.cancel(told, true);
      await(e, told, "COMPENSATED");
      assertEquals(2, log.size());
    }
  }

  @Test void undoingCanBeStoppedAndResumed() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    AtomicBoolean hang = new AtomicBoolean(true);
    AtomicInteger ran = new AtomicInteger();
    Steps.Handler slowUndo = ctx -> {
      ran.incrementAndGet();
      if (hang.get()) { entered.countDown(); Thread.sleep(60_000); }
      return Json.obj().put("ok", true);
    };
    try (Engine e = new Engine(null, 8, 100, Map.of("slow-undo", slowUndo))) {
      e.saveWorkflow(Json.parse("""
          {"name":"stoppable","steps":[
            {"id":"a","type":"transform","undo":{"type":"slow-undo"}},
            {"id":"b","type":"transform","needs":["a"],"undo":{"type":"slow-undo"}},
            {"id":"c","type":"simulate","needs":["b"],"params":{"fatal":true}}]}"""));
      String id = start(e, "stoppable");
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      JsonNode r = e.run(id);
      assertEquals("COMPENSATING", r.get("status").asText());
      assertEquals("b", r.get("compensation").get("current").asText());
      assertThrows(Engine.Conflict.class, () -> e.retry(id));
      assertThrows(Engine.Conflict.class, () -> e.compensate(id));

      e.cancel(id);
      r = e.run(id);
      assertEquals("COMPENSATION_FAILED", r.get("status").asText());
      assertEquals("the undoing was stopped before it finished", r.get("compensation").get("error").asText());
      assertEquals("FAILED", undo(r, "b").get("status").asText());
      assertTrue(undo(r, "b").get("attempts").get(0).get("interrupted").asBoolean());
      assertEquals("PENDING", undo(r, "a").get("status").asText());

      hang.set(false);
      e.retry(id);
      r = await(e, id, "COMPENSATED");
      assertEquals(2, undo(r, "b").get("attempts").size());
      assertEquals(3, ran.get());
    }
  }

  // ---------------------------------------------------------------- surviving a stop

  private static final String DURABLE = """
      {"name":"durable-undo","steps":[
        {"id":"a","type":"transform","undo":{"type":"undo-a"}},
        {"id":"b","type":"transform","needs":["a"],"undo":{"type":"undo-b"}},
        {"id":"c","type":"transform","needs":["b"],"undo":{"type":"undo-c"}},
        {"id":"d","type":"simulate","needs":["c"],"params":{"fatal":true,"error":"no courier"}}]}""";

  @Test void aStopInTheMiddleOfUndoingIsPickedUpWithoutRepeatingAnUndoThatCompleted() throws Exception {
    AtomicInteger a = new AtomicInteger(), b = new AtomicInteger(), c = new AtomicInteger();
    CountDownLatch entered = new CountDownLatch(1);
    Steps.Handler countA = ctx -> { a.incrementAndGet(); return Json.obj().put("undone", "a"); };
    Steps.Handler countC = ctx -> { c.incrementAndGet(); return Json.obj().put("undone", "c"); };
    Steps.Handler hangs = ctx -> { b.incrementAndGet(); entered.countDown(); Thread.sleep(60_000); return null; };
    String id;
    try (Engine e = new Engine(dir, 8, 100, Map.of("undo-a", countA, "undo-b", hangs, "undo-c", countC))) {
      e.saveWorkflow(Json.parse(DURABLE));
      id = start(e, "durable-undo");
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      JsonNode r = e.run(id);
      assertEquals("COMPENSATING", r.get("status").asText());
      assertEquals("COMPLETED", undo(r, "c").get("status").asText());
      assertEquals("RUNNING", undo(r, "b").get("status").asText());
    }
    // The engine stopped with the undo of 'c' recorded, the undo of 'b' cut off and the undo of 'a' not yet begun.
    Steps.Handler works = ctx -> { b.incrementAndGet(); return Json.obj().put("attempt", ctx.attempt()); };
    try (Engine e = new Engine(dir, 8, 100, Map.of("undo-a", countA, "undo-b", works, "undo-c", countC))) {
      assertTrue(e.openingReport().contains("resumed 1 in progress"), e.openingReport());
      JsonNode r = await(e, id, "COMPENSATED");
      assertEquals(1, c.get(), "an undo whose result was recorded must not run again after a restart");
      assertEquals(2, b.get(), "the undo that was cut off runs again");
      assertEquals(1, a.get());
      JsonNode ub = undo(r, "b");
      assertEquals(2, ub.get("attempts").size());
      assertTrue(ub.get("attempts").get(0).get("interrupted").asBoolean());
      assertEquals(0, ub.get("failures").asInt(), "max_attempts is 1, so a counted failure would have stopped the undoing");
      assertEquals(2, ub.get("output").get("attempt").asInt());
      assertEquals(List.of("c", "b", "a"), events(r, "undo_completed"));
      assertEquals(List.of("c", "b", "a"), texts(r.get("compensation").get("order")));
      assertEquals("step 'd' failed: no courier", r.get("error").asText());
    }
    // And a third start finds it finished, with nothing more to do.
    try (Engine e = new Engine(dir, 8, 100, Map.of("undo-a", countA, "undo-b", works, "undo-c", countC))) {
      JsonNode r = e.run(id);
      assertEquals("COMPENSATED", r.get("status").asText());
      assertEquals(3, r.get("compensation").get("done").asInt());
      assertEquals(1, a.get());
      assertEquals(2, b.get());
      assertEquals(1, c.get());
      assertFalse(e.openingReport().contains("resumed"), e.openingReport());
    }
  }

  @Test void anUndoWaitingToBeTriedAgainStillIsAfterARestart() throws Exception {
    AtomicInteger tries = new AtomicInteger();
    Steps.Handler twice = ctx -> { if (tries.incrementAndGet() < 2) throw new Exception("refunds are down"); return Json.obj().put("ok", true); };
    Steps.Handler plain = ctx -> Json.obj();
    String def = """
        {"name":"undo-backoff","steps":[
          {"id":"a","type":"transform","undo":{"type":"plain"}},
          {"id":"b","type":"transform","needs":["a"],"undo":{"type":"twice","retry":{"max_attempts":3,"backoff_ms":600,"multiplier":1}}},
          {"id":"c","type":"simulate","needs":["b"],"params":{"fatal":true}}]}""";
    String id;
    try (Engine e = new Engine(dir, 8, 100, Map.of("twice", twice, "plain", plain))) {
      e.saveWorkflow(Json.parse(def));
      id = start(e, "undo-backoff");
      while (!"RETRYING".equals(e.run(id).get("steps").get(1).path("undo_state").path("status").asText())) Thread.sleep(5);
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("twice", twice, "plain", plain))) {
      JsonNode r = e.run(id);
      assertEquals("COMPENSATING", r.get("status").asText());
      assertEquals("RETRYING", undo(r, "b").get("status").asText());
      assertEquals("b", r.get("compensation").get("current").asText());
      r = await(e, id, "COMPENSATED");
      assertEquals(2, undo(r, "b").get("attempts").size());
      assertEquals(1, undo(r, "b").get("failures").asInt());
      assertEquals(2, tries.get());
    }
  }

  @Test void aRunWhoseUndoingFailedIsStillSoAfterARestartAndCanBeResumed() throws Exception {
    AtomicBoolean down = new AtomicBoolean(true);
    AtomicInteger first = new AtomicInteger();
    Steps.Handler refund = ctx -> { if (down.get()) throw new Steps.Fatal("refunds are down"); return Json.obj().put("ok", true); };
    Steps.Handler counted = ctx -> { first.incrementAndGet(); return Json.obj(); };
    String def = """
        {"name":"stuck-undo","steps":[
          {"id":"a","type":"transform","undo":{"type":"counted"}},
          {"id":"b","type":"transform","needs":["a"],"undo":{"type":"refund"}},
          {"id":"c","type":"transform","needs":["b"],"undo":{"type":"counted"}},
          {"id":"d","type":"simulate","needs":["c"],"params":{"fatal":true}}]}""";
    String id;
    try (Engine e = new Engine(dir, 8, 100, Map.of("refund", refund, "counted", counted))) {
      e.saveWorkflow(Json.parse(def));
      id = start(e, "stuck-undo");
      await(e, id, "COMPENSATION_FAILED");
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("refund", refund, "counted", counted))) {
      JsonNode r = e.run(id);
      assertEquals("COMPENSATION_FAILED", r.get("status").asText());
      assertEquals("the undo of step 'b' failed: refunds are down", r.get("compensation").get("error").asText());
      assertEquals(1, first.get());
      down.set(false);
      e.retry(id);
      r = await(e, id, "COMPENSATED");
      assertEquals(2, first.get(), "the undo of 'c' had completed before the stop and is not run again; the undo of 'a' now runs");
      assertEquals(1, undo(r, "c").get("attempts").size());
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("refund", refund, "counted", counted))) {
      e.compact();
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("refund", refund, "counted", counted))) {
      JsonNode r = e.run(id);
      assertEquals("COMPENSATED", r.get("status").asText(), "the rewritten journal describes the same run");
      assertEquals(List.of("c", "b", "a"), texts(r.get("compensation").get("order")));
      assertEquals(2, first.get());
    }
  }

  @Test void aStopAtAnyPointLeavesARunThatFinishesUndoingWithEachUndoRecordedOnce() throws Exception {
    // Record one whole run, then replay every possible crash: a journal that ends after each of its events in turn.
    Steps.Handler plain = ctx -> Json.obj().put("ok", true);
    Map<String, Steps.Handler> first = Map.of("undo-a", plain, "undo-b", plain, "undo-c", plain);
    Path whole = dir.resolve("whole");
    try (Engine e = new Engine(whole, 8, 100, first)) {
      e.saveWorkflow(Json.parse(DURABLE));
      await(e, start(e, "durable-undo"), "COMPENSATED");
    }
    List<byte[]> records = new ArrayList<>();
    try (Journal j = Journal.open(whole.resolve("journal.log"), records::add)) { assertEquals(0, j.droppedBytes()); }
    List<String> types = new ArrayList<>();
    for (byte[] rec : records) types.add(Json.parse(rec).get("t").asText());
    String id = Json.parse(records.get(types.indexOf("run_started"))).get("run").asText();
    assertEquals("run_finished", types.get(types.size() - 1));
    assertTrue(types.contains("compensation_started"));

    for (int cut = types.indexOf("run_started") + 1; cut <= records.size(); cut++) {
      String at = "journal cut after event " + cut + " (" + types.get(cut - 1) + ")";
      Path crashed = dir.resolve("cut-" + cut);
      java.nio.file.Files.createDirectories(crashed);
      try (Journal j = Journal.open(crashed.resolve("journal.log"), rec -> { })) { j.rewrite(records.subList(0, cut)); }

      List<String> alreadyUndone = new ArrayList<>();
      for (int i = 0; i < cut; i++)
        if (types.get(i).equals("undo_completed")) alreadyUndone.add(Json.parse(records.get(i)).get("step").asText());
      List<String> ranNow = Collections.synchronizedList(new ArrayList<>());
      Map<String, Steps.Handler> second = Map.of(
          "undo-a", ctx -> { ranNow.add("a"); return Json.obj(); },
          "undo-b", ctx -> { ranNow.add("b"); return Json.obj(); },
          "undo-c", ctx -> { ranNow.add("c"); return Json.obj(); });
      try (Engine e = new Engine(crashed, 8, 100, second)) {
        JsonNode r = await(e, id, "COMPENSATED");
        assertEquals(List.of("c", "b", "a"), events(r, "undo_completed"), at);
        assertEquals(List.of("c", "b", "a"), texts(r.get("compensation").get("order")), at);
        assertEquals("step 'd' failed: no courier", r.get("error").asText(), at);
        List<String> expected = new ArrayList<>(List.of("c", "b", "a"));
        expected.removeAll(alreadyUndone);
        assertEquals(expected, ranNow, at + ": an undo already recorded must not run again, and the rest must each run once");
        assertEquals(1, events(r, "compensation_started").size(), at);
      }
    }
  }

  @Test void theSampleCheckoutUndoesItselfWhenNoCourierCanBeBooked() throws Exception {
    try (Engine e = new Engine(null, 16, 100, null)) {
      Demo.install(e);
      JsonNode example = e.workflow("order-checkout").get("example_input");
      String id = e.start("order-checkout", example, null).run().get("id").asText();
      long deadline = System.currentTimeMillis() + 30_000;
      JsonNode r;
      // A step of the sample fails at random now and then; either way the run must end undone or simply failed, never stuck.
      while (true) {
        r = e.run(id);
        String s = r.get("status").asText();
        if (s.equals("COMPENSATED") || s.equals("FAILED")) break;
        if (System.currentTimeMillis() > deadline) fail("the sample run stayed " + s);
        Thread.sleep(20);
      }
      if (step(r, "charge-card").get("status").asText().equals("COMPLETED")) {
        assertEquals("COMPENSATED", r.get("status").asText());
        List<String> order = texts(r.get("compensation").get("order"));
        assertEquals("reserve-stock", order.get(order.size() - 1));
        assertTrue(order.indexOf("charge-card") < order.indexOf("reserve-stock"));
        assertEquals(example.get("total").asDouble(), undo(r, "charge-card").get("output").get("refunded").asDouble());
        assertEquals(2, undo(r, "charge-card").get("attempts").size(), "the example makes the first refund fail");
      }
    }
  }
}
