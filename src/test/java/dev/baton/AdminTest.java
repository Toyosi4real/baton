package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What an administrator can change while the engine runs, and that each change is still there after a restart. */
class AdminTest {
  @TempDir Path dir;

  private static JsonNode await(Engine e, String id, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode r = e.run(id);
      if (r.get("status").asText().equals(status)) return r;
      if (System.currentTimeMillis() > deadline) fail("run stayed " + r.get("status").asText() + ", expected " + status + ": " + r);
      Thread.sleep(10);
    }
  }

  private static JsonNode step(JsonNode run, String id) {
    for (JsonNode s : run.get("steps")) if (s.get("id").asText().equals(id)) return s;
    throw new AssertionError("no step " + id);
  }

  private static JsonNode awaitStep(Engine e, String id, String step, String status) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      JsonNode s = step(e.run(id), step);
      if (s.get("status").asText().equals(status)) return s;
      if (System.currentTimeMillis() > deadline) fail("step " + step + " stayed " + s.get("status").asText() + ", expected " + status);
      Thread.sleep(10);
    }
  }

  private static String start(Engine e, String wf) { return e.start(wf, Json.obj(), null).run().get("id").asText(); }

  private static JsonNode workflow(JsonNode admin, String name) {
    for (JsonNode w : admin.get("workflows")) if (w.get("name").asText().equals(name)) return w;
    throw new AssertionError("no workflow " + name);
  }

  private static List<String> actions(Engine e) {
    List<String> out = new ArrayList<>();
    e.audit(100).forEach(a -> out.add(a.get("action").asText()));
    return out;
  }

  private static final String TWO_STEPS = "{\"name\":\"two\",\"steps\":[{\"id\":\"a\",\"type\":\"slow\"},{\"id\":\"b\",\"type\":\"count\",\"needs\":[\"a\"]}]}";

  // ---------------------------------------------------------------- pausing the engine

  @Test void aPausedEngineStartsNothingAndLetsRunningStepsFinish() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    AtomicInteger counted = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of(
        "slow", ctx -> { entered.countDown(); release.await(); return Json.obj().put("done", true); },
        "count", ctx -> { counted.incrementAndGet(); return null; });
    try (Engine e = new Engine(null, 8, 100, extra)) {
      e.saveWorkflow(Json.parse(TWO_STEPS));
      e.saveWorkflow(Json.parse("{\"name\":\"one\",\"steps\":[{\"id\":\"only\",\"type\":\"count\"}]}"));
      String inFlight = start(e, "two");
      assertTrue(entered.await(5, TimeUnit.SECONDS));

      assertTrue(e.pauseEngine("tester").get("paused").asBoolean());
      assertTrue(e.admin().get("engine").get("paused").asBoolean());
      assertTrue(e.stats().get("paused").asBoolean());
      assertThrows(Engine.Conflict.class, () -> e.pauseEngine("tester"));

      // The step that was running finishes and is recorded; the step after it does not start.
      release.countDown();
      awaitStep(e, inFlight, "a", "COMPLETED");
      // A run started during the pause is accepted and waits.
      String queued = start(e, "one");
      Thread.sleep(250);
      assertEquals(0, counted.get(), "nothing may start while the engine is paused");
      assertEquals("PENDING", step(e.run(inFlight), "b").get("status").asText());
      assertEquals("PENDING", step(e.run(queued), "only").get("status").asText());
      assertEquals("RUNNING", e.run(queued).get("status").asText());
      assertTrue(e.run(queued).get("engine_paused").asBoolean());

      assertFalse(e.resumeEngine("tester").get("paused").asBoolean());
      await(e, inFlight, "COMPLETED");
      await(e, queued, "COMPLETED");
      assertEquals(2, counted.get());
      assertThrows(Engine.Conflict.class, () -> e.resumeEngine("tester"));
      assertEquals(List.of("engine.resume", "engine.pause"), actions(e));
    }
  }

  @Test void aPauseSurvivesARestartAndNothingStartsUntilItIsResumed() throws Exception {
    AtomicInteger counted = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of("count", ctx -> { counted.incrementAndGet(); return null; });
    String id;
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      e.saveWorkflow(Json.parse("{\"name\":\"one\",\"steps\":[{\"id\":\"only\",\"type\":\"count\"}]}"));
      e.pauseEngine("ada");
      id = start(e, "one");
    }
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      JsonNode eng = e.admin().get("engine");
      assertTrue(eng.get("paused").asBoolean(), "the engine must still be paused after a restart");
      assertEquals("ada", eng.get("paused_by").asText());
      assertTrue(eng.get("paused_at").asLong() > 0);
      String second = start(e, "one");
      Thread.sleep(250);
      assertEquals(0, counted.get(), "a paused engine must start nothing after a restart either");
      assertEquals("PENDING", step(e.run(id), "only").get("status").asText());
      e.resumeEngine("ada");
      await(e, id, "COMPLETED");
      await(e, second, "COMPLETED");
      assertEquals(2, counted.get());
    }
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      assertFalse(e.admin().get("engine").get("paused").asBoolean(), "the resume must be remembered too");
      assertEquals(List.of("engine.resume", "engine.pause"), actions(e));
      assertEquals("ada", e.audit(10).get(0).get("by").asText());
      assertEquals("Resumed the engine", e.audit(10).get(0).get("text").asText());
    }
  }

  @Test void aStepCutOffByAStopIsNotRunAgainWhileTheEngineIsPaused() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    AtomicInteger started = new AtomicInteger();
    Map<String, Steps.Handler> hangs = Map.of("work", ctx -> { started.incrementAndGet(); entered.countDown(); Thread.sleep(60_000); return null; });
    String id;
    try (Engine e = new Engine(dir, 8, 100, hangs)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"s\",\"type\":\"work\"}]}"));
      id = start(e, "w");
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      e.pauseEngine("ada");
    }
    Map<String, Steps.Handler> works = Map.of("work", ctx -> { started.incrementAndGet(); return null; });
    try (Engine e = new Engine(dir, 8, 100, works)) {
      Thread.sleep(250);
      assertEquals(1, started.get(), "the interrupted step waits for the resume");
      assertEquals("RETRYING", step(e.run(id), "s").get("status").asText());
      e.resumeEngine("ada");
      await(e, id, "COMPLETED");
      assertEquals(2, started.get());
    }
  }

  @Test void retriesAndUndosWaitForTheResume() throws Exception {
    AtomicInteger tries = new AtomicInteger(), undone = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of(
        "flaky", ctx -> { if (tries.incrementAndGet() == 1) throw new Exception("not yet"); return null; },
        "ok", ctx -> null,
        "undo", ctx -> { undone.incrementAndGet(); return null; },
        "never", ctx -> { throw new Steps.Fatal("cannot be done"); });
    try (Engine e = new Engine(null, 8, 100, extra)) {
      e.saveWorkflow(Json.parse("{\"name\":\"r\",\"steps\":[{\"id\":\"s\",\"type\":\"flaky\",\"retry\":{\"max_attempts\":3,\"backoff_ms\":150}}]}"));
      String id = start(e, "r");
      awaitStep(e, id, "s", "RETRYING");
      e.pauseEngine("t");
      Thread.sleep(400);   // well past the time of the next attempt
      assertEquals(1, tries.get(), "a retry must not start while the engine is paused");
      assertEquals("RETRYING", step(e.run(id), "s").get("status").asText());
      e.resumeEngine("t");
      await(e, id, "COMPLETED");
      assertEquals(2, tries.get());

      // A run that fails while the engine is paused is not undone until the resume.
      CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
      e.close();
      Map<String, Steps.Handler> more = new ConcurrentHashMap<>(extra);
      more.put("gate", ctx -> { entered.countDown(); release.await(); throw new Steps.Fatal("refused"); });
      try (Engine f = new Engine(null, 8, 100, more)) {
        f.saveWorkflow(Json.parse("{\"name\":\"u\",\"steps\":[{\"id\":\"a\",\"type\":\"ok\",\"undo\":{\"type\":\"undo\"}},{\"id\":\"b\",\"type\":\"gate\",\"needs\":[\"a\"]}]}"));
        String run = start(f, "u");
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        f.pauseEngine("t");
        release.countDown();
        await(f, run, "COMPENSATING");
        Thread.sleep(250);
        assertEquals(0, undone.get(), "an undo must not start while the engine is paused");
        f.resumeEngine("t");
        await(f, run, "COMPENSATED");
        assertEquals(1, undone.get());
      }
    }
  }

  // ---------------------------------------------------------------- pausing one workflow

  @Test void aPausedWorkflowRefusesNewRunsAndStaysPausedAfterARestart() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    Map<String, Steps.Handler> extra = Map.of("slow", ctx -> { release.await(); return null; }, "count", ctx -> null);
    String inFlight;
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      e.saveWorkflow(Json.parse(TWO_STEPS));
      e.saveWorkflow(Json.parse("{\"name\":\"other\",\"steps\":[{\"id\":\"only\",\"type\":\"count\"}]}"));
      inFlight = start(e, "two");
      String keyed = e.start("two", Json.obj(), "k1").run().get("id").asText();
      e.pauseWorkflow("two", "ada");

      Engine.Conflict refused = assertThrows(Engine.Conflict.class, () -> start(e, "two"));
      assertTrue(refused.getMessage().contains("'two' is paused"), refused.getMessage());
      assertEquals(keyed, e.start("two", Json.obj(), "k1").run().get("id").asText(), "a key that was already used still returns its run");
      await(e, start(e, "other"), "COMPLETED");            // other workflows are not affected
      assertTrue(workflow(e.admin(), "two").get("paused").asBoolean());
      assertEquals("ada", workflow(e.admin(), "two").get("paused_by").asText());
      assertFalse(workflow(e.admin(), "other").get("paused").asBoolean());
      assertThrows(Engine.Conflict.class, () -> e.pauseWorkflow("two", "ada"));
      assertThrows(Engine.NotFound.class, () -> e.pauseWorkflow("nope", "ada"));

      release.countDown();
      await(e, inFlight, "COMPLETED");                      // a run that had started carries on
    }
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      assertTrue(workflow(e.admin(), "two").get("paused").asBoolean(), "the workflow must still be paused after a restart");
      assertThrows(Engine.Conflict.class, () -> start(e, "two"));
      e.resumeWorkflow("two", "ada");
      await(e, start(e, "two"), "COMPLETED");
      assertThrows(Engine.Conflict.class, () -> e.resumeWorkflow("two", "ada"));
    }
    try (Engine e = new Engine(dir, 8, 100, extra)) {
      assertFalse(workflow(e.admin(), "two").get("paused").asBoolean());
      assertEquals(List.of("workflow.resume", "workflow.pause"), actions(e));
    }
  }

  // ---------------------------------------------------------------- limits

  /** A step type that records how many of it ran at the same moment, overall and for each workflow. */
  private static final class Tracker implements Steps.Handler {
    final AtomicInteger now = new AtomicInteger(), peak = new AtomicInteger();
    final Map<String, AtomicInteger> nowBy = new ConcurrentHashMap<>(), peakBy = new ConcurrentHashMap<>();

    @Override public JsonNode run(Steps.Ctx ctx) throws Exception {
      String wf = ctx.params().path("wf").asText();
      peak.accumulateAndGet(now.incrementAndGet(), Math::max);
      int mine = nowBy.computeIfAbsent(wf, k -> new AtomicInteger()).incrementAndGet();
      peakBy.computeIfAbsent(wf, k -> new AtomicInteger()).accumulateAndGet(mine, Math::max);
      try { Thread.sleep(25); } finally { now.decrementAndGet(); nowBy.get(wf).decrementAndGet(); }
      return null;
    }

    void reset() { peak.set(0); peakBy.clear(); }
  }

  private static void saveTracked(Engine e, String name) {
    e.saveWorkflow(Json.parse("{\"name\":\"" + name + "\",\"steps\":[{\"id\":\"s\",\"type\":\"tracked\",\"params\":{\"wf\":\"" + name + "\"}}]}"));
  }

  /** Starts runs from several threads at once and waits for all of them to complete. */
  private static void flood(Engine e, int each, String... workflows) throws Exception {
    List<String> ids = java.util.Collections.synchronizedList(new ArrayList<>());
    List<Thread> starters = new ArrayList<>();
    for (String wf : workflows)
      for (int t = 0; t < 4; t++)
        starters.add(Thread.ofVirtual().start(() -> { for (int i = 0; i < each / 4; i++) ids.add(e.startUnsynced(wf, Json.obj(), null).run().get("id").asText()); }));
    for (Thread t : starters) t.join();
    for (String id : ids) await(e, id, "COMPLETED");
  }

  @Test void limitsAreHonouredUnderConcurrencyAndChangeWithoutARestart() throws Exception {
    Tracker tracked = new Tracker();
    try (Engine e = new Engine(null, 6, 1000, Map.of("tracked", tracked))) {
      saveTracked(e, "x");
      saveTracked(e, "y");

      flood(e, 40, "x", "y");
      assertEquals(6, tracked.peak.get(), "the limit the engine was started with");

      // Lower the overall limit while the engine runs.
      tracked.reset();
      assertEquals(3, e.setLimit(null, 3, "t").get("max_steps").asInt());
      flood(e, 40, "x", "y");
      assertEquals(3, tracked.peak.get());

      // A limit for one workflow, under a higher overall limit.
      tracked.reset();
      e.setLimit(null, 8, "t");
      e.setLimit("x", 2, "t");
      flood(e, 60, "x", "y");
      assertEquals(2, tracked.peakBy.get("x").get(), "workflow x may run two steps at once");
      assertTrue(tracked.peakBy.get("y").get() > 2, "workflow y is held only by the overall limit, peak " + tracked.peakBy.get("y").get());
      assertTrue(tracked.peak.get() <= 8, "peak " + tracked.peak.get());

      // Removing the workflow's limit and going back to the start-up value both take effect at once.
      tracked.reset();
      e.setLimit("x", null, "t");
      e.setLimit(null, null, "t");
      flood(e, 40, "x");
      assertEquals(6, tracked.peakBy.get("x").get());

      JsonNode limits = e.limits();
      assertEquals(6, limits.get("max_steps").asInt());
      assertFalse(limits.get("overridden").asBoolean());
      assertEquals(0, limits.get("running").asInt());
      assertTrue(limits.get("workflows").get("x").get("max_steps").isNull());
      assertThrows(IllegalArgumentException.class, () -> e.setLimit(null, 0, "t"));
      assertThrows(IllegalArgumentException.class, () -> e.setLimit("x", 10_001, "t"));
      assertThrows(Engine.NotFound.class, () -> e.setLimit("nope", 2, "t"));
    }
  }

  @Test void loweringALimitLetsRunningStepsFinishAndShowsWhatIsInUse() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger entered = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of("hold", ctx -> { entered.incrementAndGet(); release.await(); return null; });
    try (Engine e = new Engine(null, 4, 100, extra)) {
      e.saveWorkflow(Json.parse("{\"name\":\"h\",\"steps\":[{\"id\":\"s\",\"type\":\"hold\"}]}"));
      List<String> ids = new ArrayList<>();
      for (int i = 0; i < 6; i++) ids.add(start(e, "h"));
      long deadline = System.currentTimeMillis() + 5000;
      while (e.limits().get("queued").asInt() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10);
      JsonNode limits = e.limits();
      assertEquals(4, limits.get("running").asInt());
      assertEquals(2, limits.get("queued").asInt());
      assertEquals(4, limits.get("workflows").get("h").get("running").asInt());
      assertEquals(4, workflow(e.admin(), "h").get("running").asInt());
      assertEquals(6, workflow(e.admin(), "h").get("active_runs").asInt());

      e.setLimit(null, 1, "t");        // four are running; none of them is stopped
      Thread.sleep(100);
      assertEquals(4, entered.get());
      release.countDown();
      for (String id : ids) await(e, id, "COMPLETED");
      assertEquals(6, entered.get());
    }
  }

  @Test void limitsSurviveARestart() throws Exception {
    Tracker tracked = new Tracker();
    try (Engine e = new Engine(dir, 16, 1000, Map.of("tracked", tracked))) {
      saveTracked(e, "x");
      saveTracked(e, "y");
      e.setLimit(null, 5, "ada");
      e.setLimit("x", 2, "ada");
      e.setLimit("y", 3, "ada");
      e.setLimit("y", null, "ada");
    }
    try (Engine e = new Engine(dir, 16, 1000, Map.of("tracked", tracked))) {
      JsonNode limits = e.limits();
      assertEquals(5, limits.get("max_steps").asInt());
      assertEquals(16, limits.get("default_max_steps").asInt());
      assertTrue(limits.get("overridden").asBoolean());
      assertEquals(2, limits.get("workflows").get("x").get("max_steps").asInt());
      assertTrue(limits.get("workflows").get("y").get("max_steps").isNull());
      flood(e, 60, "x", "y");
      assertEquals(2, tracked.peakBy.get("x").get(), "the workflow's limit must hold after a restart");
      assertEquals(5, tracked.peak.get(), "the overall limit must hold after a restart");
      assertEquals(4, actions(e).size());
      assertEquals("Removed the limit on steps of 'y' running at once", e.audit(1).get(0).get("text").asText());
    }
  }

  // ---------------------------------------------------------------- compaction keeps what was set

  @Test void settingsAndTheAuditTrailSurviveCompactionAndARestart() throws Exception {
    Map<String, Steps.Handler> extra = Map.of("tracked", new Tracker());
    try (Engine e = new Engine(dir, 16, 1000, extra)) {
      saveTracked(e, "x");
      saveTracked(e, "y");
      e.setLimit(null, 7, "ada");
      e.setLimit("x", 2, "ada");
      e.pauseWorkflow("y", "grace");
      e.pauseEngine("grace");
      e.compact();
      e.setLimit("y", 4, "ada");       // written after the rewrite
    }
    try (Engine e = new Engine(dir, 16, 1000, extra)) {
      JsonNode a = e.admin();
      assertTrue(a.get("engine").get("paused").asBoolean());
      assertEquals("grace", a.get("engine").get("paused_by").asText());
      assertEquals(7, a.get("limits").get("max_steps").asInt());
      assertEquals(2, workflow(a, "x").get("max_steps").asInt());
      assertEquals(4, workflow(a, "y").get("max_steps").asInt());
      assertTrue(workflow(a, "y").get("paused").asBoolean());
      assertEquals(List.of("limits.set", "engine.pause", "workflow.pause", "limits.set", "limits.set"), actions(e));
      assertEquals("grace", e.audit(100).get(1).get("by").asText());
      e.compact();
      e.compact();
    }
    try (Engine e = new Engine(dir, 16, 1000, extra)) {
      assertEquals(5, actions(e).size(), "compacting twice must not lose or repeat an entry");
      assertTrue(e.admin().get("engine").get("paused").asBoolean());
      assertEquals(4, workflow(e.admin(), "y").get("max_steps").asInt());
      e.resumeEngine("ada");
      e.resumeWorkflow("y", "ada");
      e.compact();
    }
    try (Engine e = new Engine(dir, 16, 1000, extra)) {
      assertFalse(e.admin().get("engine").get("paused").asBoolean());
      assertFalse(workflow(e.admin(), "y").get("paused").asBoolean());
      assertEquals(7, e.admin().get("audit").size());
    }
  }

  // ---------------------------------------------------------------- journal and storage

  private static final String ECHO = "{\"name\":\"w\",\"steps\":[{\"id\":\"s\",\"type\":\"transform\",\"params\":{\"output\":\"{{input.i}}\"}}]}";
  private static final String HELD = "{\"name\":\"held\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}";

  @Test void finishedRunsOlderThanAMomentAreCountedThenDeletedAndStayDeleted() throws Exception {
    String waiting, kept = null;
    long mark;
    try (Engine e = new Engine(dir, 8, 1000, null)) {
      e.saveWorkflow(Json.parse(ECHO));
      e.saveWorkflow(Json.parse(HELD));
      waiting = start(e, "held");
      for (int i = 0; i < 5; i++) await(e, e.start("w", Json.obj().put("i", i), "old-" + i).run().get("id").asText(), "COMPLETED");
      Thread.sleep(30);
      mark = System.currentTimeMillis();
      Thread.sleep(30);
      for (int i = 0; i < 3; i++) { kept = start(e, "w"); await(e, kept, "COMPLETED"); }

      assertEquals(8, e.purgePreview(0).get("count").asInt(), "every finished run, and not the one in progress");
      assertEquals(0, e.purgePreview(1).get("count").asInt(), "nothing here is a day old");
      assertEquals(9, e.listRuns(null, null, null, 500).get("total").asInt(), "a preview deletes nothing");
      assertEquals(0, e.purge(1, "ada").get("deleted").asInt());
      assertTrue(actions(e).isEmpty(), "deleting nothing is not an action");
      assertThrows(IllegalArgumentException.class, () -> e.purgePreview(-1));

      JsonNode done = e.purgeBefore(mark, 0, "ada", false);     // the journal is left as it is, so the restart has to replay the deletion
      assertEquals(5, done.get("deleted").asInt());
      assertEquals(3, done.get("finished").asInt());
      assertEquals(4, e.listRuns(null, null, null, 500).get("total").asInt());
      assertTrue(e.start("w", Json.obj(), "old-0").created(), "the key of a deleted run is free again");
      await(e, e.start("w", Json.obj(), "old-0").run().get("id").asText(), "COMPLETED");
    }
    long before;
    try (Engine e = new Engine(dir, 8, 1000, null)) {
      JsonNode list = e.listRuns(null, null, null, 500);
      assertEquals(5, list.get("total").asInt(), "deleted runs must not come back after a restart");
      assertEquals(4, list.get("counts").get("COMPLETED").asInt());
      assertEquals("RUNNING", e.run(waiting).get("status").asText());
      assertEquals("COMPLETED", e.run(kept).get("status").asText());
      assertEquals(List.of("runs.purge"), actions(e));
      assertEquals("Deleted 5 finished runs", e.audit(1).get(0).get("text").asText());

      e.sync();
      before = java.nio.file.Files.size(dir.resolve("journal.log"));
      assertEquals(4, e.purge(0, "grace").get("deleted").asInt());   // this one rewrites the journal
      assertTrue(java.nio.file.Files.size(dir.resolve("journal.log")) < before, "the journal should shrink");
    }
    try (Engine e = new Engine(dir, 8, 1000, null)) {
      assertEquals(1, e.listRuns(null, null, null, 500).get("total").asInt());
      assertEquals("RUNNING", e.run(waiting).get("status").asText());
      assertEquals(List.of("runs.purge", "runs.purge"), actions(e));
      assertEquals("grace", e.audit(1).get(0).get("by").asText());
      e.signal(waiting, "go", null);
      await(e, waiting, "COMPLETED");
    }
  }

  @Test void deletingAfterAPreviewRemovesWhatWasCountedAndNotWhatFinishedSince() throws Exception {
    try (Engine e = new Engine(null, 8, 1000, null)) {
      e.saveWorkflow(Json.parse(ECHO));
      for (int i = 0; i < 4; i++) await(e, start(e, "w"), "COMPLETED");
      JsonNode preview = e.purgePreview(0);
      assertEquals(4, preview.get("count").asInt());
      Thread.sleep(5);
      String later = start(e, "w");
      await(e, later, "COMPLETED");
      assertThrows(IllegalArgumentException.class, () -> e.purge(0, System.currentTimeMillis() + 60_000, "ada"));
      assertEquals(4, e.purge(0, preview.get("before").asLong(), "ada").get("deleted").asInt());
      assertEquals("COMPLETED", e.run(later).get("status").asText());
      assertEquals(1, e.listRuns(null, null, null, 500).get("total").asInt());
    }
  }

  @Test void aPauseAlsoHoldsTheStepsThatAreWaitingForAPlace() throws Exception {
    AtomicInteger begun = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1);
    try (Engine e = new Engine(null, 2, 100, Map.of("work", ctx -> { begun.incrementAndGet(); go.await(); return null; }))) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"work\"}]}"));
      for (int i = 0; i < 10; i++) e.start("w", Json.obj(), null);
      while (begun.get() < 2 || e.limits().get("queued").asInt() < 8) Thread.sleep(5);
      e.pauseEngine("ada");
      go.countDown();   // the two that were running finish, which makes room for others
      while (e.stats().get("totals").get("completed").asInt() < 2) Thread.sleep(5);
      Thread.sleep(150);
      assertEquals(2, begun.get(), "a step began while the engine was paused");
      e.resumeEngine("ada");
      long until = System.currentTimeMillis() + 5000;
      while (e.stats().get("totals").get("completed").asInt() < 10) { if (System.currentTimeMillis() > until) fail("the steps held by the pause did not go on"); Thread.sleep(5); }
      assertEquals(10, begun.get());
      assertEquals(0, e.limits().get("queued").asInt());
      assertEquals(0, e.limits().get("running").asInt());
    }
  }

  @Test void aDeletedWorkflowTakesNoNewRunsAndItsOldOnesCanStillBeReadAndRetriedAlsoAfterCompactionAndARestart() throws Exception {
    String def = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"},{\"id\":\"b\",\"type\":\"simulate\",\"needs\":[\"a\"],\"params\":{\"fail_first\":1}}]}";
    String id;
    try (Engine e = new Engine(dir, 4, 100, null)) {
      e.saveWorkflow(Json.parse(def));
      e.saveWorkflow(Json.parse("{\"name\":\"held\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}"));
      id = e.start("w", Json.obj(), "k1").run().get("id").asText();
      while (!e.run(id).get("status").asText().equals("FAILED")) Thread.sleep(5);
      String held = e.start("held", Json.obj(), null).run().get("id").asText();
      assertTrue(assertThrows(Engine.Conflict.class, () -> e.deleteWorkflow("held", "ada")).getMessage().startsWith("the workflow 'held' has 1 run in progress, so it was not deleted; cancel it or let it finish first"));
      e.cancel(held);
      e.pauseWorkflow("w", "ada");
      e.setLimit("w", 2, "ada");
      assertEquals(1, e.deleteWorkflow("w", "ada").get("runs_kept").asInt());
      assertThrows(Engine.NotFound.class, () -> e.start("w", Json.obj(), null));
      assertThrows(Engine.NotFound.class, () -> e.workflow("w"));
      assertThrows(Engine.NotFound.class, () -> e.deleteWorkflow("w", "ada"));
      assertEquals("workflow.delete", actions(e).get(0));
    }
    for (boolean compact : new boolean[] {false, true, false}) {
      try (Engine e = new Engine(dir, 4, 100, null)) {
        assertFalse(e.hasWorkflow("w"));
        assertEquals("FAILED", e.run(id).get("status").asText());
        assertTrue(e.run(id).get("workflow_deleted").asBoolean());
        if (compact) e.compact();
      }
    }
    try (Engine e = new Engine(dir, 4, 100, null)) {
      e.retry(id);
      while (!e.run(id).get("status").asText().equals("COMPLETED")) Thread.sleep(5);
      // Saved again it carries on numbering, so version 1 is still what the old run was on; the pause and the limit went with the deletion.
      assertEquals(2, e.saveWorkflow(Json.parse(def)).get("version").asInt());
      assertFalse(e.run(id).has("workflow_deleted"));
      assertTrue(e.limits().get("workflows").get("w").get("max_steps").isNull());
      assertEquals(id, e.start("w", Json.obj(), "k1").run().get("id").asText());
      e.deleteWorkflow("w", "ada");
      e.purge(0, "ada");   // also rewrites the journal
      assertFalse(Files.readString(dir.resolve("journal.log"), java.nio.charset.StandardCharsets.ISO_8859_1).contains("fail_first"), "the definition outlived the last run that needed it");
    }
    try (Engine e = new Engine(dir, 4, 100, null)) {
      assertFalse(e.hasWorkflow("w"));
      assertEquals(1, e.saveWorkflow(Json.parse(def)).get("version").asInt());
    }
  }

  @Test void runsAreDeletedEvenWhenTheJournalCannotBeRewrittenWithoutThem() throws Exception {
    Files.createDirectories(dir.resolve("journal.log.tmp").resolve("in the way"));
    try (Engine e = new Engine(dir, 4, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}"));
      String id = e.start("w", Json.obj(), null).run().get("id").asText();
      while (!e.run(id).get("status").asText().equals("COMPLETED")) Thread.sleep(5);
      assertEquals(1, e.purge(0, "ada").get("deleted").asInt());
    }
    try (Engine e = new Engine(dir, 4, 100, null)) { assertEquals(0, e.listRuns(null, null, null, 10).get("total").asInt()); }
  }

  @Test void compactingOnRequestShrinksTheJournalAndIsRecorded() throws Exception {
    try (Engine e = new Engine(dir, 8, 3, null)) {
      e.saveWorkflow(Json.parse(ECHO));
      for (int i = 0; i < 30; i++) await(e, start(e, "w"), "COMPLETED");
      e.sync();
      JsonNode st = e.admin().get("storage");
      assertTrue(st.get("on_disk").asBoolean());
      assertTrue(st.get("path").asText().endsWith("journal.log"));
      assertEquals(java.nio.file.Files.size(dir.resolve("journal.log")), st.get("journal_bytes").asLong());
      assertEquals(3, st.get("finished_runs").asInt());
      assertTrue(st.get("forgotten_events").asInt() > 0);
      assertTrue(st.get("oldest_ts").asLong() > 0 && st.get("oldest_ts").asLong() <= System.currentTimeMillis());

      JsonNode done = e.compactNow("ada");
      assertTrue(done.get("after_bytes").asLong() < done.get("before_bytes").asLong() / 3, done.toString());
      assertEquals(0, e.admin().get("storage").get("forgotten_events").asInt());
      assertEquals(1 + 3 * 4 + 1 + 1, e.admin().get("storage").get("events").asInt(), "the workflow, three runs of four events, the settings and this action");
      assertTrue(e.audit(1).get(0).get("text").asText().startsWith("Compacted the journal: "));
    }
    try (Engine e = new Engine(dir, 8, 3, null)) {
      assertEquals(List.of("journal.compact"), actions(e));
      assertEquals(3, e.listRuns(null, null, null, 500).get("total").asInt());
    }
    try (Engine e = new Engine(null, 8, 3, null)) {
      Engine.Conflict c = assertThrows(Engine.Conflict.class, () -> e.compactNow("ada"));
      assertTrue(c.getMessage().contains("in memory"));
      assertFalse(e.admin().get("storage").get("on_disk").asBoolean());
    }
  }

  // ---------------------------------------------------------------- many runs at once

  @Test void allFailedRunsOfAWorkflowAreRetriedTogether() throws Exception {
    java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean(true);
    AtomicInteger firstRan = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of(
        "first", ctx -> { firstRan.incrementAndGet(); return null; },
        "shaky", ctx -> { if (down.get()) throw new Steps.Fatal("the service is down"); return null; });
    String def = "{\"name\":\"%s\",\"steps\":[{\"id\":\"a\",\"type\":\"first\"},{\"id\":\"b\",\"type\":\"shaky\",\"needs\":[\"a\"]}]}";
    List<String> mine = new ArrayList<>();
    String other;
    try (Engine e = new Engine(dir, 8, 1000, extra)) {
      e.saveWorkflow(Json.parse(def.formatted("pay")));
      e.saveWorkflow(Json.parse(def.formatted("ship")));
      for (int i = 0; i < 4; i++) mine.add(start(e, "pay"));
      other = start(e, "ship");
      for (String id : mine) await(e, id, "FAILED");
      await(e, other, "FAILED");

      assertEquals(4, e.bulkPreview("retry_failed", "pay").get("count").asInt());
      assertEquals(0, e.bulkPreview("cancel_waiting", "pay").get("count").asInt());
      assertEquals("FAILED", e.run(mine.get(0)).get("status").asText(), "a preview retries nothing");
      assertThrows(Engine.NotFound.class, () -> e.bulkPreview("retry_failed", "nope"));
      assertThrows(IllegalArgumentException.class, () -> e.bulkPreview("delete_everything", "pay"));
      assertThrows(IllegalArgumentException.class, () -> e.bulk(null, "pay", "ada"));

      down.set(false);
      assertEquals(4, e.bulk("retry_failed", "pay", "ada").get("affected").asInt());
      for (String id : mine) await(e, id, "COMPLETED");
      assertEquals(5, firstRan.get(), "steps that had completed are not run again");
      assertEquals("FAILED", e.run(other).get("status").asText(), "another workflow's runs are left alone");
      assertEquals(0, e.bulk("retry_failed", "pay", "ada").get("affected").asInt());
      assertEquals(List.of("runs.retry_failed"), actions(e));
    }
    try (Engine e = new Engine(dir, 8, 1000, extra)) {
      for (String id : mine) assertEquals("COMPLETED", e.run(id).get("status").asText());
      assertEquals("Retried 4 failed runs of 'pay'", e.audit(1).get(0).get("text").asText());
      assertEquals("ada", e.audit(1).get(0).get("by").asText());
    }
  }

  @Test void allWaitingRunsOfAWorkflowAreCancelledTogether() throws Exception {
    AtomicInteger undone = new AtomicInteger();
    Map<String, Steps.Handler> extra = Map.of("ok", ctx -> null, "undo", ctx -> { undone.incrementAndGet(); return null; });
    try (Engine e = new Engine(dir, 8, 1000, extra)) {
      e.saveWorkflow(Json.parse("{\"name\":\"approve\",\"steps\":[{\"id\":\"reserve\",\"type\":\"ok\",\"undo\":{\"type\":\"undo\"}},"
          + "{\"id\":\"ask\",\"type\":\"wait\",\"needs\":[\"reserve\"],\"params\":{\"signal\":\"go\"}}]}"));
      e.saveWorkflow(Json.parse(HELD));
      e.saveWorkflow(Json.parse("{\"name\":\"nap\",\"steps\":[{\"id\":\"z\",\"type\":\"sleep\",\"params\":{\"duration_ms\":60000}}]}"));
      List<String> mine = new ArrayList<>();
      for (int i = 0; i < 3; i++) mine.add(start(e, "approve"));
      String other = start(e, "held"), sleeping = start(e, "nap");
      for (String id : mine) awaitStep(e, id, "ask", "WAITING");

      assertEquals(3, e.bulkPreview("cancel_waiting", "approve").get("count").asInt());
      assertEquals(0, e.bulkPreview("cancel_waiting", "nap").get("count").asInt(), "a run that is sleeping is not waiting on anyone");
      assertEquals(3, e.bulk("cancel_waiting", "approve", "grace").get("affected").asInt());
      for (String id : mine) await(e, id, "COMPENSATED");        // cancelled, and what each had done was undone
      assertEquals(3, undone.get());
      assertEquals("RUNNING", e.run(other).get("status").asText());
      assertEquals("RUNNING", e.run(sleeping).get("status").asText());
      assertEquals(1, e.bulk("cancel_waiting", "held", "grace").get("affected").asInt());
      assertEquals("CANCELLED", e.run(other).get("status").asText());
      assertEquals("Cancelled 1 waiting run of 'held'", e.audit(1).get(0).get("text").asText());
    }
    try (Engine e = new Engine(dir, 8, 1000, extra)) {
      assertEquals(List.of("runs.cancel_waiting", "runs.cancel_waiting"), actions(e));
      assertEquals(0, e.bulkPreview("cancel_waiting", "approve").get("count").asInt());
    }
  }

  // ---------------------------------------------------------------- access keys

  @Test void aKeyCannotTakeANameTheAuditTrailGivesToOthers() throws Exception {
    try (Engine e = new Engine(null, 8, 100, null)) {
      for (String name : new String[] {"the start-up key", "The Start-Up Key", " no key ", "unknown"}) {
        String why = assertThrows(IllegalArgumentException.class, () -> e.createKey(name, "ada")).getMessage();
        assertTrue(why.contains("a key cannot be called '" + name.strip() + "'"), why);
      }
      assertFalse(e.hasKeys());
      assertEquals(0, e.audit(10).size());
      e.createKey("the start-up key for staging", "ada");
      assertTrue(e.hasKeys());
    }
  }

  @Test void anAccessKeyIsShownOnceKeptOnlyAsAHashAndSurvivesARestart() throws Exception {
    String first, second, secondId;
    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertFalse(e.hasKeys());
      assertEquals(null, e.keyName("anything"));
      JsonNode made = e.createKey("  deploy pipeline ", "ada");
      first = made.get("key").asText();
      assertTrue(first.matches("baton_[A-Za-z0-9_-]{43}"), first);
      assertEquals("deploy pipeline", made.get("name").asText());
      assertEquals(first.substring(0, 11), made.get("prefix").asText());
      JsonNode other = e.createKey("grafana", "ada");
      second = other.get("key").asText();
      secondId = other.get("id").asText();
      assertFalse(first.equals(second));

      assertTrue(e.hasKeys());
      assertEquals("deploy pipeline", e.keyName(first));
      assertEquals("grafana", e.keyName(second));
      assertEquals(null, e.keyName(first.substring(0, first.length() - 1) + (first.endsWith("A") ? "B" : "A")));
      assertEquals(null, e.keyName(""));
      assertEquals(null, e.keyName(null));

      // Nothing the engine says afterwards contains a key or its hash.
      String listed = e.keys().toString() + e.admin().toString() + e.audit(100).toString();
      assertFalse(listed.contains(first) || listed.contains(second));
      assertFalse(listed.contains("hash"));
      assertEquals(2, e.keys().size());
      assertEquals("ada", e.keys().get(0).get("created_by").asText());

      assertThrows(Engine.Conflict.class, () -> e.createKey("grafana", "ada"));
      assertThrows(IllegalArgumentException.class, () -> e.createKey("  ", "ada"));
      assertThrows(IllegalArgumentException.class, () -> e.createKey("x".repeat(61), "ada"));
      assertThrows(Engine.NotFound.class, () -> e.revokeKey("key_nope", "ada"));
    }
    // The journal holds the hashes and not the keys.
    String journal = new String(java.nio.file.Files.readAllBytes(dir.resolve("journal.log")), java.nio.charset.StandardCharsets.ISO_8859_1);
    assertFalse(journal.contains(first) || journal.contains(second), "a key must never be written to disk");
    assertFalse(journal.contains(first.substring(6)), "nor any part that would give it away");
    assertTrue(journal.contains("\"hash\":\""));

    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertTrue(e.hasKeys(), "keys must survive a restart");
      assertEquals("deploy pipeline", e.keyName(first));
      assertEquals("grafana", e.keyName(second));
      assertEquals(1, e.revokeKey(secondId, "grace").get("keys_left").asInt());
      assertEquals(null, e.keyName(second), "a revoked key stops working at once");
      assertEquals("deploy pipeline", e.keyName(first));
      e.compact();
    }
    journal = new String(java.nio.file.Files.readAllBytes(dir.resolve("journal.log")), java.nio.charset.StandardCharsets.ISO_8859_1);
    assertEquals(1, journal.split("\"hash\":\"", -1).length - 1, "after a rewrite only the key that still works has its hash on disk");
    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertEquals("deploy pipeline", e.keyName(first), "keys must survive compaction and a restart");
      assertEquals(null, e.keyName(second), "a revoked key must stay revoked");
      assertEquals(1, e.keys().size());
      assertEquals(List.of("key.revoke", "key.create", "key.create"), actions(e));
      assertEquals("Revoked the access key 'grafana'", e.audit(1).get(0).get("text").asText());
      assertEquals("grace", e.audit(1).get(0).get("by").asText());
      e.revokeKey(e.keys().get(0).get("id").asText(), "grace");
      assertFalse(e.hasKeys());
    }
    try (Engine e = new Engine(dir, 8, 100, null)) {
      assertFalse(e.hasKeys());
      assertEquals(null, e.keyName(first));
    }
  }

  // ---------------------------------------------------------------- status

  @Test void theStatusSaysWhatIsRunningAndWhatTheLastStartFound() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    Map<String, Steps.Handler> hangs = Map.of("work", ctx -> { entered.countDown(); Thread.sleep(60_000); return null; });
    try (Engine e = new Engine(dir, 8, 100, hangs)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"s\",\"type\":\"work\"}]}"));
      start(e, "w");
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      JsonNode st = e.admin().get("status");
      assertEquals(Runtime.version().toString(), st.get("java_version").asText());
      assertEquals(1, st.get("step_threads").asInt());
      assertEquals(8, st.get("step_threads_max").asInt());
      assertTrue(st.get("jvm_threads").asInt() > 0 && st.get("processors").asInt() > 0 && st.get("heap_max_bytes").asLong() > 0);
      assertTrue(st.get("uptime_ms").asLong() >= 0 && st.get("started_at").asLong() <= System.currentTimeMillis());
      assertEquals(ProcessHandle.current().pid(), st.get("pid").asLong());
      JsonNode rec = e.admin().get("recovery");
      assertEquals(0, rec.get("runs").asInt());
      assertEquals(0, rec.get("resumed_runs").asInt());
      e.pauseEngine("ada");
    }
    try (Engine e = new Engine(dir, 8, 100, Map.of("work", ctx -> null))) {
      JsonNode rec = e.admin().get("recovery");
      assertEquals(1, rec.get("workflows").asInt());
      assertEquals(1, rec.get("runs").asInt());
      assertEquals(1, rec.get("resumed_runs").asInt());
      assertEquals(1, rec.get("restarted_steps").asInt());
      assertEquals(0, rec.get("dropped_bytes").asInt());
      assertTrue(rec.get("paused").asBoolean());
    }
  }
}
