package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A server started without --key: open until the first access key is made, and open again when the last is revoked. */
class AccessKeyApiTest {
  @TempDir Path dir;
  private final HttpClient http = HttpClient.newHttpClient();
  private String base;

  private record Res(int status, JsonNode body) {}

  private Res call(String method, String path, String body, String key) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
    if (key != null) b.header("Authorization", "Bearer " + key);
    b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Res(r.statusCode(), r.body().isEmpty() ? null : Json.parse(r.body()));
  }

  @Test void theApiAsksForAKeyOnceOneExistsAndStillDoesAfterARestart() throws Exception {
    String first, second, firstId, secondId;
    try (Engine engine = new Engine(dir, 8, 100, null); Api api = new Api(engine, "127.0.0.1", 0, null, false, "test")) {
      base = "http://127.0.0.1:" + api.port();
      assertFalse(call("GET", "/api/meta", null, null).body().get("needs_key").asBoolean());
      assertEquals(200, call("GET", "/api/runs", null, null).status());
      JsonNode open = call("GET", "/api/admin", null, null).body();
      assertFalse(open.get("access").get("key_required").asBoolean());
      assertEquals("no key", open.get("access").get("you").asText());

      assertEquals(400, call("POST", "/api/admin/keys", "{}", null).status());
      assertEquals(400, call("POST", "/api/admin/keys", "{\"name\":\"\"}", null).status());
      Res made = call("POST", "/api/admin/keys", "{\"name\":\"ops\"}", null);
      assertEquals(201, made.status());
      first = made.body().get("key").asText();
      firstId = made.body().get("id").asText();

      // From this moment every call needs a key, the calls that manage keys included.
      assertTrue(call("GET", "/api/meta", null, null).body().get("needs_key").asBoolean());
      Res refused = call("GET", "/api/runs", null, null);
      assertEquals(401, refused.status());
      assertTrue(refused.body().get("error").asText().contains("Authorization: Bearer"));
      assertEquals(401, call("GET", "/api/runs", null, "baton_" + "A".repeat(43)).status());
      assertEquals(401, call("POST", "/api/admin/keys", "{\"name\":\"sneak\"}", null).status());
      assertEquals(401, call("GET", "/api/admin/keys", null, null).status());
      assertEquals(401, call("DELETE", "/api/admin/keys/" + firstId, null, null).status());
      assertEquals(401, call("GET", "/api/events", null, null).status());
      assertEquals(200, call("GET", "/api/runs", null, first).status());

      Res again = call("POST", "/api/admin/keys", "{\"name\":\"ops\"}", first);
      assertEquals(409, again.status());
      Res other = call("POST", "/api/admin/keys", "{\"name\":\"dashboard\"}", first);
      second = other.body().get("key").asText();
      secondId = other.body().get("id").asText();
      JsonNode keys = call("GET", "/api/admin/keys", null, second).body();
      assertTrue(keys.get("key_required").asBoolean());
      assertEquals(2, keys.get("keys").size());
      assertFalse(keys.toString().contains(first) || keys.toString().contains(second) || keys.toString().contains("hash"));
      assertEquals("ops", call("GET", "/api/admin", null, second).body().get("audit").get(0).get("by").asText());
    }
    try (Engine engine = new Engine(dir, 8, 100, null); Api api = new Api(engine, "127.0.0.1", 0, null, false, "test")) {
      base = "http://127.0.0.1:" + api.port();
      assertTrue(call("GET", "/api/meta", null, null).body().get("needs_key").asBoolean(), "the key must still be needed after a restart");
      assertEquals(401, call("GET", "/api/runs", null, null).status());
      assertEquals(200, call("GET", "/api/runs", null, first).status());
      assertEquals(200, call("GET", "/api/runs", null, second).status());

      assertEquals(404, call("DELETE", "/api/admin/keys/key_nope", null, second).status());
      assertEquals(1, call("DELETE", "/api/admin/keys/" + firstId, null, second).body().get("keys_left").asInt());
      assertEquals(401, call("GET", "/api/runs", null, first).status());
      assertEquals(200, call("GET", "/api/runs", null, second).status());
      // Revoking the last key, here the one making the call, opens the API again.
      assertEquals(0, call("DELETE", "/api/admin/keys/" + secondId, null, second).body().get("keys_left").asInt());
      assertFalse(call("GET", "/api/meta", null, null).body().get("needs_key").asBoolean());
      assertEquals(200, call("GET", "/api/runs", null, null).status());
    }
    try (Engine engine = new Engine(dir, 8, 100, null); Api api = new Api(engine, "127.0.0.1", 0, null, false, "test")) {
      base = "http://127.0.0.1:" + api.port();
      assertEquals(200, call("GET", "/api/runs", null, null).status());
      assertEquals(4, call("GET", "/api/admin/audit", null, null).body().get("audit").size());
    }
  }

  @Test void anEventStreamOpenedWithAKeyEndsWhenTheKeyIsRevoked() throws Exception {
    try (Engine engine = new Engine(null, 8, 100, null); Api api = new Api(engine, "127.0.0.1", 0, null, false, "test")) {
      base = "http://127.0.0.1:" + api.port();
      JsonNode watcher = call("POST", "/api/admin/keys", "{\"name\":\"watcher\"}", null).body();
      String admin = call("POST", "/api/admin/keys", "{\"name\":\"admin\"}", watcher.get("key").asText()).body().get("key").asText();
      HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/events")).header("Authorization", "Bearer " + watcher.get("key").asText()).build();
      HttpResponse<java.io.InputStream> stream = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
      assertEquals(200, stream.statusCode());
      assertEquals(200, call("DELETE", "/api/admin/keys/" + watcher.get("id").asText(), null, admin).status());
      java.util.concurrent.CompletableFuture<Integer> rest = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
        try (java.io.InputStream in = stream.body()) { return in.readAllBytes().length; } catch (java.io.IOException e) { return -1; }
      });
      assertTrue(rest.get(5, java.util.concurrent.TimeUnit.SECONDS) > 0, "the stream should say something changed and then end");
    }
  }
}
