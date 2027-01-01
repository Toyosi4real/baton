package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Where http steps may call. Every server here is one the test starts on 127.0.0.1, and no name is looked up for real. */
class ReachTest {
  @TempDir Path dir;
  private HttpServer server;
  private int port;
  private final List<String> calls = new CopyOnWriteArrayList<>();     // method and path
  private final List<Headers> headers = new CopyOnWriteArrayList<>();
  private volatile String location;                                    // where /away sends a call on to
  private volatile int redirect = 302;

  @BeforeEach void up() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    port = server.getAddress().getPort();
    server.createContext("/", x -> {
      calls.add(x.getRequestMethod() + " " + x.getRequestURI() + " " + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      headers.add(x.getRequestHeaders());
      boolean away = x.getRequestURI().getPath().equals("/away");
      if (away) x.getResponseHeaders().set("Location", location);
      byte[] b = "hello".getBytes(StandardCharsets.UTF_8);
      x.sendResponseHeaders(away ? redirect : 200, b.length);
      try (OutputStream out = x.getResponseBody()) { out.write(b); }
    });
    server.start();
  }

  @AfterEach void down() { server.stop(0); }

  /** Names and the addresses they lead to. */
  private static Reach names(Map<String, String> known) {
    return new Reach(asked -> {
      String name = asked.toLowerCase(java.util.Locale.ROOT);
      if (!known.containsKey(name)) throw new UnknownHostException(name);
      String[] at = known.get(name).split(" ");
      InetAddress[] out = new InetAddress[at.length];
      for (int i = 0; i < at.length; i++) out[i] = InetAddress.getByName(at[i]);
      return out;
    });
  }

  private static JsonNode workflow(String url) {
    return Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"call\",\"type\":\"http\",\"retry\":{\"max_attempts\":3,\"backoff_ms\":10},\"params\":{\"url\":\"" + url + "\"}}]}");
  }

  private static String refusal(Reach reach, String host) {
    return assertThrows(Reach.Refused.class, () -> reach.check(host, 80), host).getMessage();
  }

  private static JsonNode finished(Engine e, String id) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (e.run(id).get("status").asText().equals("RUNNING") && System.currentTimeMillis() < deadline) Thread.sleep(10);
    return e.run(id);
  }

  private static JsonNode run(Engine e, String input) throws InterruptedException {
    return finished(e, e.start("w", Json.parse(input), null).run().get("id").asText());
  }

  private static ObjectNode url(String url) { return Json.obj().put("url", url); }

  private static JsonNode call(Reach reach, ObjectNode params) throws Exception { return new Steps.Http(reach).run(new Steps.Ctx("r", "s", 1, params)); }

  @Test void internalAddressesAreClosedAndPublicOnesOpen() throws Exception {
    Reach reach = names(Map.of());
    for (String closed : new String[] {"127.0.0.1", "127.9.9.9", "0.0.0.0", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "100.64.0.1", "169.254.169.254",
        "224.0.0.1", "255.255.255.255", "[::1]", "[::]", "[fe80::1]", "[fc00::1]", "[fd12:3456::1]", "[ff02::1]",
        // IPv6 ways of writing an IPv4 address
        "[::ffff:127.0.0.1]", "[::ffff:a00:1]", "[::127.0.0.1]", "[64:ff9b::10.0.0.1]", "[2002:7f00:1::]"})
      refusal(reach, closed);
    for (String open : new String[] {"8.8.8.8", "172.15.0.1", "172.32.0.1", "192.167.1.1", "100.128.0.1", "169.253.1.1", "[2606:4700::1111]", "[64:ff9b::8.8.8.8]", "[2002:808:808::]"})
      reach.check(open, 80);
    assertEquals("an http step may not call '169.254.169.254', which is link-local; to allow it, start the server with --allow-http 169.254.169.254", refusal(reach, "169.254.169.254"));
  }

  @Test void whatCountsIsWhereANameLeads() throws Exception {
    Reach reach = names(Map.of("public.example", "93.184.215.14", "inside.example", "10.0.0.5", "both.example", "93.184.215.14 10.0.0.5"));
    assertEquals("93.184.215.14", reach.check("public.example", 443).getHostAddress());
    String why = refusal(reach, "inside.example");
    assertEquals("an http step may not call 'inside.example', which is a name for an address in a private network; to allow it, start the server with --allow-http inside.example", why);
    refusal(reach, "both.example");   // which of the two would be called is down to chance
    assertThrows(UnknownHostException.class, () -> reach.check("nowhere.example", 80));
  }

  @Test void theListOpensNamesAddressesAndRanges() throws Exception {
    Map<String, String> known = Map.of("orders.internal", "10.0.0.5", "a.b.internal", "10.0.0.6", "internal", "10.0.0.7", "evilinternal", "10.0.0.8");
    Reach byName = names(known).allow("Orders.Internal");
    byName.check("orders.internal", 80);
    byName.check("ORDERS.internal", 8443);
    refusal(byName, "10.0.0.5");   // the name was opened, not every way to the same address
    refusal(byName, "a.b.internal");

    Reach under = names(known).allow("*.internal");
    under.check("orders.internal", 80);
    under.check("a.b.internal", 80);
    refusal(under, "internal");
    refusal(under, "evilinternal");

    Reach range = names(known).allow("10.0.0.0/29").allow("fd00::/8");
    for (String open : new String[] {"10.0.0.7", "orders.internal", "[fd00::1]"}) range.check(open, 80);
    refusal(range, "10.0.0.8");
    refusal(range, "[fc00::1]");

    Reach onePort = names(known).allow("10.0.0.5:8080").allow("[::1]:9000").allow("internal:81");
    onePort.check("10.0.0.5", 8080);
    onePort.check("orders.internal", 8080);
    onePort.check("[::1]", 9000);
    onePort.check("internal", 81);
    for (String host : new String[] {"10.0.0.5", "[::1]", "internal"}) refusal(onePort, host);   // on port 80

    for (String bad : new String[] {"", " ", "http://x", "10.0.0.0/33", "10.0.0/8", "x/8", "10.0.0.5:0", "10.0.0.5:99999", "300.1.1.1", "10.0.0", "*", "a b", "[::1", "::g", "-x", "x:y"})
      assertThrows(IllegalArgumentException.class, () -> new Reach().allow(bad), bad);
  }

  @Test void aWorkflowThatCallsAnInternalAddressIsRefusedWhenSaved() throws Exception {
    Map<String, String> known = Map.of("inside.example", "192.168.0.9", "public.example", "93.184.215.14");
    try (Engine e = new Engine(null, 4, 100, null, names(known))) {
      for (String url : new String[] {"http://127.0.0.1:" + port + "/", "https://10.0.0.5/x", "http://[::1]/", "http://inside.example/orders", "http://bob:pw@127.0.0.1/",
          // The rest of the URL is still to be filled in, but the host is already certain.
          "http://127.0.0.1/orders/{{input.id}}", "http://inside.example:{{input.port}}/", "http://{{input.user}}@127.0.0.1/", "http://169.254.169.254?{{input.q}}"}) {
        for (boolean saving : new boolean[] {true, false}) {
          String why = assertThrows(Defs.Invalid.class, () -> { if (saving) e.saveWorkflow(workflow(url)); else e.validate(workflow(url)); }, url).getMessage();
          assertTrue(why.startsWith("step 'call': an http step may not call '"), why);
        }
      }
      String undo = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",\"undo\":{\"type\":\"http\",\"params\":{\"url\":\"http://127.0.0.1/\"}}}]}";
      assertTrue(assertThrows(Defs.Invalid.class, () -> e.saveWorkflow(Json.parse(undo))).getMessage().startsWith("step 'a': undo: an http step may not call '127.0.0.1'"));
      assertFalse(e.hasWorkflow("w"));
      // Public, not known yet, or only known when it runs.
      for (String url : new String[] {"https://public.example/", "http://later.example/", "http://{{input.host}}/", "http://{{input.name}}.example/", "{{input.url}}"}) e.saveWorkflow(workflow(url));
    }
    assertEquals(0, calls.size());
  }

  @Test void aWorkflowThatCallsAnInternalAddressIsRefusedWhenRun() throws Exception {
    Map<String, String> known = new java.util.concurrent.ConcurrentHashMap<>(Map.of("inside.example", "127.0.0.1"));
    try (Engine e = new Engine(null, 4, 100, null, names(known))) {
      e.saveWorkflow(workflow("{{input.url}}"));
      for (String url : new String[] {"http://127.0.0.1:" + port + "/", "http://inside.example:" + port + "/", "http://[::ffff:127.0.0.1]:" + port + "/"}) {
        JsonNode r = run(e, "{\"url\":\"" + url + "\"}");
        assertEquals("FAILED", r.get("status").asText());
        assertTrue(r.get("error").asText().startsWith("step 'call' failed: an http step may not call '"), r.get("error").asText());
        assertEquals(1, r.get("steps").get(0).get("attempts").size(), "trying again would not help");
      }
      // A name that led nowhere, or somewhere public, when the workflow was saved.
      e.saveWorkflow(workflow("http://moved.example:" + port + "/"));
      known.put("moved.example", "127.0.0.1");
      assertTrue(run(e, "{}").get("error").asText().contains("may not call 'moved.example', which is a name for an address on this machine"));
    }
    assertEquals(0, calls.size(), "nothing was sent");
  }

  @Test void aWorkflowSavedWhileItWasAllowedIsRefusedOnceItIsNot() throws Exception {
    String at = "http://127.0.0.1:" + port + "/";
    try (Engine e = new Engine(dir, 4, 100, null, Reach.allowing("127.0.0.1:" + port))) {
      e.saveWorkflow(workflow(at));
      assertEquals("COMPLETED", run(e, "{}").get("status").asText());
    }
    try (Engine e = new Engine(dir, 4, 100, null)) {
      assertTrue(run(e, "{}").get("error").asText().contains("an http step may not call '127.0.0.1'"));
    }
    assertEquals(1, calls.size());
  }

  /** Looked up a second time, the name could lead somewhere that was never checked. */
  @Test void theCallGoesToTheAddressThatWasChecked() throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    // The name exists only for this lookup, so the call could not arrive if anything else were asked for it.
    Reach reach = new Reach(name -> {
      lookups.incrementAndGet();
      return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
    }).allow("orders.invalid");
    JsonNode out = call(reach, url("http://orders.invalid:" + port + "/a%20b?q=1%262"));
    assertEquals("hello", out.get("body").asText());
    assertEquals(1, lookups.get());
    assertEquals(List.of("GET /a%20b?q=1%262 "), calls);
    assertEquals(List.of("orders.invalid:" + port), headers.get(0).get("Host"));
    // That is the engine's own use of the header; a workflow still may not set it.
    ObjectNode own = url("http://orders.invalid:" + port + "/");
    own.putObject("headers").put("Host", "other.example");
    assertTrue(assertThrows(Steps.Fatal.class, () -> call(reach, own)).getMessage().startsWith("the header 'Host' cannot be set on an http step"));
  }

  @Test void aRedirectIsCheckedLikeAnyOtherCall() throws Exception {
    Reach reach = names(Map.of("open.example", "127.0.0.1", "inside.example", "127.0.0.1")).allow("open.example");
    String start = "http://open.example:" + port + "/away";
    for (String to : new String[] {"http://inside.example:" + port + "/", "http://127.0.0.1:" + port + "/", "http://169.254.169.254/latest/meta-data/"}) {
      location = to;
      String why = assertThrows(Steps.Fatal.class, () -> call(reach, url(start))).getMessage();
      assertTrue(why.startsWith("redirected: an http step may not call '"), why);
    }
    assertEquals(3, calls.size(), "only the first server was called");
    location = "ftp://open.example/";
    assertTrue(assertThrows(Steps.Fatal.class, () -> call(reach, url(start))).getMessage().contains("sends the call on to somewhere that is not an http or https URL"));
  }

  @Test void redirectsThatAreAllowedAreFollowedAsBefore() throws Exception {
    Reach reach = names(Map.of("open.example", "127.0.0.1", "other.example", "127.0.0.1")).allow("*.example");
    ObjectNode p = url("http://open.example:" + port + "/away").put("method", "POST").put("body", "text");
    p.putObject("headers").put("Authorization", "Bearer t").put("X-Tenant", "a");
    location = "/there";
    assertEquals("hello", call(reach, p).get("body").asText());
    assertEquals("GET /there ", calls.get(1), "a POST answered with 302 goes on as a GET, as in a browser");
    assertNull(headers.get(1).getFirst("Content-Type"));
    assertEquals("Bearer t", headers.get(1).getFirst("Authorization"));
    redirect = 307;
    location = "http://other.example:" + port + "/there";
    call(reach, p);
    assertEquals("POST /there text", calls.get(3), "a 307 repeats the call as it was");
    assertNull(headers.get(3).getFirst("Authorization"), "the credentials were meant for the first server");
    assertEquals("a", headers.get(3).getFirst("X-Tenant"));
    location = "/away";
    int before = calls.size();
    assertTrue(assertThrows(Steps.Fatal.class, () -> call(reach, p)).getMessage().startsWith("HTTP 307 from open.example:" + port));
    assertEquals(before + 6, calls.size(), "a server that sends the call round in a circle is given up on");
  }
}
