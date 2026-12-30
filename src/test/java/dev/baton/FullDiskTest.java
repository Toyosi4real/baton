package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the engine does while its journal cannot be written, and once it can be again. */
class FullDiskTest {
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

  private static final String WORK = """
      {"name":"work","steps":[
        {"id":"charge","type":"charge"},
        {"id":"nap","type":"sleep","needs":["charge"],"params":{"duration_ms":30}},
        {"id":"receipt","type":"transform","needs":["nap"],"params":{"output":"{{steps.charge.output.id}}"}}]}""";

  @Test void aStepThatFinishedWhileTheDiskWasFullIsRecordedOnceThereIsRoomAndNotDoneAgain() throws Exception {
    AtomicInteger charged = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1);
    Steps.Handler charge = ctx -> { go.await(); return Json.obj().put("id", "ch_" + charged.incrementAndGet()); };
    RandomAccessFile[] replaced = new RandomAccessFile[1];
    String id, napping;
    try (Engine e = new Engine(dir, 8, 100, Map.of("charge", charge))) {
      e.saveWorkflow(Json.parse(WORK));
      e.saveWorkflow(Json.parse("{\"name\":\"nap\",\"steps\":[{\"id\":\"nap\",\"type\":\"sleep\",\"params\":{\"duration_ms\":100}}]}"));
      FullDisk disk = FullDisk.under(e.journal(), dir.resolve("journal.log"), replaced);
      id = e.start("work", Json.obj(), null).run().get("id").asText();
      napping = e.start("nap", Json.obj(), null).run().get("id").asText();

      disk.full = true;
      go.countDown();
      // The charge is made, and there is nowhere to write that down. The sleep ends, and that cannot be written either.
      long until = System.currentTimeMillis() + 5000;
      while (charged.get() == 0 || !e.stats().get("storage").has("journal_error")) {
        if (System.currentTimeMillis() > until) fail("the failed write was never reported: " + e.stats().get("storage"));
        Thread.sleep(10);
      }
      Thread.sleep(300);
      assertTrue(e.stats().get("storage").get("journal_error").asText().contains("No space left"));
      assertEquals("RUNNING", e.run(id).get("steps").get(0).get("status").asText());
      assertEquals("RUNNING", e.run(napping).get("status").asText());
      // A change asked for meanwhile is refused, not made in memory alone.
      assertThrows(UncheckedIOException.class, () -> e.start("nap", Json.obj(), null));
      assertEquals(2, e.listRuns(null, null, null, 10).get("total").asInt());

      disk.full = false;
      JsonNode r = await(e, id, "COMPLETED");
      await(e, napping, "COMPLETED");
      assertEquals("ch_1", r.get("steps").get(2).get("output").asText());
      assertEquals(1, r.get("steps").get(0).get("attempts").size());
      assertEquals(1, charged.get(), "the charge was made again");
      assertFalse(e.stats().get("storage").has("journal_error"));
    } finally {
      if (replaced[0] != null) replaced[0].close();
    }
    // What was written around the failure reads back whole.
    try (Engine e = new Engine(dir, 8, 100, Map.of("charge", charge))) {
      assertFalse(e.openingReport().contains("dropped") || e.openingReport().contains("damaged"), e.openingReport());
      assertEquals("COMPLETED", e.run(id).get("status").asText());
      assertEquals("COMPLETED", e.run(napping).get("status").asText());
      assertEquals(1, charged.get());
    }
  }

  @Test void aCancelThatCouldNotBeRecordedLeavesTheStepRunning() throws Exception {
    AtomicInteger charged = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1);
    Steps.Handler charge = ctx -> { go.await(); return Json.obj().put("id", "ch_" + charged.incrementAndGet()); };
    RandomAccessFile[] replaced = new RandomAccessFile[1];
    try (Engine e = new Engine(dir, 8, 100, Map.of("charge", charge))) {
      e.saveWorkflow(Json.parse(WORK));
      FullDisk disk = FullDisk.under(e.journal(), dir.resolve("journal.log"), replaced);
      String id = e.start("work", Json.obj(), null).run().get("id").asText();
      disk.full = true;
      assertThrows(Engine.JournalDown.class, () -> e.cancel(id));
      disk.full = false;
      go.countDown();
      JsonNode r = await(e, id, "COMPLETED");
      assertEquals(1, r.get("steps").get(0).get("attempts").size());
      assertEquals(1, charged.get());
    } finally {
      if (replaced[0] != null) replaced[0].close();
    }
  }

  @Test void whatWasRecordedBeforeTheDiskFilledIsAcceptedAndTheRestFollowsWhenThereIsRoom() throws Exception {
    RandomAccessFile[] replaced = new RandomAccessFile[1];
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"gate\",\"steps\":[{\"id\":\"ok\",\"type\":\"wait\",\"params\":{\"signal\":\"approve\"}}]}"));
      FullDisk disk = FullDisk.under(e.journal(), dir.resolve("journal.log"), replaced);
      // The start is recorded and the step's own first record is not. Refused, the caller would start the run again.
      disk.fullAfter = 1;
      String id = e.start("gate", Json.obj(), null).run().get("id").asText();
      assertEquals("PENDING", e.run(id).get("steps").get(0).get("status").asText());
      disk.full = false;
      long until = System.currentTimeMillis() + 5000;
      while (!e.run(id).get("steps").get(0).get("status").asText().equals("WAITING")) {
        if (System.currentTimeMillis() > until) fail("the run was not picked up: " + e.run(id));
        Thread.sleep(10);
      }
      // The signal is recorded and its delivery is not.
      disk.fullAfter = 1;
      e.signal(id, "approve", Json.obj().put("approved", true));
      assertEquals("RUNNING", e.run(id).get("status").asText());
      disk.full = false;
      assertTrue(await(e, id, "COMPLETED").get("steps").get(0).get("output").get("approved").asBoolean());
    } finally {
      if (replaced[0] != null) replaced[0].close();
    }
  }

  @Test void anIdleEngineNoticesThatThereIsRoomAgain() throws Exception {
    RandomAccessFile[] replaced = new RandomAccessFile[1];
    try (Engine e = new Engine(dir, 8, 100, null)) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}"));
      FullDisk disk = FullDisk.under(e.journal(), dir.resolve("journal.log"), replaced);
      disk.full = true;
      assertThrows(Engine.JournalDown.class, () -> e.start("w", Json.obj(), null));
      disk.full = false;
      long size = dir.resolve("journal.log").toFile().length(), until = System.currentTimeMillis() + 5000;
      while (e.stats().get("storage").has("journal_error")) {
        if (System.currentTimeMillis() > until) fail("still said to be failing");
        Thread.sleep(10);
      }
      assertEquals(size, dir.resolve("journal.log").toFile().length(), "the test for room was left in the file");
    } finally {
      if (replaced[0] != null) replaced[0].close();
    }
  }

  @Test void theApiSaysTheJournalCannotBeWrittenAndTheMetricsShowIt() throws Exception {
    RandomAccessFile[] replaced = new RandomAccessFile[1];
    HttpClient http = HttpClient.newHttpClient();
    try (Engine e = new Engine(dir, 8, 100, null); Api api = new Api(e, "127.0.0.1", 0, null, false, "test")) {
      e.saveWorkflow(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}"));
      FullDisk disk = FullDisk.under(e.journal(), dir.resolve("journal.log"), replaced);
      disk.full = true;
      String base = "http://127.0.0.1:" + api.port();
      HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/workflows/w/runs")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(503, r.statusCode());
      assertTrue(r.body().contains("cannot write its journal (No space left on device), so this was not recorded"), r.body());
      HttpResponse<String> health = http.send(HttpRequest.newBuilder(URI.create(base + "/api/health")).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(503, health.statusCode());
      assertEquals("{\"status\":\"failing\",\"error\":\"the journal cannot be written\"}", health.body());
      String metrics = http.send(HttpRequest.newBuilder(URI.create(base + "/api/metrics")).build(), HttpResponse.BodyHandlers.ofString()).body();
      assertTrue(metrics.contains("\nbaton_journal_failing 1\n"), metrics);
      disk.full = false;
      r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/workflows/w/runs")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(201, r.statusCode());
      assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(base + "/api/health")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
      metrics = http.send(HttpRequest.newBuilder(URI.create(base + "/api/metrics")).build(), HttpResponse.BodyHandlers.ofString()).body();
      assertTrue(metrics.contains("\nbaton_journal_failing 0\n"), metrics);
    } finally {
      if (replaced[0] != null) replaced[0].close();
    }
  }
}
