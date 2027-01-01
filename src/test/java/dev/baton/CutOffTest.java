package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Undoing a step that was in the middle of running when its run ended, so that nobody knows whether it took effect. */
class CutOffTest {
  @TempDir Path dir;

  private static JsonNode await(Engine e, String id, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode r = e.run(id);
      if (r.get("status").asText().equals(status)) return r;
      if (System.currentTimeMillis() > deadline) fail("run stayed " + r.get("status").asText() + ", expected " + status + ": " + r);
      Thread.sleep(5);
    }
  }

  private static JsonNode awaitStep(Engine e, String id, String step, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode s = step(e.run(id), step);
      if (s.get("status").asText().equals(status)) return s;
      if (System.currentTimeMillis() > deadline) fail("step stayed " + s);
      Thread.sleep(5);
    }
  }

  private static JsonNode step(JsonNode run, String id) {
    for (JsonNode s : run.get("steps")) if (s.get("id").asText().equals(id)) return s;
    throw new AssertionError("no step " + id);
  }

  private static JsonNode event(JsonNode run, String type) {
    JsonNode last = null;
    for (JsonNode e : run.get("history")) if (e.get("t").asText().equals(type)) last = e;
    if (last == null) throw new AssertionError("no " + type + " in " + run.get("history"));
    return last;
  }

  private static List<String> texts(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.asText()));
    return out;
  }

  private static String start(Engine e) { return e.start("w", Json.obj(), null).run().get("id").asText(); }

  private static Steps.Handler noting(List<String> log) { return ctx -> { log.add(ctx.stepId()); return null; }; }

  /** Has its effect, says so, and is then stuck waiting for an answer. */
  private static Steps.Handler hangs(CountDownLatch entered) { return ctx -> { entered.countDown(); Thread.sleep(60_000); return null; }; }

  private static JsonNode def(String more, String charge, String undoParams) {
    return Json.parse("""
        {"name":"w"%s,"steps":[
          {"id":"reserve","type":"transform","undo":{"type":"note"}},
          {"id":"charge","type":"work","needs":["reserve"]%s,"undo":{"type":"note","params":%s}},
          {"id":"email","type":"transform","needs":["charge"],"undo":{"type":"note"}}]}""".formatted(more, charge, undoParams));
  }

  private static final String CANCELLED = "it was running when the run was cancelled, so whether it took effect is not known";

  @Test void cancellingInTheMiddleOfAStepUndoesItAndTheJournalSaysWhy() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    Map<String, Steps.Handler> types = Map.of("work", hangs(entered), "note", noting(undone));
    JsonNode before;
    String id;
    try (Engine e = new Engine(dir, 8, 100, types)) {
      e.saveWorkflow(def("", "", "{\"key\":\"{{run.id}}/charge\"}"));
      id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      assertTrue(e.run(id).get("can_undo").asBoolean());
      e.cancel(id);
      before = await(e, id, "COMPENSATED");

      assertEquals(List.of("charge", "reserve"), undone, "the step that was cut off is the newest thing the run did");
      JsonNode why = event(before, "compensation_started");
      assertEquals("CANCELLED", why.get("reason").asText());
      assertEquals(List.of("charge", "reserve"), texts(why.get("steps")));
      assertEquals(Json.obj().put("charge", CANCELLED), why.get("cut_off"));

      JsonNode charge = step(before, "charge");
      assertEquals("CANCELLED", charge.get("status").asText(), "it is not claimed to have completed");
      assertEquals(CANCELLED, charge.get("cut_off").asText());
      assertEquals("COMPLETED", charge.get("undo_state").get("status").asText());
      assertEquals(id + "/charge", charge.get("undo_state").get("resolved_params").get("key").asText());
      assertNull(step(before, "email").get("undo_state"), "a step that never started did nothing");
    }
    // It is on disk, and a restart reads it back the same and undoes nothing again.
    List<String> lines = new ArrayList<>();
    try (Journal j = Journal.open(dir.resolve("journal.log"), b -> lines.add(Json.parse(b).toString()))) { assertTrue(j.size() > 0); }
    assertEquals(1, lines.stream().filter(l -> l.contains("compensation_started") && l.contains(CANCELLED)).count());
    try (Engine e = new Engine(dir, 8, 100, types)) {
      JsonNode after = e.run(id);
      assertEquals(before.get("steps"), after.get("steps"));
      assertEquals(before.get("history"), after.get("history"));
      assertEquals(2, undone.size());
    }
  }

  @Test void theUndoWaitsForTheStepToStop() throws Exception {
    List<String> log = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    Steps.Handler stubborn = ctx -> {
      entered.countDown();
      while (true) try { release.await(); break; } catch (InterruptedException e) { /* takes no notice */ }
      log.add("charged");
      return null;
    };
    try (Engine e = new Engine(null, 8, 100, Map.of("work", stubborn, "note", noting(log)))) {
      e.saveWorkflow(def("", "", "{}"));
      String id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id);
      Thread.sleep(200);
      assertEquals("COMPENSATING", e.run(id).get("status").asText());
      assertEquals(List.of(), log, "undone now, the charge would be made after its refund");
      release.countDown();
      JsonNode r = await(e, id, "COMPENSATED");
      assertEquals(List.of("charged", "charge", "reserve"), log);
      assertEquals("CANCELLED", step(r, "charge").get("status").asText(), "what it returned after the cancel is not taken");
    }
  }

  @Test void anUndoThatNeedsTheMissingOutputIsNotRunAndThatIsSaid() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    try (Engine e = new Engine(null, 8, 100, Map.of("work", hangs(entered), "note", noting(undone)))) {
      e.saveWorkflow(def("", "", "{\"charge\":\"{{steps.charge.output.id}}\"}"));
      String id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id);
      JsonNode r = await(e, id, "COMPENSATED");
      assertEquals(List.of("reserve"), undone, "what can be undone still is");
      String why = CANCELLED + "; it is not undone, because its undo reads what the step returns, and it did not get to return it";
      assertEquals(why, event(r, "compensation_started").get("cut_off").get("charge").asText());
      assertEquals(why, step(r, "charge").get("cut_off").asText());
      assertNull(step(r, "charge").get("undo_state"));
    }
  }

  @Test void aStepStillWaitingForAPlaceIsNotUndone() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>(), ran = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    Steps.Handler work = ctx -> { ran.add(ctx.stepId()); entered.countDown(); Thread.sleep(60_000); return null; };
    try (Engine e = new Engine(null, 1, 100, Map.of("work", work, "note", noting(undone)))) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[{"id":"a","type":"work","undo":{"type":"note"}},{"id":"b","type":"work","undo":{"type":"note"}}]}"""));
      String id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id);
      JsonNode r = await(e, id, "COMPENSATED");
      assertEquals(1, ran.size(), "there is room for one at a time");
      assertEquals(ran, undone);
      assertEquals(1, event(r, "compensation_started").get("cut_off").size());
    }
  }

  @Test void anAttemptCutOffByAStopIsUndoneButOneThatFailedIsNot() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    String id, failed;
    Steps.Handler fails = ctx -> { throw new Exception("busy"); };
    String retry = ",\"retry\":{\"max_attempts\":5,\"backoff_ms\":60000}";
    try (Engine e = new Engine(dir, 8, 100, Map.of("work", hangs(entered), "note", noting(undone)))) {
      e.saveWorkflow(def("", retry, "{}"));
      id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("work", fails, "note", noting(undone)))) {
      awaitStep(e, id, "charge", "RETRYING");
      e.cancel(id);
      JsonNode r = await(e, id, "COMPENSATED");
      assertEquals(List.of("charge", "reserve"), undone);
      assertEquals("an attempt at it was interrupted when the engine stopped, so whether it took effect is not known", step(r, "charge").get("cut_off").asText());

      undone.clear();
      failed = start(e);
      awaitStep(e, failed, "charge", "RETRYING");
      e.cancel(failed);
      r = await(e, failed, "COMPENSATED");
      assertEquals(List.of("reserve"), undone, "a step that says it failed is taken at its word");
      assertFalse(event(r, "compensation_started").has("cut_off"));
    }
  }

  @Test void aRunOutOfTimeUndoesTheStepItCutOff() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    try (Engine e = new Engine(null, 8, 100, Map.of("work", hangs(new CountDownLatch(1)), "note", noting(undone)))) {
      e.saveWorkflow(def(",\"timeout_ms\":300", "", "{}"));
      JsonNode r = await(e, start(e), "COMPENSATED");
      assertEquals(List.of("charge", "reserve"), undone);
      assertEquals("FAILED", event(r, "compensation_started").get("reason").asText());
      assertEquals("it was running when the run ran out of time, so whether it took effect is not known", step(r, "charge").get("cut_off").asText());
    }
  }

  @Test void leftInPlaceItIsRecordedAndCanBeUndoneLaterAlsoAfterARestart() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(1);
    Map<String, Steps.Handler> types = Map.of("work", hangs(entered), "note", noting(undone));
    String id;
    try (Engine e = new Engine(dir, 8, 100, types)) {
      e.saveWorkflow(def("", "", "{}"));
      id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id, false);
      JsonNode r = await(e, id, "CANCELLED");
      assertEquals(CANCELLED, event(r, "run_finished").get("cut_off").get("charge").asText());
      assertTrue(r.get("can_undo").asBoolean());
      assertEquals(List.of(), undone);
    }
    try (Engine e = new Engine(dir, 8, 100, types)) {
      assertEquals(CANCELLED, step(e.run(id), "charge").get("cut_off").asText());
      e.compensate(id);
      await(e, id, "COMPENSATED");
      assertEquals(List.of("charge", "reserve"), undone);
    }
  }

  @Test void theItemsOfAMapThatWereRunningAreUndoneToo() throws Exception {
    List<String> undone = new CopyOnWriteArrayList<>();
    CountDownLatch entered = new CountDownLatch(2);
    Steps.Handler work = ctx -> {
      if (ctx.stepId().equals("each/0")) return null;
      entered.countDown();
      Thread.sleep(60_000);
      return null;
    };
    try (Engine e = new Engine(null, 8, 100, Map.of("work", work, "note", noting(undone)))) {
      e.saveWorkflow(Json.parse("""
          {"name":"w","steps":[{"id":"each","type":"map","params":{"over":[1,2,3,4,5],"max_at_once":2},"each":{"type":"work","undo":{"type":"note"}}}]}"""));
      String id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id);
      await(e, id, "COMPENSATED");
      assertEquals(List.of("each/0"), undone.subList(2, 3), "the completed one comes last");
      assertEquals(java.util.Set.of("each/0", "each/1", "each/2"), new java.util.HashSet<>(undone));
      assertEquals(3, undone.size(), "and the two that never started are left alone");
    }
  }

  @Test void aCrashAtAnyPointOfTheCancelStillEndsWithTheStepUndone() throws Exception {
    Path whole = dir.resolve("whole");
    CountDownLatch entered = new CountDownLatch(1);
    String id;
    try (Engine e = new Engine(whole, 8, 100, Map.of("work", hangs(entered), "note", ctx -> null))) {
      e.saveWorkflow(def("", "", "{}"));
      id = start(e);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.cancel(id);
      await(e, id, "COMPENSATED");
    }
    List<byte[]> records = new ArrayList<>();
    try (Journal j = Journal.open(whole.resolve("journal.log"), records::add)) { assertTrue(j.size() > 0); }
    int checked = 0;
    for (int n = 2; n <= records.size(); n++) {
      List<String> types = new ArrayList<>(), left = new ArrayList<>(List.of("charge", "reserve"));
      Path cut = dir.resolve("cut" + n);
      Files.createDirectories(cut);
      try (Journal j = Journal.open(cut.resolve("journal.log"), b -> { })) {
        for (byte[] r : records.subList(0, n)) {
          j.append(r);
          JsonNode ev = Json.parse(r);
          types.add(ev.get("t").asText());
          if (ev.get("t").asText().equals("undo_completed")) left.remove(ev.get("step").asText());
        }
      }
      List<String> undone = new CopyOnWriteArrayList<>();
      CountDownLatch again = new CountDownLatch(1);
      try (Engine e = new Engine(cut, 8, 100, Map.of("work", hangs(again), "note", noting(undone)))) {
        if (!types.contains("compensation_started")) {   // the cancel was not recorded, so the run goes on, and is cancelled now
          assertTrue(again.await(5, TimeUnit.SECONDS), "cut after " + n + " records");
          e.cancel(id);
        }
        JsonNode r = await(e, id, "COMPENSATED");
        assertEquals(left, undone, "cut after " + n + " records");
        assertTrue(step(r, "charge").has("cut_off"));
        checked++;
      }
    }
    assertTrue(checked >= 8, "checked " + checked);
  }
}
