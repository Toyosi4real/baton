package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ApiTest {
  private Engine engine;
  private Api api;
  private String base;
  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach void up() throws Exception {
    engine = new Engine(null, 16, 1000, null, Reach.allowing("127.0.0.1"));   // the servers these tests start
    api = new Api(engine, "127.0.0.1", 0, "s3cret", false, "test");
    base = "http://127.0.0.1:" + api.port();
  }

  @AfterEach void down() {
    api.close();
    engine.close();
  }

  private record Res(int status, JsonNode body) {}

  private Res call(String method, String path, String body, String key) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
    if (key != null) b.header("Authorization", "Bearer " + key);
    b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Res(r.statusCode(), r.headers().firstValue("content-type").orElse("").contains("json") && !r.body().isEmpty() ? Json.parse(r.body()) : null);
  }

  private Res get(String path) throws Exception { return call("GET", path, null, "s3cret"); }
  private Res post(String path, String body) throws Exception { return call("POST", path, body, "s3cret"); }

  @Test void aKnownPathSentTheWrongWayAnswers405WithTheMethodsItTakes() throws Exception {
    String[][] cases = {
        {"DELETE", "/api/runs", "GET, HEAD"}, {"GET", "/api/runs/run_x/cancel", "POST"}, {"PUT", "/api/workflows", "GET, HEAD, POST"},
        {"DELETE", "/api/workflows/w/runs", "POST"}, {"POST", "/api/stats", "GET, HEAD"}, {"PUT", "/api/workflows/w", "GET, HEAD, DELETE"}, {"GET", "/api/admin/compact", "POST"},
        {"GET", "/api/admin/keys/key_1", "DELETE"}, {"GET", "/api/admin/engine/pause", "POST"}, {"POST", "/api/admin/audit", "GET, HEAD"},
        {"POST", "/app.js", "GET, HEAD"}};
    for (String[] c : cases) {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + c[1])).header("Authorization", "Bearer s3cret");
      HttpResponse<String> r = http.send(b.method(c[0], HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(405, r.statusCode(), c[0] + " " + c[1]);
      assertEquals(c[2], r.headers().firstValue("Allow").orElse(null), c[0] + " " + c[1]);
      assertTrue(Json.parse(r.body()).get("error").asText().contains(c[1] + " does not take " + c[0] + "; it takes " + c[2].replace(", HEAD", "").replace(", ", " or ")), r.body());
    }
    // A path that does not exist is still 404 whatever the method, and the key is still asked for first.
    assertEquals(404, call("DELETE", "/api/nothing", null, "s3cret").status());
    assertEquals(404, call("POST", "/api/runs/run_x/explode", null, "s3cret").status());
    assertEquals(401, call("DELETE", "/api/runs", null, null).status());
  }

  private JsonNode awaitRun(String id, String status) throws Exception {
    for (int i = 0; i < 500; i++) {
      JsonNode r = get("/api/runs/" + id).body();
      if (r.get("status").asText().equals(status)) return r;
      Thread.sleep(10);
    }
    throw new AssertionError("run never became " + status);
  }

  @Test void theConsoleIsServedAndTheApiNeedsTheKey() throws Exception {
    HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, page.statusCode());
    assertTrue(page.body().contains("Baton"));
    assertEquals(404, call("GET", "/../pom.xml", null, null).status());
    Res meta = call("GET", "/api/meta", null, null);
    assertEquals(200, meta.status());
    assertTrue(meta.body().get("needs_key").asBoolean());
    assertEquals(401, call("GET", "/api/runs", null, null).status());
    assertEquals(401, call("GET", "/api/runs", null, "wrong").status());
    // A client is told which kind of credential is wanted, as HTTP asks of every 401.
    HttpResponse<String> refused = http.send(HttpRequest.newBuilder(URI.create(base + "/api/runs")).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals("Bearer realm=\"baton\"", refused.headers().firstValue("www-authenticate").orElse(""));
    assertEquals(200, get("/api/runs").status());
  }

  @Test void theConsoleRunsOnlyItsOwnScriptsAndCannotBeFramed() throws Exception {
    HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString());
    String policy = page.headers().firstValue("content-security-policy").orElse("");
    assertTrue(policy.contains("default-src 'self'") && policy.contains("frame-ancestors 'none'"), policy);
    assertFalse(policy.contains("script-src"), "scripts fall under default-src 'self': " + policy);
    assertEquals("DENY", page.headers().firstValue("x-frame-options").orElse(""));
    assertEquals("no-referrer", page.headers().firstValue("referrer-policy").orElse(""));
    // The policy would stop a script written into the page, so every script the page needs must be a file it is served.
    java.util.regex.Matcher scripts = java.util.regex.Pattern.compile("<script([^>]*)>").matcher(page.body());
    int found = 0;
    while (scripts.find()) {
      found++;
      java.util.regex.Matcher src = java.util.regex.Pattern.compile("src=\"(/[^\"]+)\"").matcher(scripts.group(1));
      assertTrue(src.find(), "a script in the page itself would not run: " + scripts.group());
      HttpResponse<String> file = http.send(HttpRequest.newBuilder(URI.create(base + src.group(1))).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, file.statusCode(), src.group(1));
      assertTrue(file.headers().firstValue("content-type").orElse("").startsWith("text/javascript"));
    }
    assertEquals(2, found);
    assertFalse(java.util.regex.Pattern.compile("\\son[a-z]+=").matcher(page.body()).find(), "an inline handler would not run either");
    assertEquals("nosniff", http.send(HttpRequest.newBuilder(URI.create(base + "/api/meta")).build(), HttpResponse.BodyHandlers.ofString())
        .headers().firstValue("x-content-type-options").orElse(""));
  }

  @Test void aConsoleFileTheBrowserAlreadyHasIsNotSentAgain() throws Exception {
    HttpResponse<String> first = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).build(), HttpResponse.BodyHandlers.ofString());
    String tag = first.headers().firstValue("etag").orElse("");
    assertTrue(tag.matches("\"[0-9a-f]{24}\""), tag);
    HttpResponse<String> again = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).header("If-None-Match", tag).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(304, again.statusCode());
    assertEquals("", again.body());
    assertEquals(tag, again.headers().firstValue("etag").orElse(""));
    HttpResponse<String> stale = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).header("If-None-Match", "\"an-older-build\"").build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, stale.statusCode());
    assertEquals(first.body(), stale.body());
    String css = http.send(HttpRequest.newBuilder(URI.create(base + "/style.css")).build(), HttpResponse.BodyHandlers.ofString()).headers().firstValue("etag").orElse("");
    assertFalse(css.equals(tag));
  }

  @Test void aHeadRequestGetsTheHeadersWithoutTheBody() throws Exception {
    HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString());
    HttpRequest head = HttpRequest.newBuilder(URI.create(base + "/")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
    HttpResponse<String> r = http.send(head, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode());
    assertEquals("", r.body());
    assertEquals("text/html; charset=utf-8", r.headers().firstValue("content-type").orElse(""));
    assertEquals(page.body().getBytes(StandardCharsets.UTF_8).length, r.headers().firstValueAsLong("content-length").orElse(-1));
    assertEquals(404, call("HEAD", "/nothing-here", null, null).status());
    assertEquals(401, call("HEAD", "/api/runs", null, null).status());
  }

  @Test void aHeadRequestToTheApiIsAnsweredLikeAGetWithoutTheBody() throws Exception {
    for (String path : new String[] {"/api/runs", "/api/stats", "/api/workflows", "/api/admin", "/api/admin/limits", "/api/meta"}) {
      HttpRequest head = HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer s3cret").method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
      HttpResponse<String> r = http.send(head, HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode(), path);
      assertEquals("", r.body());
      assertTrue(r.headers().firstValueAsLong("content-length").orElse(-1) > 0, path);
    }
    assertEquals(404, call("HEAD", "/api/runs/run_none", null, "s3cret").status());
    // The event stream never ends, so asking only for its headers must not open one.
    HttpRequest stream = HttpRequest.newBuilder(URI.create(base + "/api/events")).header("Authorization", "Bearer s3cret")
        .timeout(java.time.Duration.ofSeconds(5)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
    HttpResponse<String> s = http.send(stream, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, s.statusCode());
    assertEquals("text/event-stream", s.headers().firstValue("content-type").orElse(""));
  }

  @Test void aWorkflowFromSaveToFinish() throws Exception {
    Res bad = post("/api/workflows", "{\"name\":\"x\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"needs\":[\"b\"]}]}");
    assertEquals(400, bad.status());
    assertTrue(bad.body().get("error").asText().contains("not a step"));
    assertEquals(400, post("/api/workflows", "{not json").status());
    assertEquals(400, post("/api/workflows/validate", "{\"name\":\"x\"}").status());

    String def = "{\"name\":\"signup\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"confirm\"}},"
        + "{\"id\":\"welcome\",\"type\":\"transform\",\"needs\":[\"ask\"],\"params\":{\"output\":{\"to\":\"{{input.email}}\",\"code\":\"{{steps.ask.output.code}}\"}}}]}";
    assertTrue(post("/api/workflows/validate", def).body().get("valid").asBoolean());
    assertEquals(0, get("/api/workflows").body().get("workflows").size());
    Res saved = post("/api/workflows", def);
    assertEquals(201, saved.status());
    assertEquals(1, saved.body().get("version").asInt());
    assertEquals(2, get("/api/workflows/signup").body().get("steps").size());
    assertEquals(404, get("/api/workflows/nope").status());
    assertEquals(1, get("/api/workflows/signup?version=1").body().get("latest_version").asInt());
    assertTrue(get("/api/workflows/signup?version=2").body().get("error").asText().contains("has only version 1"));
    assertEquals(404, get("/api/workflows/signup?version=2").status());
    assertEquals(400, get("/api/workflows/signup?version=first").status());

    assertEquals(404, post("/api/workflows/nope/runs", "{}").status());
    Res started = post("/api/workflows/signup/runs", "{\"input\":{\"email\":\"a@example.com\"},\"key\":\"k1\"}");
    assertEquals(201, started.status());
    String id = started.body().get("id").asText();
    Res again = post("/api/workflows/signup/runs", "{\"input\":{\"email\":\"a@example.com\"},\"key\":\"k1\"}");
    assertEquals(200, again.status());
    assertEquals(id, again.body().get("id").asText());
    assertFalse(again.body().get("created").asBoolean());

    assertEquals(1, get("/api/runs?status=waiting").body().get("runs").size());
    assertEquals(400, get("/api/runs?status=sideways").status());
    assertEquals(400, get("/api/runs?limit=lots").status());
    assertEquals(1, get("/api/stats").body().get("waiting").size());

    assertEquals(400, post("/api/runs/" + id + "/signal", "{\"payload\":1}").status());
    assertEquals(409, post("/api/runs/" + id + "/retry", null).status());
    assertEquals(200, post("/api/runs/" + id + "/signal", "{\"name\":\"confirm\",\"payload\":{\"code\":\"7781\"}}").status());
    JsonNode done = awaitRun(id, "COMPLETED");
    assertEquals("7781", done.get("steps").get(1).get("output").get("code").asText());
    assertEquals("a@example.com", done.get("steps").get(1).get("output").get("to").asText());
    assertTrue(done.get("history").size() >= 6);
    assertEquals(409, post("/api/runs/" + id + "/cancel", null).status());
    assertEquals(409, post("/api/runs/" + id + "/signal", "{\"name\":\"confirm\"}").status());
    assertEquals(404, get("/api/runs/run_missing").status());
    assertEquals(404, get("/api/nothing").status());
    assertEquals(413, post("/api/workflows", "{\"name\":\"" + "x".repeat(1_100_000) + "\"}").status());
  }

  @Test void undoingARunOverHttp() throws Exception {
    String def = """
        {"name":"booking","steps":[
          {"id":"hold","type":"transform","params":{"output":{"ref":"H-{{input.n}}"}},
           "undo":{"type":"transform","params":{"output":{"released":"{{steps.hold.output.ref}}"}}}},
          {"id":"ask","type":"wait","needs":["hold"],"params":{"signal":"go"}},
          {"id":"pay","type":"simulate","needs":["ask"],"params":{"fatal":true,"error":"card declined"}}]}""";
    Res saved = post("/api/workflows", def);
    assertEquals(201, saved.status());
    assertEquals("automatic", saved.body().get("compensation").asText());
    assertEquals("transform", saved.body().get("steps").get(0).get("undo").get("type").asText());
    assertEquals(400, post("/api/workflows/validate", def.replace("steps.hold.output.ref", "steps.pay.output.ref")).status());

    // A failure undoes what was done.
    String failed = post("/api/workflows/booking/runs", "{\"input\":{\"n\":1}}").body().get("id").asText();
    assertEquals(200, post("/api/runs/" + failed + "/signal", "{\"name\":\"go\"}").status());
    JsonNode r = awaitRun(failed, "COMPENSATED");
    assertEquals("step 'pay' failed: card declined", r.get("error").asText());
    assertEquals("H-1", r.get("steps").get(0).get("undo_state").get("output").get("released").asText());
    assertEquals("COMPLETED", r.get("undo_progress").get(0).asText());
    assertTrue(r.get("undo_progress").get(1).isNull());
    assertEquals(409, post("/api/runs/" + failed + "/retry", null).status());
    assertEquals(409, post("/api/runs/" + failed + "/compensate", null).status());
    assertEquals(409, post("/api/runs/" + failed + "/cancel", null).status());

    // A cancel can leave things as they are, and the undo can be asked for afterwards.
    String kept = post("/api/workflows/booking/runs", "{\"input\":{\"n\":2}}").body().get("id").asText();
    assertEquals(409, post("/api/runs/" + kept + "/compensate", null).status());
    assertEquals(400, post("/api/runs/" + kept + "/cancel", "{\"undo\":\"no\"}").status());
    assertEquals(400, post("/api/runs/" + kept + "/cancel", "[]").status());
    Res cancelled = post("/api/runs/" + kept + "/cancel", "{\"undo\":false}");
    assertEquals("CANCELLED", cancelled.body().get("status").asText());
    assertTrue(get("/api/runs/" + kept).body().get("can_undo").asBoolean());
    assertEquals(200, post("/api/runs/" + kept + "/compensate", null).status());
    r = awaitRun(kept, "COMPENSATED");
    assertEquals("CANCELLED", r.get("compensation").get("reason").asText());

    // With nothing sent, a cancel undoes.
    String dropped = post("/api/workflows/booking/runs", "{\"input\":{\"n\":3}}").body().get("id").asText();
    assertEquals(200, post("/api/runs/" + dropped + "/cancel", null).status());
    awaitRun(dropped, "COMPENSATED");

    JsonNode list = get("/api/runs?status=compensated").body();
    assertEquals(3, list.get("runs").size());
    assertEquals(3, list.get("counts").get("COMPENSATED").asInt());
    assertEquals(3, get("/api/runs?status=running,compensated").body().get("runs").size());
    assertEquals(0, get("/api/runs?status=compensation_failed").body().get("runs").size());
    assertEquals(400, get("/api/runs?status=compensated,sideways").status());
    assertEquals(3, get("/api/stats").body().get("totals").get("compensated").asInt());
  }

  @Test void anOpenServerRefusesChangesSentByAPageOnAnotherSite() throws Exception {
    try (Engine open = new Engine(null, 4, 100, null); Api openApi = new Api(open, "127.0.0.1", 0, null, false, "test")) {
      String at = "127.0.0.1:" + openApi.port(), url = "http://" + at + "/api/workflows";
      String def = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}";
      java.util.function.BiFunction<String, String, HttpResponse<String>> send = (method, origin) -> {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "text/plain");
        if (origin != null) b.header("Origin", origin);
        b.method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(def));
        try { return http.send(b.build(), HttpResponse.BodyHandlers.ofString()); } catch (Exception e) { throw new AssertionError(e); }
      };
      HttpResponse<String> refused = send.apply("POST", "https://elsewhere.example");
      assertEquals(403, refused.statusCode());
      assertTrue(refused.body().contains("a page on another site (https://elsewhere.example)"), refused.body());
      assertEquals(403, send.apply("POST", "null").statusCode());
      assertEquals(403, send.apply("POST", "http://127.0.0.1:1").statusCode());
      assertFalse(open.hasWorkflow("w"));
      // Reading is not refused, and neither is the console itself or a client that is not a browser.
      assertEquals(200, send.apply("GET", "https://elsewhere.example").statusCode());
      assertEquals(201, send.apply("POST", "http://" + at).statusCode());
      assertEquals(201, send.apply("POST", null).statusCode());
    }
    // A request that carries a key was written by someone who has it, wherever it was sent from.
    HttpRequest withKey = HttpRequest.newBuilder(URI.create(base + "/api/workflows/validate")).header("Origin", "https://elsewhere.example")
        .header("Authorization", "Bearer s3cret").POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}")).build();
    assertEquals(200, http.send(withKey, HttpResponse.BodyHandlers.ofString()).statusCode());
  }

  /** Sends a GET with the Host header as given, which the HTTP client will not do, and returns the whole answer. */
  private static String getAs(int port, String path, String host, String key) throws IOException {
    try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
      socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n"
          + (key == null ? "" : "Authorization: Bearer " + key + "\r\n") + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test void anOpenServerAnswersOnlyToANameOfItsOwn() throws Exception {
    try (Engine open = new Engine(null, 4, 100, null); Api openApi = new Api(open, "127.0.0.1", 0, null, false, "test")) {
      int port = openApi.port();
      // A page that pointed its own name at this machine after loading: the browser would let it read the answer.
      for (String name : new String[] {"rebind.attacker.example:" + port, "attacker.example", "127.0.0.1.attacker.example:" + port, "localhost.attacker.example"}) {
        String refused = getAs(port, "/api/runs", name, null);
        assertTrue(refused.startsWith("HTTP/1.1 403"), name + ": " + refused);
        assertTrue(refused.contains("which is not a name this server goes by") && !refused.contains("\"runs\""), refused);
      }
      for (String name : new String[] {"127.0.0.1:" + port, "localhost:" + port, "LOCALHOST", "baton.localhost:" + port, "[::1]:" + port, "192.168.1.20:" + port, "localhost.:" + port})
        assertTrue(getAs(port, "/api/runs", name, null).startsWith("HTTP/1.1 200"), String.valueOf(name));
    }
    // With a key the name does not matter: a page that borrowed the address still has no key to send.
    assertTrue(getAs(api.port(), "/api/runs", "baton.internal.example", "s3cret").startsWith("HTTP/1.1 200"));
    // A server started on a name answers to it.
    try (Engine open = new Engine(null, 4, 100, null); Api named = new Api(open, "localhost", 0, null, false, "test")) {
      assertTrue(getAs(named.port(), "/api/runs", "localhost:" + named.port(), null).startsWith("HTTP/1.1 200"));
    }
  }

  @Test void aMisspeltFieldInABodyIsRefusedRatherThanDropped() throws Exception {
    post("/api/workflows", "{\"name\":\"ask\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}");
    Res started = post("/api/workflows/ask/runs", "{\"inputs\":{\"order\":7}}");
    assertEquals(400, started.status());
    assertEquals("this call does not take a field 'inputs'; it reads only 'input' and 'key'", started.body().get("error").asText());
    assertEquals(0, get("/api/runs").body().get("total").asInt(), "no run was started without its input");
    String id = post("/api/workflows/ask/runs", "{\"input\":{\"order\":7},\"key\":\"k\"}").body().get("id").asText();
    Res signal = post("/api/runs/" + id + "/signal", "{\"name\":\"go\",\"data\":{\"ok\":true}}");
    assertEquals(400, signal.status());
    assertTrue(signal.body().get("error").asText().contains("does not take a field 'data'; it reads only 'name' and 'payload'"));
    Res cancel = post("/api/runs/" + id + "/cancel", "{\"undo\":false,\"force\":true}");
    assertEquals(400, cancel.status());
    assertTrue(cancel.body().get("error").asText().contains("it reads only 'undo'"));
    assertEquals("RUNNING", get("/api/runs/" + id).body().get("status").asText());
    assertEquals(200, post("/api/runs/" + id + "/signal", "{\"name\":\"go\",\"payload\":{\"ok\":true}}").status());
  }

  @Test void theEnginesNumbersCanBeScraped() throws Exception {
    post("/api/workflows", "{\"name\":\"ok\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}");
    post("/api/workflows", "{\"name\":\"ask\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}");
    awaitRun(post("/api/workflows/ok/runs", "{}").body().get("id").asText(), "COMPLETED");
    post("/api/workflows/ask/runs", "{}");
    HttpRequest.Builder scrape = HttpRequest.newBuilder(URI.create(base + "/api/metrics"));
    assertEquals(401, http.send(scrape.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
    HttpResponse<String> r = http.send(scrape.header("Authorization", "Bearer s3cret").build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode());
    assertEquals("text/plain; version=0.0.4; charset=utf-8", r.headers().firstValue("content-type").orElse(""));
    java.util.List<String> lines = r.body().lines().toList();
    for (String want : new String[] {"baton_runs{status=\"completed\"} 1", "baton_runs{status=\"running\"} 1", "baton_runs{status=\"failed\"} 0", "baton_runs_waiting 1",
        "baton_workflow_runs{workflow=\"ask\",state=\"active\"} 1", "baton_workflow_runs{workflow=\"ok\",state=\"completed\"} 1",
        "baton_steps_limit 16", "baton_engine_paused 0", "# TYPE baton_runs gauge"})
      assertTrue(lines.contains(want), want + " is missing from:\n" + r.body());
    // Every line is a comment or a name, optional labels, and a number: what a scraper will accept.
    for (String line : lines)
      assertTrue(line.startsWith("# ") || line.matches("[a-z0-9_]+(\\{[a-z_]+=\"[^\"]*\"(,[a-z_]+=\"[^\"]*\")*\\})? -?[0-9.]+(E-?[0-9]+)?"), line);
    post("/api/admin/engine/pause", null);
    assertTrue(http.send(scrape.build(), HttpResponse.BodyHandlers.ofString()).body().lines().toList().contains("baton_engine_paused 1"));
  }

  @Test void aBodyThatIsNotJsonIsRefusedWithWhereItWentWrong() throws Exception {
    String cut = post("/api/workflows", "{\"name\":\"w\",\n \"steps\":[1,").body().get("error").asText();
    assertTrue(cut.startsWith("not valid JSON: ") && cut.endsWith("(line 2, column 13)"), cut);
    assertFalse(cut.contains("Source"), cut);
    String stray = post("/api/workflows", "{\"name\": w}").body().get("error").asText();
    assertTrue(stray.endsWith("(line 1, column 11)"), stray);
    assertEquals("the body is empty; send JSON", post("/api/workflows", "  ").body().get("error").asText());
  }

  @Test void statusNamesDoNotDependOnTheServersLanguage() throws Exception {
    Locale before = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("tr-TR"));  // where "waiting" in capitals is not "WAITING"
    try {
      post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}");
      String id = post("/api/workflows/w/runs", "{}").body().get("id").asText();
      Res waiting = get("/api/runs?status=waiting");
      assertEquals(200, waiting.status());
      assertEquals(1, waiting.body().get("runs").size());
      assertEquals(200, post("/api/runs/" + id + "/cancel", null).status());
      Res late = post("/api/runs/" + id + "/signal", "{\"name\":\"go\"}");
      assertEquals(409, late.status());
      assertTrue(late.body().get("error").asText().contains("this run is cancelled"), late.body().get("error").asText());
    } finally {
      Locale.setDefault(before);
    }
  }

  @Test void anHttpStepCallsARealServer() throws Exception {
    post("/api/workflows", "{\"name\":\"probe\",\"steps\":[{\"id\":\"call\",\"type\":\"http\",\"params\":{\"url\":\"" + base + "/api/meta\"}},"
        + "{\"id\":\"gone\",\"type\":\"http\",\"needs\":[\"call\"],\"retry\":{\"max_attempts\":3,\"backoff_ms\":10},\"params\":{\"url\":\"" + base + "/api/runs\"}}]}");
    String id = post("/api/workflows/probe/runs", "{}").body().get("id").asText();
    JsonNode r = awaitRun(id, "FAILED");
    JsonNode call = r.get("steps").get(0), gone = r.get("steps").get(1);
    assertEquals(200, call.get("output").get("status").asInt());
    assertEquals("baton", call.get("output").get("body").get("name").asText());
    // 401 is the caller's mistake, so it is not retried despite max_attempts 3.
    assertEquals(1, gone.get("attempts").size());
    assertTrue(gone.get("error").asText().startsWith("HTTP 401 from 127.0.0.1"), gone.get("error").asText());
  }

  @Test void anHttpStepThatIsRefusedSaysWhatTheServerAnswered() throws Exception {
    HttpServer strict = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    strict.createContext("/orders", x -> {
      byte[] b = "{\"error\":\n  \"'amount' must be positive\"}".getBytes(StandardCharsets.UTF_8);
      x.sendResponseHeaders(422, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    strict.createContext("/long", x -> {
      byte[] b = "x".repeat(5000).getBytes(StandardCharsets.UTF_8);
      x.sendResponseHeaders(503, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    strict.createContext("/silent", x -> { x.sendResponseHeaders(404, -1); x.close(); });
    strict.start();
    try {
      String at = "127.0.0.1:" + strict.getAddress().getPort();
      for (String[] c : new String[][] {
          {"orders", "HTTP 422 from " + at + ": {\"error\": \"'amount' must be positive\"}"},
          {"long", "HTTP 503 from " + at + ": " + "x".repeat(300) + "…"},
          {"silent", "HTTP 404 from " + at}}) {
        post("/api/workflows", "{\"name\":\"" + c[0] + "\",\"steps\":[{\"id\":\"call\",\"type\":\"http\",\"params\":{\"url\":\"http://" + at + "/" + c[0] + "\"}}]}");
        JsonNode r = awaitRun(post("/api/workflows/" + c[0] + "/runs", "{}").body().get("id").asText(), "FAILED");
        assertEquals(c[1], r.get("steps").get(0).get("error").asText());
      }
    } finally {
      strict.stop(0);
    }
  }

  @Test void healthNeedsNoKeyAndIsStillWellWhenPaused() throws Exception {
    HttpRequest probe = HttpRequest.newBuilder(URI.create(base + "/api/health")).build();   // this server has a key, and the probe does not
    assertEquals(200, http.send(probe, HttpResponse.BodyHandlers.ofString()).statusCode());
    assertEquals(200, post("/api/admin/engine/pause", null).status());
    assertEquals("{\"status\":\"ok\"}", http.send(probe, HttpResponse.BodyHandlers.ofString()).body());
    HttpResponse<String> r = http.send(HttpRequest.newBuilder(probe.uri()).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(405, r.statusCode());
    assertEquals("GET, HEAD", r.headers().firstValue("Allow").orElse(""));
  }

  @Test void anHttpStepIsNotSentWithoutAHeaderItsWorkflowAskedFor() throws Exception {
    AtomicLong calls = new AtomicLong();
    HttpServer open = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    open.createContext("/", x -> { calls.incrementAndGet(); x.sendResponseHeaders(204, -1); x.close(); });
    open.start();
    try {
      post("/api/workflows", "{\"name\":\"h\",\"steps\":[{\"id\":\"call\",\"type\":\"http\",\"retry\":{\"max_attempts\":3,\"backoff_ms\":10},\"params\":{\"url\":\"http://127.0.0.1:"
          + open.getAddress().getPort() + "/\",\"headers\":{\"X-Tenant\":\"{{input.tenant}}\"}}}]}");
      for (String[] c : new String[][] {{"{\"tenant\":\"a\\nb\"}", "the value of the header 'X-Tenant' cannot be sent"}, {"{}", "the header 'X-Tenant' has no value"}}) {
        JsonNode call = awaitRun(post("/api/workflows/h/runs", "{\"input\":" + c[0] + "}").body().get("id").asText(), "FAILED").get("steps").get(0);
        assertTrue(call.get("error").asText().startsWith(c[1]), call.get("error").asText());
        assertEquals(1, call.get("attempts").size());
      }
      assertEquals(0, calls.get());
      awaitRun(post("/api/workflows/h/runs", "{\"input\":{\"tenant\":\"a\"}}").body().get("id").asText(), "COMPLETED");
    } finally {
      open.stop(0);
    }
  }

  @Test void anHttpStepComesBackWhenTheServerSaidTo() throws Exception {
    AtomicLong calls = new AtomicLong();
    HttpServer busy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    busy.createContext("/", x -> {
      if (calls.incrementAndGet() == 1) { x.getResponseHeaders().set("Retry-After", "1"); x.sendResponseHeaders(429, -1); }
      else x.sendResponseHeaders(204, -1);
      x.close();
    });
    busy.start();
    try {
      // By its own backoff the step would have used up its attempts within a few milliseconds.
      for (String limit : new String[] {"", ",\"timeout_ms\":5000"}) {
        calls.set(0);
        post("/api/workflows", "{\"name\":\"polite\",\"steps\":[{\"id\":\"call\",\"type\":\"http\",\"retry\":{\"max_attempts\":2,\"backoff_ms\":1}" + limit
            + ",\"params\":{\"url\":\"http://127.0.0.1:" + busy.getAddress().getPort() + "/\"}}]}");
        JsonNode tries = awaitRun(post("/api/workflows/polite/runs", "{}").body().get("id").asText(), "COMPLETED").get("steps").get(0).get("attempts");
        long left = tries.get(1).get("start").asLong() - tries.get(0).get("end").asLong();
        assertTrue(left >= 950, "tried again after " + left + " ms");
      }
    } finally {
      busy.stop(0);
    }
  }

  @Test void readsBothFormsOfRetryAfter() {
    long now = java.time.Instant.parse("2026-03-01T12:00:00Z").toEpochMilli();
    assertEquals(120_000, Steps.retryAfter("120", now));
    assertEquals(90_000, Steps.retryAfter("Sun, 01 Mar 2026 12:01:30 GMT", now));
    assertEquals(0, Steps.retryAfter("Sun, 01 Mar 2026 11:00:00 GMT", now));
    assertEquals(0, Steps.retryAfter("", now));
    assertEquals(0, Steps.retryAfter("-5", now));
    assertEquals(Steps.Later.MOST_MS, new Steps.Later("busy", Steps.retryAfter("999999999", now)).afterMs);
  }

  @Test void anHttpStepStopsReadingAResponseThatIsTooLarge() throws Exception {
    final long most = 64L << 20;
    AtomicLong sent = new AtomicLong();
    HttpServer big = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    big.createContext("/", x -> {
      x.sendResponseHeaders(200, 0);
      byte[] chunk = new byte[64 << 10];
      try (OutputStream out = x.getResponseBody()) {
        while (sent.get() < most) { out.write(chunk); sent.addAndGet(chunk.length); }
      } catch (IOException gone) { /* the step hung up, as it should */ }
    });
    big.start();
    try {
      post("/api/workflows", "{\"name\":\"big\",\"steps\":[{\"id\":\"call\",\"type\":\"http\",\"retry\":{\"max_attempts\":3,\"backoff_ms\":10},"
          + "\"params\":{\"url\":\"http://127.0.0.1:" + big.getAddress().getPort() + "/\"}}]}");
      JsonNode r = awaitRun(post("/api/workflows/big/runs", "{}").body().get("id").asText(), "FAILED");
      JsonNode call = r.get("steps").get(0);
      assertTrue(call.get("error").asText().contains("larger than 1 MB"), call.get("error").asText());
      assertEquals(1, call.get("attempts").size());
      assertTrue(sent.get() < most, "the whole " + sent.get() + " bytes were read");
    } finally {
      big.stop(0);
    }
  }

  @Test void theEventStreamAnnouncesChanges() throws Exception {
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}");
    HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/events")).header("Authorization", "Bearer s3cret").build();
    HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
    assertEquals(200, res.statusCode());
    assertEquals("no", res.headers().firstValue("X-Accel-Buffering").orElse(null));
    try (BufferedReader in = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
      String first = in.readLine();
      assertTrue(first.startsWith("data: {\"v\":"), first);
      post("/api/workflows/w/runs", "{}");
      String line;
      do { line = in.readLine(); } while (line != null && line.isEmpty());
      assertTrue(line != null && line.startsWith("data: {\"v\":") && !line.equals(first), line);
    }
  }

  @Test void anAdministratorPausesAndSetsLimitsOverTheApi() throws Exception {
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}");
    assertEquals(401, call("GET", "/api/admin", null, null).status());
    assertEquals(401, call("POST", "/api/admin/engine/pause", null, "wrong").status());
    assertFalse(get("/api/admin").body().get("engine").get("paused").asBoolean());

    assertTrue(post("/api/admin/engine/pause", null).body().get("paused").asBoolean());
    Res again = post("/api/admin/engine/pause", null);
    assertEquals(409, again.status());
    assertEquals("the engine is already paused", again.body().get("error").asText());
    Res held = post("/api/workflows/w/runs", "{}");
    assertEquals(201, held.status());
    Thread.sleep(150);
    assertEquals(0, get("/api/runs/" + held.body().get("id").asText()).body().get("steps_done").asInt());
    assertTrue(get("/api/stats").body().get("paused").asBoolean());
    assertFalse(post("/api/admin/engine/resume", null).body().get("paused").asBoolean());
    awaitRun(held.body().get("id").asText(), "COMPLETED");

    assertEquals(200, post("/api/admin/workflows/w/pause", null).status());
    Res refused = post("/api/workflows/w/runs", "{}");
    assertEquals(409, refused.status());
    assertTrue(refused.body().get("error").asText().contains("the workflow 'w' is paused"), refused.body().toString());
    assertEquals(404, post("/api/admin/workflows/nope/pause", null).status());
    assertEquals(200, post("/api/admin/workflows/w/resume", null).status());
    assertEquals(201, post("/api/workflows/w/runs", "{}").status());

    assertEquals(16, get("/api/admin/limits").body().get("max_steps").asInt());
    assertEquals(5, post("/api/admin/limits", "{\"max_steps\":5}").body().get("max_steps").asInt());
    Res one = post("/api/admin/limits", "{\"workflow\":\"w\",\"max_steps\":2}");
    assertEquals(2, one.body().get("workflows").get("w").get("max_steps").asInt());
    assertEquals(400, post("/api/admin/limits", "{\"max_steps\":0}").status());
    assertEquals(400, post("/api/admin/limits", "{\"max_steps\":\"many\"}").status());
    assertEquals(400, post("/api/admin/limits", "{}").status());
    assertEquals(404, post("/api/admin/limits", "{\"workflow\":\"nope\",\"max_steps\":2}").status());
    assertEquals(16, post("/api/admin/limits", "{\"max_steps\":null}").body().get("max_steps").asInt());

    JsonNode audit = get("/api/admin/audit?limit=3").body().get("audit");
    assertEquals(3, audit.size());
    assertEquals("limits.set", audit.get(0).get("action").asText());
    assertEquals("the start-up key", audit.get(0).get("by").asText());
    assertEquals(7, get("/api/admin").body().get("audit").size());
    assertEquals(400, get("/api/admin/audit?limit=0").status());
    assertEquals(404, post("/api/admin/nothing", null).status());
  }

  @Test void anAdministratorDeletesOldRunsAndActsOnManyOverTheApi() throws Exception {
    post("/api/workflows", "{\"name\":\"ask\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}");
    post("/api/workflows", "{\"name\":\"bad\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"params\":{\"fatal\":true}}]}");
    String w1 = post("/api/workflows/ask/runs", "{}").body().get("id").asText(), w2 = post("/api/workflows/ask/runs", "{}").body().get("id").asText();
    String f1 = post("/api/workflows/bad/runs", "{}").body().get("id").asText();
    awaitRun(f1, "FAILED");

    assertEquals(2, get("/api/admin/bulk?action=cancel_waiting&workflow=ask").body().get("count").asInt());
    assertEquals(1, get("/api/admin/bulk?action=retry_failed&workflow=bad").body().get("count").asInt());
    assertEquals(400, get("/api/admin/bulk?action=explode&workflow=bad").status());
    assertEquals(404, get("/api/admin/bulk?action=retry_failed&workflow=nope").status());
    assertEquals(400, post("/api/admin/bulk", "{\"action\":\"retry_failed\"}").status());
    assertEquals(2, post("/api/admin/bulk", "{\"action\":\"cancel_waiting\",\"workflow\":\"ask\"}").body().get("affected").asInt());
    assertEquals("CANCELLED", get("/api/runs/" + w1).body().get("status").asText());
    assertEquals("CANCELLED", get("/api/runs/" + w2).body().get("status").asText());
    assertEquals(1, post("/api/admin/bulk", "{\"action\":\"retry_failed\",\"workflow\":\"bad\"}").body().get("affected").asInt());
    awaitRun(f1, "FAILED");

    assertEquals(400, get("/api/admin/retention").status());
    assertEquals(400, get("/api/admin/retention?days=soon").status());
    assertEquals(0, get("/api/admin/retention?days=30").body().get("count").asInt());
    assertEquals(3, get("/api/admin/retention?days=0").body().get("count").asInt());
    assertEquals(400, post("/api/admin/retention", "{}").status());
    assertEquals(3, post("/api/admin/retention", "{\"days\":0}").body().get("deleted").asInt());
    assertEquals(0, get("/api/runs").body().get("total").asInt());
    assertEquals(404, get("/api/runs/" + f1).status());

    Res compact = post("/api/admin/compact", null);
    assertEquals(409, compact.status());
    assertTrue(compact.body().get("error").asText().contains("in memory"));
    JsonNode admin = get("/api/admin").body();
    assertEquals(0, admin.get("storage").get("runs").asInt());
    assertEquals("runs.purge", admin.get("audit").get(0).get("action").asText());
  }

  @Test void anAccessKeyWorksBesideTheStartUpKey() throws Exception {
    Res made = post("/api/admin/keys", "{\"name\":\"ci\"}");
    assertEquals(201, made.status());
    String key = made.body().get("key").asText();
    assertEquals(200, call("GET", "/api/runs", null, key).status());
    assertEquals(200, get("/api/runs").status(), "the key the server was started with still works");
    assertEquals(401, call("GET", "/api/runs", null, null).status());
    assertEquals(401, call("GET", "/api/runs", null, key + "x").status());
    JsonNode admin = call("GET", "/api/admin", null, key).body();
    assertEquals("ci", admin.get("access").get("you").asText());
    assertTrue(admin.get("access").get("start_up_key").asBoolean());
    assertEquals("test", admin.get("status").get("version").asText());
    assertEquals("the start-up key", admin.get("audit").get(0).get("by").asText());
    assertEquals(200, call("DELETE", "/api/admin/keys/" + made.body().get("id").asText(), null, key).status());
    assertEquals(401, call("GET", "/api/runs", null, key).status(), "a revoked key is refused at once");
    assertEquals("ci", get("/api/admin/audit").body().get("audit").get(0).get("by").asText());
    assertTrue(call("GET", "/api/meta", null, null).body().get("needs_key").asBoolean());
  }

  @Test void aPathOfNothingButSlashesIsNotFoundRatherThanAnInternalError() throws Exception {
    for (String path : new String[] {"/api/", "/api//", "/api///"}) {
      Res r = get(path);
      assertEquals(404, r.status(), path);
      assertTrue(r.body().get("error").asText().startsWith("no such endpoint"), path);
    }
  }

  @Test void aMisspeltFieldInAnAdminCallChangesNothing() throws Exception {
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}");
    int before = get("/api/admin/limits").body().get("max_steps").asInt();
    // It was taken for a limit on the whole engine, because nothing it read said otherwise.
    Res r = post("/api/admin/limits", "{\"workflw\":\"w\",\"max_steps\":1}");
    assertEquals(400, r.status());
    assertTrue(r.body().get("error").asText().contains("does not take a field 'workflw'; it reads only 'workflow' and 'max_steps'"), r.body().toString());
    assertEquals(before, get("/api/admin/limits").body().get("max_steps").asInt());
    assertEquals(400, post("/api/admin/retention", "{\"days\":0,\"befor\":1}").status());
    assertEquals(400, post("/api/admin/keys", "{\"name\":\"ci\",\"expires\":\"tomorrow\"}").status());
    assertEquals(0, get("/api/admin/keys").body().get("keys").size());
    assertEquals(400, post("/api/admin/bulk", "{\"action\":\"retry_failed\",\"workflow\":\"w\",\"limit\":5}").status());
  }

  @Test void theNameOfTheAuthorizationSchemeMayBeInAnyCase() throws Exception {
    for (String[] c : new String[][] {{"bearer s3cret", "200"}, {"BEARER s3cret", "200"}, {"Bearer  s3cret", "200"}, {"bearer S3CRET", "401"}, {"Basic s3cret", "401"}, {"Bearer", "401"}}) {
      HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/stats")).header("Authorization", c[0]).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(Integer.parseInt(c[1]), r.statusCode(), c[0]);
    }
  }

  @Test void whatFollowsTheEndOfABodyIsRefusedRatherThanDropped() throws Exception {
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}");
    for (String more : new String[] {"{\"input\":{}} {\"key\":\"k\"}", "{\"input\":{}},", "{\"input\":{}}}"}) {
      Res r = post("/api/workflows/w/runs", more);
      assertEquals(400, r.status(), more);
      assertTrue(r.body().get("error").asText().startsWith("not valid JSON: "), r.body().toString());
    }
    assertTrue(post("/api/workflows/w/runs", "{} {}").body().get("error").asText().contains("something after the end of it (line 1, column "));
    assertEquals(201, post("/api/workflows/w/runs", "{\"input\":{}}\n\n").status());
  }

  @Test void aBodyThatIsNotUtf8IsRefused() throws Exception {
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}");
    byte[] latin1 = "{\"input\":{\"name\":\"Zoë\"}}".getBytes(StandardCharsets.ISO_8859_1);
    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/workflows/w/runs")).header("Authorization", "Bearer s3cret")
        .POST(HttpRequest.BodyPublishers.ofByteArray(latin1)).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(400, r.statusCode());
    assertTrue(r.body().contains("the request body is not UTF-8 text"), r.body());
    assertEquals(201, post("/api/workflows/w/runs", "{\"input\":{\"name\":\"Zoë\"}}").status());
  }

  @Test void anHttpStepGivesUpOnAnAnswerThatBeginsAndThenStalls() throws Exception {
    HttpServer stalling = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    java.util.concurrent.CountDownLatch over = new java.util.concurrent.CountDownLatch(1);
    stalling.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    stalling.createContext("/", x -> {
      x.sendResponseHeaders(200, 1000);
      x.getResponseBody().write("the first part".getBytes(StandardCharsets.UTF_8));
      x.getResponseBody().flush();
      try { over.await(); } catch (InterruptedException e) { /* the test is over */ }
      x.close();
    });
    stalling.start();
    try {
      Steps.Http step = new Steps.Http(Reach.allowing("127.0.0.1"));
      step.usual = java.time.Duration.ofMillis(300);
      JsonNode params = Json.obj().put("url", "http://127.0.0.1:" + stalling.getAddress().getPort() + "/");
      org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () ->
          assertEquals("no complete answer from 127.0.0.1:" + stalling.getAddress().getPort() + " within 300 ms",
              org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> step.run(new Steps.Ctx("run_x", "call", 1, params))).getMessage()));
    } finally {
      over.countDown();
      stalling.stop(0);
    }
  }

  @Test void anHttpStepThatCannotConnectSaysWhereTo() throws Exception {
    int port;
    try (java.net.ServerSocket s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }   // nobody listens on it once this is closed
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"http://127.0.0.1:" + port + "/x\"}}]}");
    String error = awaitRun(post("/api/workflows/w/runs", "{}").body().get("id").asText(), "FAILED").get("error").asText();
    assertTrue(error.startsWith("step 'a' failed: could not connect to 127.0.0.1:" + port), error);
  }

  @Test void anHttpStepDoesNotAskAPlainServerToSwitchProtocols() throws Exception {
    java.util.concurrent.atomic.AtomicReference<com.sun.net.httpserver.Headers> got = new java.util.concurrent.atomic.AtomicReference<>();
    HttpServer plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    plain.createContext("/", x -> { got.set(x.getRequestHeaders()); x.sendResponseHeaders(204, -1); x.close(); });
    plain.start();
    try {
      new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("run_x", "call", 1, Json.obj().put("url", "http://127.0.0.1:" + plain.getAddress().getPort() + "/")));
      assertFalse(got.get().containsKey("Upgrade"), got.get().entrySet().toString());
      assertFalse(got.get().containsKey("HTTP2-Settings"), got.get().entrySet().toString());
      assertEquals("run_x/call", got.get().getFirst("Idempotency-Key"));
    } finally {
      plain.stop(0);
    }
  }

  @Test void credentialsInAnHttpStepsUrlAreSent() throws Exception {
    java.util.concurrent.atomic.AtomicReference<String> got = new java.util.concurrent.atomic.AtomicReference<>();
    HttpServer plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    plain.createContext("/", x -> { got.set(x.getRequestHeaders().getFirst("Authorization")); x.sendResponseHeaders(204, -1); x.close(); });
    plain.start();
    try {
      String url = "http://bob:p%40ss@127.0.0.1:" + plain.getAddress().getPort() + "/";
      new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("r", "s", 1, Json.obj().put("url", url)));
      assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("bob:p@ss".getBytes(StandardCharsets.UTF_8)), got.get());
      com.fasterxml.jackson.databind.node.ObjectNode own = Json.obj().put("url", url);
      own.putObject("headers").put("authorization", "Bearer token");
      new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("r", "s", 1, own));
      assertEquals("Bearer token", got.get());
      String error = org.junit.jupiter.api.Assertions.assertThrows(Steps.Fatal.class, () ->
          new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("r", "s", 1, Json.obj().put("url", "http://bob:hunter2@host/a b")))).getMessage();
      assertTrue(error.startsWith("'http://…@host/a b' is not an http or https URL") && !error.contains("hunter2"), error);
    } finally {
      plain.stop(0);
    }
  }

  @Test void anHttpAnswerIsReadInItsOwnCharacterSet() throws Exception {
    HttpServer old = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    old.createContext("/text", x -> {
      byte[] b = "Zoë, 20 £".getBytes(StandardCharsets.ISO_8859_1);
      x.getResponseHeaders().set("Content-Type", "text/plain; Charset=\"ISO-8859-1\"");
      x.sendResponseHeaders(200, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    old.createContext("/json", x -> {
      byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().set("Content-Type", "Application/JSON");
      x.sendResponseHeaders(200, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    old.start();
    try {
      String at = "http://127.0.0.1:" + old.getAddress().getPort();
      assertEquals("Zoë, 20 £", new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("r", "s", 1, Json.obj().put("url", at + "/text"))).get("body").asText());
      assertTrue(new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("r", "s", 1, Json.obj().put("url", at + "/json"))).get("body").path("ok").asBoolean());
    } finally {
      old.stop(0);
    }
    assertEquals(StandardCharsets.UTF_8, Steps.charset("text/plain; charset=no-such-thing"));
    assertEquals(StandardCharsets.UTF_8, Steps.charset("text/html"));
  }

  @Test void aConsoleFileIsNotSentAgainToABrowserThatHasIt() throws Exception {
    String tag = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).build(), HttpResponse.BodyHandlers.ofString()).headers().firstValue("ETag").orElseThrow();
    for (String has : new String[] {tag, "W/" + tag, "\"older\", " + tag, "*"})
      assertEquals(304, http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).header("If-None-Match", has).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), has);
    assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).header("If-None-Match", "\"older\"").build(), HttpResponse.BodyHandlers.ofString()).statusCode());
  }

  @Test void aConsoleFileIsSentCompressedToABrowserThatTakesIt() throws Exception {
    byte[] plain = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).build(), HttpResponse.BodyHandlers.ofByteArray()).body();
    HttpResponse<byte[]> packed = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).header("Accept-Encoding", "br, gzip;q=0.8").build(), HttpResponse.BodyHandlers.ofByteArray());
    assertEquals("gzip", packed.headers().firstValue("Content-Encoding").orElse(null));
    assertTrue(packed.body().length * 3 < plain.length, packed.body().length + " of " + plain.length);
    org.junit.jupiter.api.Assertions.assertArrayEquals(plain, new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(packed.body())).readAllBytes());
    HttpResponse<byte[]> refused = http.send(HttpRequest.newBuilder(URI.create(base + "/app.js")).header("Accept-Encoding", "gzip;q=0").build(), HttpResponse.BodyHandlers.ofByteArray());
    assertTrue(refused.headers().firstValue("Content-Encoding").isEmpty());
    assertTrue(!refused.headers().firstValue("ETag").equals(packed.headers().firstValue("ETag")));
  }

  @Test void aRunThatWaitsForTwoSignalsIsOneRunInTheMetrics() throws Exception {
    post("/api/workflows", "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}},{\"id\":\"b\",\"type\":\"wait\",\"params\":{\"signal\":\"ok\"}}]}");
    post("/api/workflows/w/runs", "{}");
    HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/metrics")).header("Authorization", "Bearer s3cret").build();
    String text = "";
    for (int i = 0; i < 500 && !text.contains("\nbaton_runs_waiting 1\n"); i++) { text = http.send(req, HttpResponse.BodyHandlers.ofString()).body(); Thread.sleep(5); }
    assertEquals(2, engine.waiting().size());
    assertTrue(text.contains("\nbaton_runs_waiting 1\n"), text);
  }

  /** What an http step makes of an answer that says it is JSON. */
  private static JsonNode readAsJson(String answer) throws Exception {
    HttpServer one = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    one.createContext("/", x -> {
      byte[] b = answer.getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().set("Content-Type", "application/json");
      x.sendResponseHeaders(200, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    one.start();
    try { return new Steps.Http(Reach.allowing("127.0.0.1")).run(new Steps.Ctx("r", "s", 1, Json.obj().put("url", "http://127.0.0.1:" + one.getAddress().getPort() + "/"))).get("body"); }
    finally { one.stop(0); }
  }

  @Test void aJsonAnswerWithAByteOrderMarkIsReadAsJson() throws Exception {
    assertEquals(7, readAsJson("\uFEFF{\"id\":7}").path("id").asInt());
  }

  @Test void anAnswerOfSeveralJsonValuesIsKeptWhole() throws Exception {
    assertEquals("{\"id\":1}\n{\"id\":2}\n", readAsJson("{\"id\":1}\n{\"id\":2}\n").textValue());
    assertEquals(1, readAsJson("{\"id\":1}\n\n").path("id").asInt());
  }

  @Test void aBulkPreviewSaysWhatItIsMissing() throws Exception {
    for (String q : new String[] {"", "?action=retry_failed", "?workflow=w"}) {
      HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/admin/bulk" + q)).header("Authorization", "Bearer s3cret").build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(400, r.statusCode(), q);
      assertTrue(r.body().contains("say what to count"), r.body());
    }
  }
}
