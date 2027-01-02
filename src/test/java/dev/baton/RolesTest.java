package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What a key may do: read, operate or admin. */
class RolesTest {
  @TempDir Path dir;
  private final HttpClient http = HttpClient.newHttpClient();
  private String base;

  private record Res(int status, JsonNode body) { String error() { return body.get("error").asText(); } }

  private Res call(String method, String path, String body, String key) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
    if (key != null) b.header("Authorization", "Bearer " + key);
    b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Res(r.statusCode(), r.headers().firstValue("Content-Type").orElse("").equals("application/json") && !r.body().isEmpty() ? Json.parse(r.body()) : null);
  }

  private Api open(Engine engine, String startUpKey) throws Exception {
    Api api = new Api(engine, "127.0.0.1", 0, startUpKey, false, "test");
    base = "http://127.0.0.1:" + api.port();
    return api;
  }

  private String make(String name, String role, String by) throws Exception {
    Res r = call("POST", "/api/admin/keys", "{\"name\":\"" + name + "\",\"role\":\"" + role + "\"}", by);
    assertEquals(201, r.status(), String.valueOf(r.body()));
    assertEquals(role, r.body().get("role").asText());
    return r.body().get("key").asText();
  }

  private static final String HELD = "{\"name\":\"held\",\"steps\":[{\"id\":\"ask\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"}}]}";

  @Test void aReadKeySeesRunsAndIsRefusedWhenItTriesToStartOrCancelOne() throws Exception {
    try (Engine engine = new Engine(null, 8, 100, null); Api api = open(engine, null)) {
      String admin = make("ops", "admin", null), read = make("dashboard", "read", admin), operate = make("on call", "operate", admin);
      assertEquals(201, call("POST", "/api/workflows", HELD, admin).status());
      String run = call("POST", "/api/workflows/held/runs", "{\"input\":{\"n\":1}}", operate).body().get("id").asText();

      assertEquals(1, call("GET", "/api/runs", null, read).body().get("runs").size());
      assertEquals(1, call("GET", "/api/runs/" + run, null, read).body().get("input").get("n").asInt());
      Res start = call("POST", "/api/workflows/held/runs", "{}", read);
      assertEquals(403, start.status());
      assertEquals("this call needs a key with the role operate or admin, and the key 'dashboard' has the role read", start.error());
      assertEquals(403, call("POST", "/api/runs/" + run + "/cancel", null, read).status());
      assertEquals(403, call("POST", "/api/runs/" + run + "/signal", "{\"name\":\"go\"}", read).status());
      assertEquals(1, engine.listRuns(null, null, null, 10).get("runs").size(), "nothing was started");
      assertEquals("RUNNING", engine.run(run).get("status").asText(), "and nothing cancelled");

      assertEquals(200, call("POST", "/api/runs/" + run + "/cancel", null, operate).status());
      assertEquals("CANCELLED", engine.run(run).get("status").asText());
    }
  }

  @Test void everyRouteAsksForItsRole() throws Exception {
    String[][] routes = {
        {"read", "GET", "/api/me"}, {"read", "GET", "/api/stats"}, {"read", "GET", "/api/metrics"}, {"read", "HEAD", "/api/events"},
        {"read", "GET", "/api/workflows"}, {"read", "GET", "/api/workflows/nope"}, {"read", "GET", "/api/runs"}, {"read", "HEAD", "/api/runs"}, {"read", "GET", "/api/runs/nope"},
        {"operate", "POST", "/api/workflows/nope/runs"}, {"operate", "POST", "/api/runs/nope/signal"}, {"operate", "POST", "/api/runs/nope/cancel"},
        {"operate", "POST", "/api/runs/nope/retry"}, {"operate", "POST", "/api/runs/nope/compensate"},
        {"admin", "POST", "/api/workflows"}, {"admin", "POST", "/api/workflows/validate"}, {"admin", "DELETE", "/api/workflows/nope"},
        {"admin", "GET", "/api/admin"}, {"admin", "HEAD", "/api/admin"}, {"admin", "GET", "/api/admin/keys"}, {"admin", "POST", "/api/admin/keys"}, {"admin", "DELETE", "/api/admin/keys/nope"},
        {"admin", "GET", "/api/admin/audit"}, {"admin", "GET", "/api/admin/limits"}, {"admin", "POST", "/api/admin/limits"}, {"admin", "POST", "/api/admin/compact"},
        {"admin", "GET", "/api/admin/retention"}, {"admin", "POST", "/api/admin/retention"}, {"admin", "GET", "/api/admin/bulk"}, {"admin", "POST", "/api/admin/bulk"},
        {"admin", "POST", "/api/admin/workflows/nope/pause"}, {"admin", "POST", "/api/admin/workflows/nope/resume"},
        {"admin", "GET", "/api/admin/journal"}, {"admin", "GET", "/api/admin/journal/copy"}, {"admin", "POST", "/api/admin/step-down"}, {"admin", "POST", "/api/admin/promote"}, {"admin", "DELETE", "/api/admin/standby"},
        {"admin", "POST", "/api/admin/engine/pause"}, {"admin", "POST", "/api/admin/engine/resume"}};
    try (Engine engine = new Engine(null, 8, 100, null); Api api = open(engine, "start-up")) {
      for (Engine.Role has : Engine.Role.values()) {
        String key = make(has.word(), has.word(), "start-up");
        assertEquals(has.word(), call("GET", "/api/me", null, key).body().get("role").asText());
        for (String[] r : routes) {
          int status = call(r[1], r[2], r[1].equals("POST") ? "{}" : null, key).status();
          boolean may = has.covers(Engine.Role.of(r[0]));
          assertEquals(!may, status == 403, has + " " + r[1] + " " + r[2] + " answered " + status);
          assertFalse(status == 401 || status == 405 || status >= 500, r[1] + " " + r[2] + " answered " + status);
        }
        // What is not there is said to be not there, whatever the key may do.
        assertEquals(404, call("POST", "/api/nope", "{}", key).status());
        assertEquals(405, call("DELETE", "/api/runs", null, key).status());
      }
      assertEquals("the start-up key", call("GET", "/api/me", null, "start-up").body().get("name").asText());
      assertEquals("admin", call("GET", "/api/me", null, "start-up").body().get("role").asText());
      assertEquals(401, call("GET", "/api/me", null, null).status());
    }
  }

  @Test void nobodyIsLockedOut() throws Exception {
    try (Engine engine = new Engine(null, 8, 100, null); Api api = open(engine, null)) {
      assertEquals("admin", call("GET", "/api/me", null, null).body().get("role").asText(), "with no key at all everything is open, as it was");
      Res first = call("POST", "/api/admin/keys", "{\"name\":\"dashboard\",\"role\":\"read\"}", null);
      assertEquals(409, first.status());
      assertTrue(first.error().contains("the first key has to have the role admin"), first.error());
      assertFalse(engine.hasKeys());

      String admin = make("ops", "admin", null);
      make("dashboard", "read", admin);
      String opsId = engine.keys().get(0).get("id").asText(), dashId = engine.keys().get(1).get("id").asText();
      Res last = call("DELETE", "/api/admin/keys/" + opsId, null, admin);
      assertEquals(409, last.status());
      assertTrue(last.error().contains("'ops' is the last key with the role admin"), last.error());
      assertEquals(200, call("DELETE", "/api/admin/keys/" + dashId, null, admin).status());
      assertEquals(200, call("DELETE", "/api/admin/keys/" + opsId, null, admin).status(), "the last key of all may go, which opens the server again");
    }
    // With a start-up key there is always someone who can make another.
    try (Engine engine = new Engine(null, 8, 100, null); Api api = open(engine, "start-up")) {
      make("dashboard", "read", "start-up");
      make("ops", "admin", "start-up");
      assertEquals(200, call("DELETE", "/api/admin/keys/" + engine.keys().get(1).get("id").asText(), null, "start-up").status());
    }
  }

  @Test void aRoleIsAskedForByItsNameAndIsAdminWhenLeftOut() throws Exception {
    try (Engine engine = new Engine(null, 8, 100, null); Api api = open(engine, "start-up")) {
      for (String bad : new String[] {"\"Read\"", "\"reader\"", "\"\"", "null", "1"}) {
        Res r = call("POST", "/api/admin/keys", "{\"name\":\"x\",\"role\":" + bad + "}", "start-up");
        assertEquals(400, r.status(), bad);
        assertEquals("'role' must be \"read\", \"operate\" or \"admin\"", r.error());
      }
      assertEquals("admin", call("POST", "/api/admin/keys", "{\"name\":\"x\"}", "start-up").body().get("role").asText());
      assertEquals("Created the access key 'x' with the role admin", engine.audit(1).get(0).get("text").asText());
    }
  }

  @Test void aRoleSurvivesARestartAndCompactionAndOlderKeysKeepWhatTheyCould() throws Exception {
    String read, old;
    try (Engine e = new Engine(dir, 8, 100, null)) {
      old = e.createKey("old", "ada").get("key").asText();
      read = e.createKey("dashboard", Engine.Role.READ, false, "ada").get("key").asText();
      assertThrows(Engine.Conflict.class, () -> e.revokeKey(e.keys().get(0).get("id").asText(), "ada"));
    }
    // The first key as it was written before there were roles.
    Path file = dir.resolve("journal.log"), before = dir.resolve("before");
    Files.createDirectories(before);
    try (Journal out = Journal.open(before.resolve("journal.log"), b -> { });
         Journal in = Journal.open(file, b -> out.append(new String(b, StandardCharsets.UTF_8).replace(",\"role\":\"admin\"", "").getBytes(StandardCharsets.UTF_8)))) {
      assertTrue(out.size() > 0 && out.size() < in.size());
    }
    for (int i = 0; i < 2; i++) {
      try (Engine e = new Engine(before, 8, 100, null)) {
        assertEquals(new Engine.Holder("old", Engine.Role.ADMIN), e.holder(old));
        assertEquals(new Engine.Holder("dashboard", Engine.Role.READ), e.holder(read));
        e.compact();
      }
    }
  }
}
