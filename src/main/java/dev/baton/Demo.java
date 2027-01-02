package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** Sample workflows, and a stream of sample runs so the console has something to show. */
final class Demo {
  private Demo() {}

  static final List<String> WORKFLOWS = List.of("order-fulfilment", "order-checkout", "document-ingest", "trial-reminder", "uptime-probe");

  private static final int DEFAULT_PORT = 7800;

  static void install(Engine engine) throws IOException { install(engine, DEFAULT_PORT); }

  /**
   * @param port the port this server listens on. The uptime-probe sample calls the server itself, and the
   *             example input the console offers for it would otherwise call whatever is on the default port
   */
  static void install(Engine engine, int port) throws IOException {
    for (String name : WORKFLOWS) {
      try (InputStream in = Demo.class.getResourceAsStream("/demo/" + name + ".json")) {
        if (in == null) throw new IOException("missing sample workflow " + name);
        JsonNode def = Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("127.0.0.1:" + DEFAULT_PORT + "/", "127.0.0.1:" + port + "/"));
        if (!engine.hasWorkflow(name)) { engine.saveWorkflow(def); continue; }
        // Installed on an earlier start, on another port: its example is brought up to date. Nothing else is touched,
        // so a sample someone has edited stays as they left it.
        JsonNode had = engine.workflow(name).get("definition");
        JsonNode url = had.path("example_input").path("url"), now = def.path("example_input").path("url");
        if (name.equals("uptime-probe") && url.isTextual() && url.textValue().matches("http://127\\.0\\.0\\.1:\\d+/api/meta") && !url.equals(now)) {
          ((ObjectNode) had.get("example_input")).set("url", now);
          engine.saveWorkflow(had);
        }
      }
    }
  }

  private static final String[] WAREHOUSES = {"Rotterdam", "Leeds", "Lyon", "Gdansk"};
  private static final String[] DOCS = {"q3-board-pack.pdf", "supplier-contract-0412.pdf", "onboarding-handbook.docx", "incident-review-118.md",
      "pricing-2027.xlsx", "security-policy.pdf", "release-notes-9.2.md", "customer-interview-33.txt"};
  private static final String[] PLANS = {"starter", "team", "business"};

  /** Starts a run every second or two and plays the part of the person who approves large orders and restarts stuck undos. */
  static Thread start(Engine engine, int port) {
    Thread t = new Thread(() -> {
      ThreadLocalRandom rnd = ThreadLocalRandom.current();
      int n = 1000 + rnd.nextInt(8000);
      try {
        while (!Thread.currentThread().isInterrupted()) {
          Thread.sleep(700 + rnd.nextInt(1900));
          ObjectNode input = Json.obj();
          int pick = rnd.nextInt(100);
          String wf;
          if (pick < 22) {
            // Some checkouts cannot get a courier, so what they did is undone; now and then the refund is down too.
            wf = "order-checkout";
            boolean noCourier = rnd.nextInt(100) < 28;
            input.put("order_id", "C" + (++n)).put("total", Math.round((15 + rnd.nextDouble() * 300) * 100) / 100.0)
                .put("items", 1 + rnd.nextInt(4)).put("warehouse", WAREHOUSES[rnd.nextInt(WAREHOUSES.length)])
                .put("courier_failure_rate", noCourier ? 1 : 0.03)
                .put("refund_outage_attempts", rnd.nextInt(100) < 12 ? 4 : rnd.nextInt(100) < 40 ? 1 : 0);
          } else if (pick < 50) {
            wf = "order-fulfilment";
            int items = 1 + rnd.nextInt(6);
            input.put("order_id", "A" + (++n)).put("total", Math.round((20 + rnd.nextDouble() * rnd.nextDouble() * 900) * 100) / 100.0)
                .put("items", items).put("warehouse", WAREHOUSES[rnd.nextInt(WAREHOUSES.length)]);
          } else if (pick < 80) {
            wf = "document-ingest";
            input.put("document", DOCS[rnd.nextInt(DOCS.length)]).put("pages", 2 + rnd.nextInt(60)).put("collection", rnd.nextBoolean() ? "handbook" : "contracts");
          } else if (pick < 94) {
            wf = "trial-reminder";
            input.put("account", "acct_" + (++n)).put("plan", PLANS[rnd.nextInt(PLANS.length)]);
          } else {
            wf = "uptime-probe";
            input.put("url", "http://127.0.0.1:" + port + "/api/meta");
          }
          try { engine.start(wf, input, null); } catch (Engine.Conflict | Engine.NotFound | Engine.JournalDown | Engine.NotPrimary held) { /* the workflow is paused or was deleted, or the disk is full; try again next time round */ }

          // Approve or reject most waiting orders after a few seconds; leave some for whoever is watching.
          long now = System.currentTimeMillis();
          int left = 0;
          // Carry on most undoings that got stuck, as the person on call would; leave some for whoever is watching.
          for (JsonNode r : engine.listRuns("COMPENSATION_FAILED", "order-checkout", null, 50).get("runs")) {
            String id = r.get("id").asText();
            if (Math.floorMod(id.hashCode(), 3) == 0 || now - r.get("ended_at").asLong() < 20_000) continue;
            try { engine.retry(id); } catch (Engine.Conflict | Engine.NotFound | Engine.NotPrimary gone) { /* someone else did */ }
          }
          for (JsonNode w : engine.waiting()) {
            if (!w.get("signal").asText().equals("approve")) continue;
            long age = now - w.get("since").asLong();
            boolean forPerson = Math.floorMod(w.get("run").asText().hashCode(), 3) == 0;
            if (forPerson && ++left <= 4 && age < 150_000) continue;
            if (age < 4000 + Math.floorMod(w.get("run").asText().hashCode(), 9000)) continue;
            try {
              engine.signal(w.get("run").asText(), "approve", Json.obj().put("approved", rnd.nextInt(10) > 0).put("by", "demo-approver"));
            } catch (Engine.Conflict | Engine.NotFound | Engine.NotPrimary gone) { /* it finished meanwhile */ }
          }
        }
      } catch (InterruptedException | RuntimeException stop) {
        // the engine is closing
      }
    }, "baton-demo");
    t.setDaemon(true);
    t.start();
    return t;
  }
}
