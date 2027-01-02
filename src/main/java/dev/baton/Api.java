package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

/** The HTTP API and the console's files. */
public final class Api implements AutoCloseable {
  private static final int MAX_BODY = 1 << 20;

  private static final class TooLarge extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private final Engine engine;
  private final HttpServer server;
  private final String key;
  private final String host;
  private final boolean demo;
  private final String version;
  private volatile boolean stopping;
  private volatile boolean leaving;   // the engine is finishing its steps: only its standby is still served

  public Api(Engine engine, String host, int port, String key, boolean demo, String version) throws IOException {
    this.engine = engine;
    this.key = key;
    this.host = host;
    this.demo = demo;
    this.version = version;
    server = HttpServer.create(new InetSocketAddress(host, port), 128);
    server.createContext("/", this::handle);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
  }

  public int port() { return server.getAddress().getPort(); }

  /** Answers 503 to everybody from now on, except to the standby, which still has to get what the last steps did. */
  public void leave() { leaving = true; }

  @Override public void close() {
    stopping = true;
    server.stop(0);
  }

  private void handle(HttpExchange x) {
    try (x) {
      String path = x.getRequestURI().getPath();
      try {
        if (!path.startsWith("/api/")) { serveFile(x, path); return; }
        if (leaving && !path.startsWith("/api/admin/journal")) throw new Engine.Closed();
        // On every answer, so that the console notices a change of place whichever page it is on.
        if (engine.standingNow() != Engine.Standing.PRIMARY) x.getResponseHeaders().set("Baton-Standing", engine.standingNow().word());
        if (path.equals("/api/meta")) {
          json(x, 200, Json.obj().put("name", "baton").put("version", version).put("needs_key", key != null || engine.hasKeys()).put("demo", demo));
          return;
        }
        if (path.equals("/api/health")) {
          String m = x.getRequestMethod();
          if (!m.equals("GET") && !m.equals("HEAD")) { noSuch(x, new String[] {"health"}); return; }
          // Whoever asks may have no key, so it says what is wrong but not the system's own message about it.
          String wrong = engine.trouble();
          Engine.Standing st = engine.standingNow();
          json(x, wrong == null ? 200 : 503, wrong == null ? Json.obj().put("status", "ok") : Json.obj().put("status", st == Engine.Standing.PRIMARY ? "failing" : st.word()).put("error", wrong));
          return;
        }
        Engine.Holder caller = caller(x);
        if (caller == null) {
          x.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"baton\"");
          json(x, 401, error("this server needs a key: send 'Authorization: Bearer <key>'"));
          return;
        }
        String who = caller.name();
        if (who.equals(NO_KEY) && !ownName(x)) {
          json(x, 403, error("this request was addressed to '" + x.getRequestHeaders().getFirst("Host") + "', which is not a name this server goes by, "
              + "and it asks for no key, so it was refused; use its IP address or localhost, or create an access key, after which any name is accepted"));
          return;
        }
        if (who.equals(NO_KEY) && fromAnotherSite(x)) {
          json(x, 403, error("this request was sent by a page on another site (" + x.getRequestHeaders().getFirst("Origin")
              + "), and this server asks for no key, so it was refused; use the console at this address, or create an access key and send it"));
          return;
        }
        String[] p = path.substring(5).split("/");
        if (p.length == 0) p = new String[] {""};   // nothing but slashes after /api/, which split() makes into no parts at all
        // Nothing gets past here but the paths and methods allow() lists, so none can be added below without a role.
        String allowed = allow(p);
        if (allowed == null || !List.of(allowed.split(", ")).contains(x.getRequestMethod())) { noSuch(x, p); return; }
        Engine.Role needed = needed(x.getRequestMethod(), p);
        if (!caller.role().covers(needed)) {
          json(x, 403, error("this call needs a key with the role " + needed.word() + (needed == Engine.Role.ADMIN ? "" : " or admin") + ", and the key '" + who + "' has the role " + caller.role().word()));
          return;
        }
        if (p[0].equals("me")) {
          json(x, 200, Json.obj().put("name", who).put("role", caller.role().word()).put("key_required", key != null || engine.hasKeys()));
          return;
        }
        // Said before anything about the call itself: a standby is not the one to say that a run does not exist.
        if (changes(x.getRequestMethod(), p)) engine.needPrimary();
        if (p[0].equals("admin")) admin(x, p, who); else route(x, p, who);
      } catch (Engine.NotFound e) {
        json(x, 404, error(e.getMessage()));
      } catch (Engine.Conflict e) {
        json(x, 409, error(e.getMessage()));
      } catch (Engine.NotPrimary e) {
        json(x, 503, error(e.getMessage()));
      } catch (Engine.NeedsCopy e) {
        json(x, 410, e.body);
      } catch (Engine.Closed e) {
        json(x, 503, error("the engine is shutting down, so nothing was changed"));
      } catch (java.io.UncheckedIOException e) {
        json(x, 503, error(e instanceof Engine.JournalDown ? e.getMessage() : "the journal could not be rewritten, and is as it was: " + e.getCause()));
      } catch (TooLarge e) {
        json(x, 413, error("the request body is larger than 1 MB"));
      } catch (IllegalArgumentException e) {
        json(x, 400, error(e.getMessage()));
      } catch (IOException e) {
        // the client went away
      } catch (RuntimeException e) {
        System.err.println("baton: " + x.getRequestMethod() + " " + path + " failed: " + e);
        json(x, 500, error("internal error"));
      }
    } catch (IOException ignored) {
      // nothing left to tell a client that has gone
    }
  }

  private void route(HttpExchange x, String[] p, String who) throws IOException {
    // HEAD is GET without the body, which send() leaves out; a monitor that probes with it should not be told 404.
    String m = x.getRequestMethod().equals("HEAD") ? "GET" : x.getRequestMethod();
    Map<String, String> q = query(x);
    if (p.length == 1 && p[0].equals("stats") && m.equals("GET")) { json(x, 200, engine.stats()); return; }
    if (p.length == 1 && p[0].equals("metrics") && m.equals("GET")) {
      x.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
      x.getResponseHeaders().set("Cache-Control", "no-store");
      send(x, 200, metrics().getBytes(StandardCharsets.UTF_8));
      return;
    }
    if (p.length == 1 && p[0].equals("events") && m.equals("GET")) {
      if (x.getRequestMethod().equals("HEAD")) { x.getResponseHeaders().set("Content-Type", "text/event-stream"); x.sendResponseHeaders(200, -1); return; }
      events(x);
      return;
    }
    if (p[0].equals("workflows")) {
      if (p.length == 1 && m.equals("GET")) { json(x, 200, engine.workflows()); return; }
      if (p.length == 1 && m.equals("POST")) { json(x, 201, engine.saveWorkflow(body(x))); return; }
      if (p.length == 2 && p[1].equals("validate") && m.equals("POST")) {
        json(x, 200, Json.obj().put("valid", true).set("workflow", engine.validate(body(x))));
        return;
      }
      if (p.length == 2 && m.equals("GET")) {
        json(x, 200, engine.workflow(p[1], q.containsKey("version") ? number(q, "version", 0, 1, Integer.MAX_VALUE) : null));
        return;
      }
      if (p.length == 2 && m.equals("DELETE") && !p[1].equals("validate")) { json(x, 200, engine.deleteWorkflow(p[1], who)); return; }
      if (p.length == 3 && p[2].equals("runs") && m.equals("POST")) {
        JsonNode b = optionalBody(x);
        if (!b.isObject()) throw new IllegalArgumentException("send an object such as {\"input\": {...}}");
        only(b, "input", "key");
        JsonNode k = b.get("key");
        if (k != null && !k.isNull() && !k.isTextual()) throw new IllegalArgumentException("'key' must be text");
        Engine.Started s = engine.start(p[1], b.get("input"), k == null || k.isNull() ? null : k.textValue());
        json(x, s.created() ? 201 : 200, s.run().put("created", s.created()));
        return;
      }
    }
    if (p[0].equals("runs")) {
      if (p.length == 1 && m.equals("GET")) {
        int limit = 100;
        if (q.containsKey("limit")) {
          try { limit = Math.max(1, Math.min(500, Integer.parseInt(q.get("limit")))); }
          catch (NumberFormatException e) { throw new IllegalArgumentException("'limit' must be a number from 1 to 500"); }
        }
        String status = q.get("status");
        if (status != null && !status.isBlank()) {
          status = status.toUpperCase(Locale.ROOT);
          for (String one : status.split(",", -1))
            if (!java.util.Set.of("RUNNING", "WAITING", "COMPLETED", "FAILED", "CANCELLED", "COMPENSATING", "COMPENSATED", "COMPENSATION_FAILED").contains(one))
              throw new IllegalArgumentException("'status' must be running, waiting, completed, failed, cancelled, compensating, compensated or compensation_failed, or several of them separated by commas");
        }
        json(x, 200, engine.listRuns(status, q.get("workflow"), q.get("q"), limit, number(q, "offset", 0, 0, 10_000_000)));
        return;
      }
      if (p.length == 2 && m.equals("GET")) { json(x, 200, engine.run(p[1])); return; }
      if (p.length == 3 && m.equals("POST")) {
        switch (p[2]) {
          case "cancel" -> {
            JsonNode b = optionalBody(x);
            JsonNode undo = b.isObject() ? b.get("undo") : null;
            if (!b.isObject() || (undo != null && !undo.isNull() && !undo.isBoolean()))
              throw new IllegalArgumentException("send nothing, or {\"undo\": true} or {\"undo\": false}");
            only(b, "undo");
            json(x, 200, engine.cancel(p[1], undo == null || undo.isNull() ? null : undo.booleanValue()));
            return;
          }
          case "compensate" -> { json(x, 200, engine.compensate(p[1])); return; }
          case "retry" -> { json(x, 200, engine.retry(p[1])); return; }
          case "signal" -> {
            JsonNode b = body(x);
            if (!b.isObject() || !b.path("name").isTextual()) throw new IllegalArgumentException("send {\"name\": \"...\", \"payload\": ...}");
            only(b, "name", "payload");
            json(x, 200, engine.signal(p[1], b.get("name").textValue(), b.get("payload")));
            return;
          }
          default -> { }
        }
      }
    }
    noSuch(x, p);
  }

  /**
   * The engine's numbers in the text format Prometheus and its relatives scrape. Run counts are of the runs the
   * engine remembers, so they fall when old runs are forgotten: they are gauges, not counters.
   */
  private String metrics() {
    JsonNode st = engine.stats(), t = st.get("totals"), lim = engine.limits();
    StringBuilder sb = new StringBuilder();
    sb.append("# HELP baton_runs Runs the engine remembers, by status.\n# TYPE baton_runs gauge\n");
    for (String status : new String[] {"running", "completed", "failed", "cancelled", "compensating", "compensated", "compensation_failed"})
      sb.append("baton_runs{status=\"").append(status).append("\"} ").append(t.get(status).asLong()).append('\n');
    gauge(sb, "baton_runs_waiting", "Runs held up by a signal that has not come.", st.get("totals").get("waiting").asInt());
    sb.append("# HELP baton_workflow_runs Runs the engine remembers, by workflow and outcome.\n# TYPE baton_workflow_runs gauge\n");
    for (JsonNode w : st.get("workflows"))
      for (String state : new String[] {"active", "completed", "failed"})
        sb.append("baton_workflow_runs{workflow=\"").append(w.get("name").asText()).append("\",state=\"").append(state).append("\"} ").append(w.get(state).asLong()).append('\n');
    gauge(sb, "baton_steps_running", "Steps running at this moment.", lim.get("running").asLong());
    gauge(sb, "baton_steps_queued", "Steps ready to run and waiting for a place under a limit.", lim.get("queued").asLong());
    gauge(sb, "baton_steps_limit", "The most steps that may run at the same moment.", lim.get("max_steps").asLong());
    gauge(sb, "baton_step_retries", "Attempts after the first, across the runs the engine remembers.", t.get("retries").asLong());
    gauge(sb, "baton_run_duration_p50_seconds", "Typical duration of the completed runs the engine remembers.", t.get("p50_ms").asLong() / 1000.0);
    gauge(sb, "baton_run_duration_p95_seconds", "Duration that 95% of those runs did not exceed.", t.get("p95_ms").asLong() / 1000.0);
    gauge(sb, "baton_engine_paused", "1 while an administrator has the engine paused.", st.get("paused").asBoolean() ? 1 : 0);
    gauge(sb, "baton_journal_bytes", "Size of the journal file.", st.get("storage").get("journal_bytes").asLong());
    gauge(sb, "baton_journal_failing", "1 while the journal cannot be written, so nothing is recorded and no run moves on.", st.get("storage").has("journal_error") ? 1 : 0);
    gauge(sb, "baton_journal_events", "Events the engine remembers.", st.get("storage").get("events").asLong());
    JsonNode sg = st.get("standing"), other = sg.has("standby") ? sg.get("standby") : sg.get("primary");
    gauge(sb, "baton_primary", "1 if this server does the work, 0 if it is a standby, was superseded or is held.", sg.get("role").asText().equals("primary") ? 1 : 0);
    if (other != null) {
      gauge(sb, "baton_standby_connected", "1 while the primary and its standby hear from each other; said by both.", other.path("connected").asBoolean() ? 1 : 0);
      if (other.has("behind")) gauge(sb, "baton_standby_behind_events", "Events the primary has and the standby had not confirmed when they last spoke.", other.get("behind").asLong());
    }
    gauge(sb, "baton_uptime_seconds", "Time since the engine started.", st.get("uptime_ms").asLong() / 1000.0);
    return sb.toString();
  }

  private static void gauge(StringBuilder sb, String name, String help, Number value) {
    sb.append("# HELP ").append(name).append(' ').append(help).append("\n# TYPE ").append(name).append(" gauge\n").append(name).append(' ').append(value).append('\n');
  }

  /** The calls behind the console's Admin page. Each one that changes something is written to the audit trail with who made it. */
  private void admin(HttpExchange x, String[] p, String who) throws IOException {
    String m = x.getRequestMethod().equals("HEAD") ? "GET" : x.getRequestMethod();
    if (p.length == 1 && m.equals("GET")) {
      ObjectNode a = engine.admin();
      ((ObjectNode) a.get("status")).put("version", version).put("demo", demo);
      a.putObject("access").put("key_required", key != null || engine.hasKeys()).put("start_up_key", key != null).put("you", who);
      json(x, 200, a);
      return;
    }
    if (p.length == 2 && p[1].equals("keys")) {
      if (m.equals("GET")) { json(x, 200, Json.obj().put("key_required", key != null || engine.hasKeys()).set("keys", engine.keys())); return; }
      if (m.equals("POST")) {
        JsonNode b = body(x);
        if (!b.isObject() || !b.path("name").isTextual()) throw new IllegalArgumentException("send {\"name\": \"...\", \"role\": \"read\", \"operate\" or \"admin\"}: who or what the key is for, and what it may do");
        only(b, "name", "role");
        // Left out it is admin, as every key was before there were roles; a word that is not a role is never taken for one.
        JsonNode word = b.get("role");
        Engine.Role role = word == null ? Engine.Role.ADMIN : word.isTextual() ? Engine.Role.of(word.textValue()) : null;
        if (role == null) throw new IllegalArgumentException("'role' must be \"read\", \"operate\" or \"admin\"");
        json(x, 201, engine.createKey(b.get("name").textValue(), role, key != null, who));
        return;
      }
    }
    if (p.length == 3 && p[1].equals("keys") && m.equals("DELETE")) { json(x, 200, engine.revokeKey(p[2], key != null, who)); return; }
    if (p.length == 2 && p[1].equals("audit") && m.equals("GET")) {
      json(x, 200, Json.obj().set("audit", engine.audit(number(query(x), "limit", 100, 1, 2000))));
      return;
    }
    if (p.length == 3 && p[1].equals("engine") && m.equals("POST")) {
      if (p[2].equals("pause")) { json(x, 200, engine.pauseEngine(who)); return; }
      if (p[2].equals("resume")) { json(x, 200, engine.resumeEngine(who)); return; }
    }
    if (p.length == 4 && p[1].equals("workflows") && m.equals("POST")) {
      if (p[3].equals("pause")) { json(x, 200, engine.pauseWorkflow(p[2], who)); return; }
      if (p[3].equals("resume")) { json(x, 200, engine.resumeWorkflow(p[2], who)); return; }
    }
    if (p.length == 2 && p[1].equals("limits")) {
      if (m.equals("GET")) { json(x, 200, engine.limits()); return; }
      if (m.equals("POST")) {
        JsonNode b = body(x), max = b.get("max_steps"), wf = b.get("workflow");
        if (!b.isObject() || max == null || !(max.isNull() || max.isInt()) || (wf != null && !wf.isNull() && !wf.isTextual()))
          throw new IllegalArgumentException("send {\"max_steps\": 32} for the limit across all workflows, or {\"workflow\": \"name\", \"max_steps\": 4} for one; null removes a limit");
        only(b, "workflow", "max_steps");   // a misspelt 'workflow' would set the limit of the whole engine
        json(x, 200, engine.setLimit(wf == null || wf.isNull() ? null : wf.textValue(), max.isNull() ? null : max.intValue(), who));
        return;
      }
    }
    if (p[1].equals("journal") && m.equals("GET")) { journal(x, p.length == 3, who); return; }
    if (p[1].equals("promote") || p[1].equals("step-down")) {
      JsonNode b = optionalBody(x);
      if (p[1].equals("promote")) {
        if (!b.isObject() || (b.has("other_stopped") && !b.get("other_stopped").isBoolean()))
          throw new IllegalArgumentException("send nothing, or {\"other_stopped\": true} if the other server cannot be reached and you have made sure that it is stopped");
        only(b, "other_stopped");
        json(x, 200, engine.promote(b.path("other_stopped").asBoolean(false), who));
        return;
      }
      if (!b.path("server").isTextual() || !b.path("history").isTextual() || !b.path("era").isInt()) throw new IllegalArgumentException("this call is made by a standby when it is promoted; to promote one, send it POST /api/admin/promote");
      only(b, "server", "history", "era");
      try { json(x, 200, engine.stepDown(b.get("server").textValue(), b.get("history").textValue(), b.get("era").intValue())); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      return;
    }
    if (p.length == 2 && p[1].equals("standby")) { json(x, 200, engine.forgetStandby(who)); return; }
    if (p.length == 2 && p[1].equals("compact") && m.equals("POST")) { json(x, 200, engine.compactNow(who)); return; }
    if (p.length == 2 && p[1].equals("retention")) {
      if (m.equals("GET")) {
        Map<String, String> q = query(x);
        if (!q.containsKey("days")) throw new IllegalArgumentException("say how old with ?days=, for example ?days=30");
        json(x, 200, engine.purgePreview(number(q, "days", 0, 0, 3650)));
        return;
      }
      if (m.equals("POST")) {
        JsonNode b = body(x);
        JsonNode asOf = b.get("before");
        if (!b.isObject() || !b.path("days").isInt() || (asOf != null && !asOf.isNull() && !asOf.isIntegralNumber()))
          throw new IllegalArgumentException("send {\"days\": 30} to delete finished runs older than 30 days; add the \"before\" a preview returned to delete exactly what it counted");
        only(b, "days", "before");
        json(x, 200, engine.purge(b.get("days").intValue(), asOf == null || asOf.isNull() ? null : asOf.longValue(), who));
        return;
      }
    }
    if (p.length == 2 && p[1].equals("bulk")) {
      if (m.equals("GET")) {
        Map<String, String> q = query(x);
        if (!q.containsKey("action") || !q.containsKey("workflow")) throw new IllegalArgumentException("say what to count with ?action=retry_failed or cancel_waiting, and &workflow=name");
        json(x, 200, engine.bulkPreview(q.get("action"), q.get("workflow")));
        return;
      }
      if (m.equals("POST")) {
        JsonNode b = body(x);
        if (!b.isObject() || !b.path("action").isTextual() || !b.path("workflow").isTextual())
          throw new IllegalArgumentException("send {\"action\": \"retry_failed\" or \"cancel_waiting\", \"workflow\": \"name\"}");
        only(b, "action", "workflow");
        json(x, 200, engine.bulk(b.get("action").textValue(), b.get("workflow").textValue(), who));
        return;
      }
    }
    noSuch(x, p);
  }

  /** What a standby asks for: the records after those it has, or the whole journal in parts. Records are sent as they stand in the file. */
  private void journal(HttpExchange x, boolean whole, String who) throws IOException {
    Map<String, String> q = query(x);
    String server = q.getOrDefault("server", "");
    if (!server.matches("srv_[0-9a-f]{16}")) throw new IllegalArgumentException("this call is made by a standby; start one with --follow and this server's address");
    byte[] out;
    if (whole) {
      Engine.Part part = engine.part(server, big(q, "generation", -1), big(q, "from", 0), who);
      x.getResponseHeaders().set("Baton-Generation", Long.toString(part.generation()));
      x.getResponseHeaders().set("Baton-Size", Long.toString(part.size()));
      out = part.bytes();
    } else {
      Integer crc = q.containsKey("crc") ? (int) big(q, "crc", Integer.MIN_VALUE) : null;
      try {
        Engine.Feed feed = engine.feed(new Engine.Position(server, q.getOrDefault("era", ""), big(q, "seq", 0), crc), number(q, "wait", 0, 0, (int) Standby.WAIT_MS), who);
        x.getResponseHeaders().set("Baton-Records", Long.toString(feed.seq()));
        if (!feed.working()) x.getResponseHeaders().set("Baton-Stepped-Down", "1");
        out = feed.frames();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    x.getResponseHeaders().set("Content-Type", "application/octet-stream");
    x.getResponseHeaders().set("Cache-Control", "no-store");
    x.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
    if (out.length > 0) try (OutputStream o = x.getResponseBody()) { o.write(out); }
  }

  private static long big(Map<String, String> q, String name, long min) {
    try {
      long n = Long.parseLong(q.getOrDefault(name, ""));
      if (n >= min) return n;
    } catch (NumberFormatException e) { /* reported below */ }
    throw new IllegalArgumentException("'" + name + "' must be a whole number from " + min + " up");
  }

  /** Whether a call would change something, which only the primary does. Promoting a server, or telling one that another was, is how it changes places. */
  private static boolean changes(String method, String[] p) {
    if (method.equals("GET") || method.equals("HEAD")) return false;
    return !(p[0].equals("admin") && (p[1].equals("promote") || p[1].equals("step-down"))) && !(p[0].equals("workflows") && p.length == 2 && p[1].equals("validate"));
  }

  private static final String READ = "GET, HEAD", WRITE = "POST", BOTH = "GET, HEAD, POST";

  /** The methods the path takes, or null if there is no such path whatever the method. */
  static String allow(String[] p) {
    int n = p.length;
    return switch (p[0]) {
      case "stats", "metrics", "events", "health", "meta", "me" -> n == 1 ? READ : null;
      case "workflows" -> n == 1 ? BOTH : n == 2 ? (p[1].equals("validate") ? WRITE : "GET, HEAD, DELETE") : n == 3 && p[2].equals("runs") ? WRITE : null;
      case "runs" -> n <= 2 ? READ : n == 3 && java.util.Set.of("cancel", "compensate", "retry", "signal").contains(p[2]) ? WRITE : null;
      case "admin" -> n == 1 ? READ : switch (p[1]) {
        case "keys" -> n == 2 ? BOTH : n == 3 ? "DELETE" : null;
        case "limits", "retention", "bulk" -> n == 2 ? BOTH : null;
        case "audit" -> n == 2 ? READ : null;
        case "compact", "promote", "step-down" -> n == 2 ? WRITE : null;
        case "standby" -> n == 2 ? "DELETE" : null;
        case "journal" -> n == 2 || (n == 3 && p[2].equals("copy")) ? "GET" : null;
        case "engine" -> n == 3 && (p[2].equals("pause") || p[2].equals("resume")) ? WRITE : null;
        case "workflows" -> n == 4 && (p[3].equals("pause") || p[3].equals("resume")) ? WRITE : null;
        default -> null;
      };
      default -> null;
    };
  }

  /**
   * What a caller has to be allowed to do to make this call. Saving a workflow takes an admin: one can send any of the
   * server's secrets to any public address, and call the internal ones that were opened. What is not named here does too.
   */
  static Engine.Role needed(String method, String[] p) {
    if (p[0].equals("admin")) return Engine.Role.ADMIN;
    if (method.equals("GET") || method.equals("HEAD")) return Engine.Role.READ;
    boolean running = p[0].equals("runs") || (p[0].equals("workflows") && p.length == 3 && p[2].equals("runs"));
    return running ? Engine.Role.OPERATE : Engine.Role.ADMIN;
  }

  /** Nothing answered: 405 and the methods that would have, if the path is a real one sent the wrong way; 404 if it is not. */
  private static void noSuch(HttpExchange x, String[] p) throws IOException {
    String allow = allow(p), m = x.getRequestMethod(), path = x.getRequestURI().getPath();
    if (allow == null) { json(x, 404, error("no such endpoint: " + m + " " + path)); return; }
    x.getResponseHeaders().set("Allow", allow);
    json(x, 405, error(path + " does not take " + m + "; it takes " + allow.replace(", HEAD", "").replace(", ", " or ")));
  }

  /**
   * Refuses a body with a field this call does not read. Dropping it quietly would start a run with no input
   * because 'input' was misspelt, or deliver a signal without the payload its step was waiting for.
   */
  private static void only(JsonNode body, String... fields) {
    for (var it = body.fieldNames(); it.hasNext(); ) {
      String f = it.next();
      if (!java.util.List.of(fields).contains(f))
        throw new IllegalArgumentException("this call does not take a field '" + f + "'; it reads only " + String.join(" and ", java.util.Arrays.stream(fields).map(n -> "'" + n + "'").toList()));
    }
  }

  private static int number(Map<String, String> q, String name, int otherwise, int min, int max) {
    if (!q.containsKey(name)) return otherwise;
    try {
      int n = Integer.parseInt(q.get(name));
      if (n >= min && n <= max) return n;
    } catch (NumberFormatException e) { /* reported below */ }
    throw new IllegalArgumentException("'" + name + "' must be a whole number from " + min + " to " + max);
  }

  /** A stream that says "something changed" so the console can refresh; at most a few times a second. */
  private void events(HttpExchange x) throws IOException {
    x.getResponseHeaders().set("Content-Type", "text/event-stream");
    x.getResponseHeaders().set("Cache-Control", "no-store");
    x.getResponseHeaders().set("X-Accel-Buffering", "no");   // nginx collects an answer before passing it on, and this one never ends
    x.sendResponseHeaders(200, 0);
    OutputStream out = x.getResponseBody();
    long seen = -1;
    try {
      // A stream opened with a key ends when that key is revoked, like any other use of it.
      while (!stopping && !leaving && caller(x) != null) {
        long v = engine.awaitChange(seen, 15_000);
        out.write((v == seen ? ": keep-alive\n\n" : "data: {\"v\":" + v + "}\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        seen = v;
        Thread.sleep(350);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static final String NO_KEY = "no key";

  /**
   * Whether a browser sent this for a page that was not served from here, and it would change something.
   * While no key is needed, nothing else stops any web page the user has open from posting to this address:
   * saving a workflow that calls internal URLs, or creating the first key and locking everyone out.
   * A browser always says where such a request comes from; curl and other clients send no Origin and are not affected.
   */
  private static boolean fromAnotherSite(HttpExchange x) {
    String m = x.getRequestMethod();
    if (m.equals("GET") || m.equals("HEAD")) return false;
    String origin = x.getRequestHeaders().getFirst("Origin");
    if (origin == null) return false;
    String host = x.getRequestHeaders().getFirst("Host");
    int at = origin.indexOf("://");
    return host == null || at < 0 || !origin.substring(at + 3).equalsIgnoreCase(host);
  }

  private static final java.util.regex.Pattern IPV4 = java.util.regex.Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

  /**
   * Whether the request names this server the way its owner would: by an IP address, as localhost, or by the name
   * given with --host. A page on another site can point its own name at 127.0.0.1 once it has loaded (DNS
   * rebinding); the browser then treats this server as part of that site, sends no Origin that differs, and lets
   * the page read the answers. The one thing such a request cannot hide is the name it was sent to.
   */
  private boolean ownName(HttpExchange x) {
    String h = x.getRequestHeaders().getFirst("Host");
    if (h == null || h.isBlank()) return true;   // no browser leaves it out
    h = h.strip().toLowerCase(Locale.ROOT);
    if (h.startsWith("[")) return true;          // an IPv6 address
    int colon = h.lastIndexOf(':');
    String name = colon < 0 ? h : h.substring(0, colon);
    if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
    return IPV4.matcher(name).matches() || name.equals("localhost") || name.endsWith(".localhost") || name.equalsIgnoreCase(host);
  }

  /** Who is calling, as the audit trail will name them, and what they may do; null if a key is needed and the right one was not sent. */
  private Engine.Holder caller(HttpExchange x) {
    if (key == null && !engine.hasKeys()) return new Engine.Holder(NO_KEY, Engine.Role.ADMIN);
    String h = x.getRequestHeaders().getFirst("Authorization");
    if (h == null || !h.regionMatches(true, 0, "Bearer ", 0, 7)) return null;   // the scheme's name may be in any case
    String sent = h.substring(7).strip();
    // Both checks are always made, so the time taken does not say which kind of key was nearly right.
    boolean startUp = key != null & MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8), (key == null ? "" : key).getBytes(StandardCharsets.UTF_8));
    Engine.Holder holder = engine.holder(sent);
    return startUp ? new Engine.Holder("the start-up key", Engine.Role.ADMIN) : holder;
  }

  private static Map<String, String> query(HttpExchange x) {
    Map<String, String> out = new HashMap<>();
    String raw = x.getRequestURI().getRawQuery();
    if (raw == null) return out;
    for (String part : raw.split("&")) {
      int eq = part.indexOf('=');
      if (eq <= 0) continue;
      out.put(URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8), URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
    }
    return out;
  }

  private static byte[] read(HttpExchange x) throws IOException {
    try (InputStream in = x.getRequestBody()) {
      byte[] b = in.readNBytes(MAX_BODY + 1);
      if (b.length > MAX_BODY) throw new TooLarge();
      return b;
    }
  }

  private static String text(byte[] b) {
    try { return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString(); }
    catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException("the request body is not UTF-8 text"); }
  }

  private static JsonNode body(HttpExchange x) throws IOException {
    return Json.parse(text(read(x)));
  }

  private static JsonNode optionalBody(HttpExchange x) throws IOException {
    String s = text(read(x));
    return s.isBlank() ? Json.obj() : Json.parse(s);
  }

  private static ObjectNode error(String message) { return Json.obj().put("error", message); }

  private static void json(HttpExchange x, int status, JsonNode body) throws IOException {
    byte[] b = Json.bytes(body);
    x.getResponseHeaders().set("Content-Type", "application/json");
    x.getResponseHeaders().set("Cache-Control", "no-store");
    x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
    send(x, status, b);
  }

  /** Whether an If-None-Match has this tag in it: it may list several, and a proxy that compressed the file marks its tag as weak with W/. */
  private static boolean names(List<String> header, String tag) {
    if (header == null) return false;
    for (String line : header) for (String one : line.split(",")) {
      String t = one.strip();
      if (t.equals("*") || (t.startsWith("W/") ? t.substring(2) : t).equals(tag)) return true;
    }
    return false;
  }

  private static final Map<String, byte[]> gzipped = new ConcurrentHashMap<>();

  private static byte[] gzip(byte[] b) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream z = new GZIPOutputStream(out)) { z.write(b); }
    catch (IOException e) { throw new UncheckedIOException(e); }   // nothing is written but memory
    return out.toByteArray();
  }

  /** Whether an Accept-Encoding takes gzip; "gzip;q=0" is how to refuse it. */
  private static boolean takesGzip(List<String> header) {
    if (header == null) return false;
    for (String line : header) for (String one : line.toLowerCase(Locale.ROOT).split(",")) {
      String[] p = one.replace(" ", "").split(";");
      if (p.length > 0 && p[0].equals("gzip")) return p.length == 1 || !p[1].matches("q=0(\\.0*)?");
    }
    return false;
  }

  /** Sends the headers and the body; a HEAD request gets the same headers, the length included, and no body. */
  private static void send(HttpExchange x, int status, byte[] b) throws IOException {
    if (x.getRequestMethod().equals("HEAD")) {
      x.getResponseHeaders().set("Content-Length", Integer.toString(b.length));
      x.sendResponseHeaders(status, -1);
      return;
    }
    x.sendResponseHeaders(status, b.length);
    try (OutputStream out = x.getResponseBody()) { out.write(b); }
  }

  private static final Map<String, String[]> FILES = Map.of(
      "/", new String[] {"index.html", "text/html; charset=utf-8"},
      "/index.html", new String[] {"index.html", "text/html; charset=utf-8"},
      "/app.js", new String[] {"app.js", "text/javascript; charset=utf-8"},
      "/theme.js", new String[] {"theme.js", "text/javascript; charset=utf-8"},
      "/style.css", new String[] {"style.css", "text/css; charset=utf-8"});

  /**
   * The console loads its own files and talks to its own address, and nothing else: no script from the page or from
   * another site runs, so text that reached the page from a run's data could not act even if it were ever treated
   * as markup. It cannot be put in a frame, where another site could lay its own page over the Admin buttons.
   */
  private static final String CONSOLE_POLICY = "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
      + "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

  private final Map<String, String> tags = new java.util.concurrent.ConcurrentHashMap<>();

  private static byte[] sha256(byte[] b) {
    try { return MessageDigest.getInstance("SHA-256").digest(b); }
    catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }

  private void serveFile(HttpExchange x, String path) throws IOException {
    String[] f = FILES.get(path);
    boolean reading = x.getRequestMethod().equals("GET") || x.getRequestMethod().equals("HEAD");
    if (f == null) { json(x, 404, error("not found")); return; }
    if (!reading) {
      x.getResponseHeaders().set("Allow", READ);
      json(x, 405, error(path + " does not take " + x.getRequestMethod() + "; it takes GET"));
      return;
    }
    try (InputStream in = Api.class.getResourceAsStream("/ui/" + f[0])) {
      if (in == null) { json(x, 404, error("not found")); return; }
      byte[] b = in.readAllBytes();
      boolean packed = takesGzip(x.getRequestHeaders().get("Accept-Encoding"));
      // The browser asks every time, so a new build is seen at once; when nothing changed it is told so and keeps its copy.
      String plain = tags.computeIfAbsent(f[0], k -> HexFormat.of().formatHex(sha256(b), 0, 12));
      String tag = '"' + plain + (packed ? "-gzip\"" : "\"");   // a tag names the very bytes that were sent
      x.getResponseHeaders().set("Vary", "Accept-Encoding");
      x.getResponseHeaders().set("ETag", tag);
      x.getResponseHeaders().set("Cache-Control", "no-cache");
      if (names(x.getRequestHeaders().get("If-None-Match"), tag)) { x.sendResponseHeaders(304, -1); return; }
      x.getResponseHeaders().set("Content-Type", f[1]);
      x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
      x.getResponseHeaders().set("Content-Security-Policy", CONSOLE_POLICY);
      x.getResponseHeaders().set("X-Frame-Options", "DENY");
      x.getResponseHeaders().set("Referrer-Policy", "no-referrer");
      if (packed) x.getResponseHeaders().set("Content-Encoding", "gzip");
      send(x, 200, packed ? gzipped.computeIfAbsent(f[0], k -> gzip(b)) : b);
    }
  }
}
