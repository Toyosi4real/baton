package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The kinds of work a step can do. "sleep", "wait" and "map" are handled by the engine itself. */
public final class Steps {
  private Steps() {}

  /** Thrown by a handler when trying again cannot help; the step fails without further attempts. */
  public static final class Fatal extends Exception {
    private static final long serialVersionUID = 1L;
    public Fatal(String message) { super(message); }
  }

  /** Thrown by a handler when trying again could help, but not before some time has passed: a server that said when to come back. */
  public static final class Later extends Exception {
    private static final long serialVersionUID = 1L;
    /** The longest a step is put off for, whatever the server asked. */
    static final long MOST_MS = 3_600_000;
    final long afterMs;
    public Later(String message, long afterMs) { super(message); this.afterMs = Math.max(0, Math.min(MOST_MS, afterMs)); }
  }

  /**
   * What a handler is given: the step's parameters with placeholders already filled in.
   *
   * @param stepId    the step's id; for an item of a 'map' step, that step's id and the item's place in the list, as in "resize/3"
   * @param timeoutMs the step's own time limit, after which the engine stops waiting for it; 0 if it has none
   * @param time      which time a step with a 'repeat' is running, from 1; attempts that failed are tries at the same time
   */
  public record Ctx(String runId, String stepId, int attempt, JsonNode params, boolean undo, long timeoutMs, int time) {
    public Ctx(String runId, String stepId, int attempt, JsonNode params, boolean undo, long timeoutMs) { this(runId, stepId, attempt, params, undo, timeoutMs, 1); }
    public Ctx(String runId, String stepId, int attempt, JsonNode params) { this(runId, stepId, attempt, params, false, 0); }
    public Ctx(String runId, String stepId, int attempt, JsonNode params, boolean undo) { this(runId, stepId, attempt, params, undo, 0); }

    /**
     * The same for every attempt of this step in this run, so the receiver can ignore repeats.
     * A step's undo has a key of its own, different from the step's. So has each time after the first that a step
     * is repeated: it asks anew, and is not to be answered with what was said before.
     */
    public String idempotencyKey() { return runId + "/" + stepId + (time > 1 ? "/" + time : "") + (undo ? "/undo" : ""); }
  }

  public interface Handler {
    JsonNode run(Ctx ctx) throws Exception;

    /** Checks parameters when a workflow is saved; throw IllegalArgumentException to reject it. */
    default void validate(JsonNode params) {}

    /** The parameters this type reads, so a misspelt one can be refused when a workflow is saved; null if it may take any. */
    default List<String> reads() { return null; }
  }

  static final Set<String> NATIVE = Set.of("sleep", "wait", "map");

  /** @param reach where http steps may call */
  static Map<String, Handler> builtins(Reach reach) {
    Map<String, Handler> m = new LinkedHashMap<>();
    m.put("http", new Http(reach));
    m.put("simulate", new Simulate());
    m.put("transform", new Transform());
    return m;
  }

  /** Builds a value from the run's data: whatever its one parameter came to once filled in. */
  static final class Transform implements Handler {
    @Override public List<String> reads() { return List.of("output"); }
    @Override public JsonNode run(Ctx ctx) { return ctx.params().has("output") ? ctx.params().get("output") : NullNode.instance; }
  }

  /** Calls a URL. 2xx succeeds; 408, 429 and 5xx are retried; other statuses fail at once. */
  static final class Http implements Handler {
    private static final int MAX_BODY = 1 << 20;
    private static final Duration CONNECT = Duration.ofSeconds(10);
    private static final int MAX_REDIRECTS = 5;
    private static final String RESTRICTED = "jdk.httpclient.allowRestrictedHeaders";

    // A plain http call goes to the address that was checked, and names its host in this header. The client reads the
    // property once, when the first one in the process is made.
    static {
      String had = System.getProperty(RESTRICTED, "");
      if (!List.of(had.toLowerCase(Locale.ROOT).split(",")).contains("host")) System.setProperty(RESTRICTED, had.isBlank() ? "host" : had + ",host");
    }

    // Redirects are followed here and not by the client, which would go wherever it was sent without a check.
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(CONNECT).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Reach reach;

    Http(Reach reach) { this.reach = reach; }

    @Override public List<String> reads() { return List.of("url", "method", "headers", "body"); }

    @Override public void validate(JsonNode p) {
      JsonNode url = p.get("url");
      if (url == null || !url.isTextual() || url.textValue().isBlank()) throw new IllegalArgumentException("an http step needs params.url");
      // A URL built from placeholders can only be checked when the step runs; a fixed one can be refused now.
      String u = url.textValue();
      if (!u.contains("{{") && !u.startsWith("http://") && !u.startsWith("https://"))
        throw new IllegalArgumentException("params.url must start with http:// or https://, got '" + u + "'");
      if (!u.contains("{{")) address(u);
      checkHost(u);
      String method = p.path("method").asText("GET").toUpperCase(Locale.ROOT);
      if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(method)) throw new IllegalArgumentException("params.method must be GET, POST, PUT, PATCH or DELETE");
      if (p.has("headers") && !p.get("headers").isObject()) throw new IllegalArgumentException("params.headers must be an object");
      p.path("headers").fields().forEachRemaining(h -> {
        // Only the name can be judged when the value is still to be filled in.
        boolean later = h.getValue().isTextual() && h.getValue().textValue().contains("{{");
        header(HttpRequest.newBuilder(), h.getKey(), later ? com.fasterxml.jackson.databind.node.TextNode.valueOf("x") : h.getValue());
      });
    }

    private static final Pattern FIXED_HOST = Pattern.compile("https?://(?:[^/?#]*@)?(\\[[^\\]{}]*\\]|[^/?#@:{}\\[\\]]+)(?::([^/?#]*))?(?:[/?#].*)?", Pattern.DOTALL);

    /** Refuses a host this server does not let http steps call, if the host is written out; one filled in from data is checked when the step runs. */
    private void checkHost(String url) {
      Matcher m = FIXED_HOST.matcher(url);
      if (!m.matches()) return;
      String port = m.group(2);
      reach.checkSaved(m.group(1), port == null || port.isEmpty() ? url.startsWith("https:") ? 443 : 80 : port.matches("\\d{1,5}") ? Integer.parseInt(port) : 0);
    }

    private static int port(URI uri) { return uri.getPort() > 0 ? uri.getPort() : uri.getScheme().equals("https") ? 443 : 80; }

    /** Reads a URL, or says what is wrong with it. No number of attempts would fix it, such as a placeholder that left no host. */
    private static URI address(String url) {
      // The error is kept with the run, so a password in the URL is not repeated in it.
      String not = "'" + url.replaceFirst("^(https?://)[^/?#]*@", "$1…@") + "' is not an http or https URL";
      URI uri;
      try { uri = new URI(url); } catch (URISyntaxException e) {
        throw new IllegalArgumentException(not + ": " + e.getReason().toLowerCase(Locale.ROOT) + (e.getIndex() < 0 ? "" : " at position " + (e.getIndex() + 1))
            + (e.getReason().startsWith("Illegal character") ? "; a space or a letter outside ASCII has to be written as %20 and the like" : ""));
      }
      if (uri.getScheme() == null || !(uri.getScheme().equals("http") || uri.getScheme().equals("https"))) throw new IllegalArgumentException(not);
      if (uri.getRawAuthority() == null) throw new IllegalArgumentException(not + ": it names no host");
      if (uri.getHost() == null)
        throw new IllegalArgumentException(not + " that can be called: the host '" + uri.getRawAuthority().replaceFirst("^.*@", "") + "' may have only letters, digits, '-' and '.' in it, and then a port");
      return uri;
    }

    /** Sets a header, or says which one cannot be sent: leaving it out quietly would make the call without its credentials. */
    private static void header(HttpRequest.Builder b, String name, JsonNode value) {
      try {
        if (name.equalsIgnoreCase("host")) throw new IllegalArgumentException();   // the client allows it only for what request() does with it
        b.setHeader(name, "x");
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("the header '" + name + "' cannot be set on an http step: "
            + (Set.of("connection", "content-length", "expect", "host", "upgrade").contains(name.toLowerCase(Locale.ROOT)) ? "it is worked out from the call itself" : "that is not a header name"));
      }
      if (value.isNull() || value.isContainerNode())
        throw new IllegalArgumentException("the header '" + name + "' has " + (value.isNull() ? "no value" : "an object or a list for a value") + "; it must be text, a number, or true or false");
      // The value is not repeated: it may be a secret, and the error is kept with the run.
      try { b.setHeader(name, value.asText()); } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("the value of the header '" + name + "' cannot be sent: it has a line break or another character that is not allowed in a header");
      }
    }

    /**
     * How long to wait for the answer: as long as the step's own time limit when it has one, so a call that is
     * allowed two minutes is not given up on after thirty seconds, and thirty seconds when it has none.
     */
    static Duration patience(Ctx ctx) { return ctx.timeoutMs() > 0 ? Duration.ofMillis(ctx.timeoutMs()) : Duration.ofSeconds(30); }

    private static String span(Duration d) { return d.toMillis() % 1000 == 0 ? d.toSeconds() + " s" : d.toMillis() + " ms"; }

    Duration usual = Duration.ofSeconds(30);   // not final, so a test need not wait that long

    /**
     * Reads an answer, up to just past the limit, in the time that is left. The request's own time limit may end when
     * the headers have come (it depends on the Java version), and a server can go quiet after sending them.
     */
    private static byte[] read(InputStream in, Duration left) throws IOException {
      AtomicBoolean late = new AtomicBoolean();
      Thread watch = Thread.ofVirtual().start(() -> {
        try { Thread.sleep(left.isNegative() ? Duration.ZERO : left); } catch (InterruptedException e) { return; }
        late.set(true);
        try { in.close(); } catch (IOException e) { /* the reader is let go either way */ }
      });
      try (in) {
        byte[] bytes = in.readNBytes(MAX_BODY + 1);
        // Closed under its reader, the stream can end as if that were all of it.
        if (late.get()) throw new HttpTimeoutException("the answer stalled");
        return bytes;
      } catch (IOException e) {
        throw late.get() ? new HttpTimeoutException("the answer stalled") : e;
      } finally {
        watch.interrupt();
      }
    }

    /**
     * One call, with everything the step asked for.
     *
     * @param to   the address that was checked. Over http the call is made to it and not to the name, which could lead
     *             somewhere else when looked up a second time. Over https it is made to the name: a server the name was
     *             turned to since has no certificate for it, and is sent nothing.
     * @param away whether a redirect led to another server than the step named, which is not given its credentials
     */
    private static HttpRequest request(Ctx ctx, URI uri, InetAddress to, String method, JsonNode body, Duration patience, boolean away) throws Fatal {
      boolean pinned = uri.getScheme().equals("http") && Reach.literal(uri.getHost()) == null;
      URI target = uri;
      if (pinned) {
        String at = to.getHostAddress();
        target = URI.create("http://" + (at.contains(":") ? "[" + at + "]" : at) + ":" + port(uri)
            + (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath()) + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
      }
      HttpRequest.Builder b = HttpRequest.newBuilder(target).timeout(patience).header("Idempotency-Key", ctx.idempotencyKey());
      // Over https the version is agreed while connecting. Over http it is asked for with an Upgrade header, which a server
      // that upgrades for WebSockets only may refuse, or leave unanswered.
      if (uri.getScheme().equals("http")) b.version(HttpClient.Version.HTTP_1_1);
      // As curl does. Left out, as the client does on its own, the call would go without its credentials; a header of the step's own goes before it.
      if (uri.getUserInfo() != null)
        b.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(uri.getUserInfo().getBytes(StandardCharsets.UTF_8)));
      if (body != null) b.header("Content-Type", "application/json");
      ctx.params().path("headers").fields().forEachRemaining(h -> {
        if (!away || !Set.of("authorization", "cookie").contains(h.getKey().toLowerCase(Locale.ROOT))) header(b, h.getKey(), h.getValue());
      });
      if (pinned) {
        try {
          b.setHeader("Host", uri.getHost() + (port(uri) == 80 ? "" : ":" + uri.getPort()));
        } catch (IllegalArgumentException e) {
          throw new Fatal("Java's HTTP client was used before the engine was created, so http steps cannot call '" + uri.getHost()
              + "' safely; start Java with -D" + RESTRICTED + "=host");
        }
      }
      b.method(method, body != null ? HttpRequest.BodyPublishers.ofString(body.isTextual() ? body.textValue() : Json.text(body)) : HttpRequest.BodyPublishers.noBody());
      return b.build();
    }

    /** Where an answer sends the call on to, or null if it is the answer. As a browser would, not from https down to http. */
    private static URI onward(HttpResponse<?> res, URI from) throws Fatal {
      if (!Set.of(301, 302, 303, 307, 308).contains(res.statusCode())) return null;
      String location = res.headers().firstValue("location").orElse(null);
      if (location == null) return null;
      URI next;
      try { next = address(from.resolve(new URI(location)).toString()); } catch (URISyntaxException | IllegalArgumentException e) {
        throw new Fatal("HTTP " + res.statusCode() + " from " + from.getHost() + " sends the call on to somewhere that is not an http or https URL");
      }
      return from.getScheme().equals("https") && next.getScheme().equals("http") ? null : next;
    }

    private static boolean sameServer(URI a, URI b) { return a.getScheme().equals(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost()) && port(a) == port(b); }

    @Override public JsonNode run(Ctx ctx) throws Exception {
      JsonNode p = ctx.params();
      URI uri;
      try { uri = address(p.path("url").asText()); } catch (IllegalArgumentException e) { throw new Fatal(e.getMessage()); }
      URI first = uri;
      String method = p.path("method").asText("GET").toUpperCase(Locale.ROOT);
      JsonNode body = p.hasNonNull("body") ? p.get("body") : null;
      Duration patience = ctx.timeoutMs() > 0 ? patience(ctx) : usual;
      long began = System.nanoTime();
      String host;
      HttpResponse<InputStream> res;
      byte[] bytes;
      boolean away = false;
      for (int hops = 0; ; hops++) {
        host = uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
        try {
          InetAddress to = reach.check(uri.getHost(), port(uri));
          Duration left = patience.minusNanos(System.nanoTime() - began);
          if (left.toMillis() <= 0) throw new HttpTimeoutException("no time is left");
          res = client.send(request(ctx, uri, to, method, body, left, away), HttpResponse.BodyHandlers.ofInputStream());
          URI next = hops < MAX_REDIRECTS ? onward(res, uri) : null;
          if (next == null) {
            // Read as a stream and stop just past the limit, so a huge or endless response cannot fill the memory.
            bytes = read(res.body(), patience.minusNanos(System.nanoTime() - began));
            break;
          }
          res.body().close();
          int code = res.statusCode();
          if (code == 303 || (code < 303 && method.equals("POST"))) { method = "GET"; body = null; }
          uri = next;
          away |= !sameServer(first, next);
        } catch (Reach.Refused e) {
          throw new Fatal((hops == 0 ? "" : "redirected: ") + e.getMessage());
        } catch (IllegalArgumentException e) {
          throw new Fatal(e.getMessage());
        } catch (HttpConnectTimeoutException e) {
          throw new IOException("could not connect to " + host + " within " + span(patience.compareTo(CONNECT) < 0 ? patience : CONNECT));
        } catch (HttpTimeoutException e) {
          throw new IOException("no complete answer from " + host + " within " + span(patience));
        } catch (UnknownHostException e) {
          throw new IOException("could not connect to " + host + ": no address was found for that name");
        } catch (ConnectException e) {
          throw new IOException("could not connect to " + host + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
      }
      int code = res.statusCode();
      if (code == 408 || code == 429 || code >= 500) {
        String why = "HTTP " + code + " from " + host + said(bytes);
        throw new Later(why, retryAfter(res.headers().firstValue("retry-after").orElse(""), System.currentTimeMillis()));
      }
      if (code < 200 || code >= 300) throw new Fatal("HTTP " + code + " from " + host + said(bytes));
      ObjectNode out = Json.obj().put("status", code);
      if (bytes.length > MAX_BODY) throw new Fatal("the response from " + host + " is larger than 1 MB");
      String type = res.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
      String text = new String(bytes, charset(type));
      if (text.startsWith("\uFEFF")) text = text.substring(1);
      JsonNode parsed = null;
      if (type.contains("json")) {
        try { parsed = Json.M.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text); } catch (Exception ignored) { /* keep the text */ }
      }
      if (parsed != null) out.set("body", parsed); else out.put("body", text);
      return out;
    }
  }

  private static final Pattern CHARSET = Pattern.compile(";\\s*charset\\s*=\\s*\"?([^\\s;\"]+)");

  /** The character set a Content-Type names, or UTF-8 if it names none or one this machine does not have. */
  static Charset charset(String contentType) {
    Matcher m = CHARSET.matcher(contentType.toLowerCase(Locale.ROOT));
    try { return m.find() ? Charset.forName(m.group(1)) : StandardCharsets.UTF_8; }
    catch (IllegalArgumentException e) { return StandardCharsets.UTF_8; }
  }

  /** How long a Retry-After header asks to be left alone for, given as seconds or as a date; 0 if it says neither. */
  static long retryAfter(String value, long now) {
    String v = value.strip();
    if (v.matches("\\d{1,9}")) return Long.parseLong(v) * 1000;
    try {
      return Math.max(0, java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now);
    } catch (java.time.format.DateTimeParseException e) {
      return 0;
    }
  }

  /** The start of what a server answered with an error, which is usually where it says what was wrong with the request. */
  static String said(byte[] body) {
    String text = new String(body, 0, Math.min(body.length, 2000), StandardCharsets.UTF_8).replaceAll("[\\s\\p{Cntrl}\uFFFD]+", " ").strip();
    if (text.isEmpty()) return "";
    return ": " + (text.length() > 300 ? text.substring(0, 300) + "…" : text);
  }

  /**
   * Stands in for real work in demos and tests: waits, then succeeds or fails.
   * latency_ms: a number or [min, max]; fail_rate: 0 to 1; fail_first: fail this many
   * attempts before succeeding; fatal: fail without retrying; output: the result.
   */
  static final class Simulate implements Handler {
    @Override public List<String> reads() { return List.of("latency_ms", "fail_rate", "fail_first", "fatal", "error", "output"); }

    @Override public void validate(JsonNode p) {
      double rate = p.path("fail_rate").asDouble(0);
      if (rate < 0 || rate > 1) throw new IllegalArgumentException("params.fail_rate must be between 0 and 1");
      JsonNode l = p.get("latency_ms");
      if (l != null && !(l.isNumber() || (l.isArray() && l.size() == 2 && l.get(0).isNumber() && l.get(1).isNumber())))
        throw new IllegalArgumentException("params.latency_ms must be a number or [min, max]");
    }

    @Override public JsonNode run(Ctx ctx) throws Exception {
      JsonNode p = ctx.params();
      ThreadLocalRandom rnd = ThreadLocalRandom.current();
      JsonNode l = p.get("latency_ms");
      long ms = 0;
      if (l != null && l.isNumber()) ms = l.asLong();
      else if (l != null && l.isArray()) ms = rnd.nextLong(l.get(0).asLong(), Math.max(l.get(0).asLong(), l.get(1).asLong()) + 1);
      if (ms > 0) Thread.sleep(ms);
      String error = p.path("error").asText("simulated failure");
      if (p.path("fatal").asBoolean(false)) throw new Fatal(error);
      if (ctx.attempt() <= p.path("fail_first").asInt(0) || rnd.nextDouble() < p.path("fail_rate").asDouble(0)) throw new Exception(error);
      return p.has("output") ? p.get("output") : NullNode.instance;
    }
  }
}
