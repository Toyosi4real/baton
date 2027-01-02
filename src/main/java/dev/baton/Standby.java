package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * A standby's side of the line to its primary. It asks for the records after the ones it has, over and over, and puts
 * them in its own engine's journal. Asking again is what tells the primary that they arrived.
 *
 * All calls go from the standby to the primary, so the primary needs no address or key of the standby. That is also why
 * a primary that was stopped waits for its standby to call before it works again: a call to follow says that the standby
 * has not been promoted, and a server that has been promoted calls to say so instead.
 */
final class Standby implements AutoCloseable {
  /** How long the primary keeps a call open when there is nothing new. */
  static final long WAIT_MS = 10_000;
  /** The most that is sent in one answer, unless a single record is longer. */
  static final int BATCH = 4 << 20;
  private static final long AGAIN_MS = 500, REFUSED_MS = 2000, CATCH_UP_MS = 30_000;

  /** The primary answered, and the answer is that this cannot go on as it is. */
  private static final class Refused extends Exception {
    private static final long serialVersionUID = 1L;
    Refused(String m) { super(m); }
  }

  private final Engine engine;
  private final String primary;
  private final String key;
  private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
  private Thread thread;
  private boolean stopped = true, interruptible;
  private volatile String problem = "it has not been reached yet";
  private volatile long heardAt, primaryHas;

  Standby(Engine engine, Engine.Following following) {
    this.engine = engine;
    this.primary = following.primary().toString().replaceFirst("/+$", "");
    this.key = following.key();
  }

  /** Starts copying the primary's journal, and goes on until told to stop. */
  void follow() { start("baton-standby", this::keepFollowing); }

  /** Tells the server this one has replaced that it has been, for as long as that one does not answer. */
  void tell(String server, int era) { start("baton-takeover", () -> keepTelling(server, era)); }

  private synchronized void start(String name, Runnable what) {
    if (!stopped) return;
    stopped = false;
    problem = "it has not been reached yet";
    thread = new Thread(what, name);
    thread.setDaemon(true);
    thread.start();
  }

  /** Stops what {@link #follow} or {@link #tell} began, and returns once it has stopped. */
  void pause() {
    Thread t;
    synchronized (this) {
      stopped = true;
      t = thread;
      // Only while it waits for the network: interrupted over a file, it would leave the journal shut.
      if (t != null && interruptible) t.interrupt();
    }
    boolean interrupted = false;
    while (t != null && t != Thread.currentThread() && t.isAlive()) {
      try { t.join(); } catch (InterruptedException e) { interrupted = true; }
    }
    if (interrupted) Thread.currentThread().interrupt();
  }

  @Override public void close() {
    pause();
    http.shutdownNow();
  }

  /** What is wrong with the line at this moment, or null. */
  String problem() { return problem; }

  ObjectNode view(long has) {
    ObjectNode o = Json.obj().put("url", primary).put("connected", problem == null).put("heard_at", heardAt);
    if (heardAt > 0) o.put("behind", Math.max(0, primaryHas - has));
    if (problem != null) o.put("problem", problem);
    return o;
  }

  private interface Waiting<T> { T go() throws IOException, InterruptedException; }

  /** Does something that may be broken off when this is told to stop. On another thread than its own it is simply done. */
  private <T> T waiting(Waiting<T> what) throws IOException, InterruptedException {
    if (Thread.currentThread() != thread) return what.go();
    synchronized (this) {
      if (stopped) throw new InterruptedException();
      interruptible = true;
    }
    try {
      return what.go();
    } finally {
      synchronized (this) { interruptible = false; Thread.interrupted(); }
    }
  }

  private void sleep(long ms) throws InterruptedException {
    try { waiting(() -> { Thread.sleep(ms); return null; }); } catch (IOException e) { throw new IllegalStateException(e); }
  }

  private void keepFollowing() {
    try {
      while (true) {
        long pause = 0;
        try {
          said(round(WAIT_MS) ? null : "it has stepped down for this server, which can be promoted now");
          if (problem != null) pause = REFUSED_MS;   // it does not keep the call open any more
        } catch (IOException e) {
          said("it cannot be reached (" + reason(e) + ")");
          pause = AGAIN_MS;
        } catch (Refused e) {
          said(e.getMessage());
          pause = REFUSED_MS;
        } catch (Engine.Closed e) {
          return;
        } catch (RuntimeException e) {
          said("what it sent could not be taken in: " + e.getMessage());
          pause = REFUSED_MS;
        }
        sleep(pause);
      }
    } catch (InterruptedException e) {
      // told to stop
    }
  }

  private void keepTelling(String server, int era) {
    try {
      while (true) {
        try {
          HttpResponse<byte[]> r = stepDown(server, era);
          if (r.statusCode() == 200) {
            System.err.println("baton: " + primary + " has been told that this server took its place");
            problem = null;
            return;
          }
          said("it did not step down: " + error(r));
        } catch (IOException e) {
          problem = "it cannot be reached (" + reason(e) + ")";   // as was to be expected: it is said to be stopped
        }
        sleep(REFUSED_MS);
      }
    } catch (InterruptedException e) {
      // told to stop
    }
  }

  private static String reason(IOException e) {
    if (e instanceof java.net.http.HttpTimeoutException) return "no answer in time";
    if (e instanceof java.net.ConnectException) return "could not connect";
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }

  /** Keeps what is wrong, and says it once rather than at every try. */
  private void said(String now) {
    String before = problem;
    problem = now;
    if (now == null ? before != null : !now.equals(before))
      System.err.println(now == null ? "baton: following " + primary : "baton: " + primary + ": " + now);
  }

  private HttpRequest.Builder to(String path, long timeoutMs) {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(primary + path)).timeout(Duration.ofMillis(timeoutMs));
    if (key != null) b.header("Authorization", "Bearer " + key);
    return b;
  }

  private HttpResponse<byte[]> send(HttpRequest r) throws IOException, InterruptedException {
    return waiting(() -> http.send(r, HttpResponse.BodyHandlers.ofByteArray()));
  }

  private HttpResponse<byte[]> stepDown(String server, int era) throws IOException, InterruptedException {
    ObjectNode b = Json.obj().put("server", server).put("history", engine.history()).put("era", era);
    return send(to("/api/admin/step-down", Engine.STEP_DOWN_MS + 10_000).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(Json.bytes(b))).build());
  }

  private static JsonNode json(HttpResponse<byte[]> r) {
    try { return Json.parse(new String(r.body(), StandardCharsets.UTF_8)); } catch (IllegalArgumentException e) { return Json.obj(); }
  }

  private static String error(HttpResponse<byte[]> r) {
    String said = json(r).path("error").asText();
    return said.isEmpty() ? "it answered " + r.statusCode() + ", and not as a Baton server does" : said + " (" + r.statusCode() + ")";
  }

  private static long number(HttpResponse<?> r, String header) throws Refused {
    try { return Long.parseLong(r.headers().firstValue(header).orElse("")); }
    catch (NumberFormatException e) { throw new Refused("it did not answer as a Baton server that can be followed does"); }
  }

  /** Asks once for what comes after what this standby has, and takes it in. @return whether the other server still works as the primary */
  private boolean round(long waitMs) throws IOException, InterruptedException, Refused {
    Engine.Position at = engine.position();
    HttpResponse<byte[]> r = send(to("/api/admin/journal?server=" + at.server() + "&era=" + at.era() + "&seq=" + at.seq()
        + (at.crc() == null ? "" : "&crc=" + at.crc()) + "&wait=" + waitMs, waitMs + 10_000).GET().build());
    if (r.statusCode() == 410) { copy(at, json(r)); return true; }
    if (r.statusCode() != 200) throw new Refused(error(r));
    long has = number(r, "Baton-Records");
    List<byte[]> records = new ArrayList<>();
    for (ByteBuffer in = ByteBuffer.wrap(r.body()); in.hasRemaining(); ) {
      if (in.remaining() < 8) throw new IOException("the answer was cut short");
      int len = in.getInt(), crc = in.getInt();
      if (len <= 0 || len > in.remaining()) throw new IOException("the answer was cut short");
      byte[] one = new byte[len];
      in.get(one);
      CRC32 c = new CRC32();
      c.update(one);
      if ((int) c.getValue() != crc) throw new IOException("a record was damaged on the way");
      records.add(one);
    }
    if (!records.isEmpty()) engine.receive(records);
    heardAt = System.currentTimeMillis();
    primaryHas = has;
    return r.headers().firstValue("Baton-Stepped-Down").isEmpty();
  }

  /** Takes a full copy of the primary's journal, unless this standby's own could be the one worth keeping. */
  private void copy(Engine.Position at, JsonNode why) throws IOException, InterruptedException, Refused {
    boolean empty = at.era().isEmpty(), keep = why.path("why").asText().equals("diverged");
    if (!empty) {
      if (!why.path("history").asText().equals(engine.history()))
        throw new Refused("its journal is not the one this standby has a copy of, so the copy was not replaced; to follow it all the same, give this standby an empty folder");
      if (why.path("number").asInt() < engine.eraNumber())
        throw new Refused("it is the older of the two: its journal stops at era " + why.path("number").asInt() + " and this server's is at " + engine.eraNumber() + ", so nothing was taken from it");
      if (why.path("why").asText().equals("ahead"))
        throw new Refused("it lacks records that this standby has, as after going back to an older copy of its disk, so nothing was taken from it; "
            + "promote this standby to carry on with what it has, or give it an empty folder to go on with what the primary has");
    }
    Path file = engine.journal().path().resolveSibling("journal.log.copy");
    Files.deleteIfExists(file);
    try {
      long done = 0, size, generation = -1;
      try (OutputStream out = open(file)) {
        do {
          HttpResponse<byte[]> r = send(to("/api/admin/journal/copy?server=" + at.server() + "&from=" + done + "&generation=" + generation, 30_000).GET().build());
          if (r.statusCode() != 200) throw new Refused(error(r));
          generation = number(r, "Baton-Generation");
          size = number(r, "Baton-Size");
          if (r.body().length == 0 && done < size) throw new IOException("the answer was cut short");
          out.write(r.body());
          done += r.body().length;
          heardAt = System.currentTimeMillis();
        } while (done < size);
      }
      if (!Journal.sound(file)) throw new IOException("the copy was damaged on the way");
      Path aside = engine.replace(file, keep);
      System.err.println("baton: took a full copy of the journal of " + primary + " (" + done + " bytes)"
          + (aside == null ? "" : "; this server's own had records that are not in it, and is kept as " + aside.getFileName()));
    } finally {
      Files.deleteIfExists(file);
    }
  }

  /** The copy holds what the journal does, so it too is for the engine's own user only. */
  private static OutputStream open(Path file) throws IOException {
    if (Files.getFileStore(file.toAbsolutePath().getParent()).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class))
      Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
    return Files.newOutputStream(file);
  }

  /**
   * Before this standby is promoted: has the primary step down, and fetches everything it still had. Called while
   * {@link #follow} is paused.
   *
   * @return null if that was done, or why it was not
   */
  String takeOver() {
    String stillThere = ", so this server was not promoted: two primaries would each do the same work. "
        + "Make sure that the other one is stopped and stays so, and send {\"other_stopped\": true}; whatever it recorded and had not sent is then missing here";
    try {
      try { round(0); } catch (Refused e) { return "the primary at " + primary + " could not be followed to the end (" + e.getMessage() + ")" + stillThere; }
      HttpResponse<byte[]> r = stepDown(engine.position().server(), 0);
      if (r.statusCode() != 200) return "the primary at " + primary + " did not step down (" + error(r) + ")" + stillThere;
      long all = json(r).path("records").asLong(), deadline = System.nanoTime() + CATCH_UP_MS * 1_000_000;
      while (engine.position().seq() < all) {
        if (System.nanoTime() > deadline) throw new IOException("no more came in " + CATCH_UP_MS / 1000 + " s");
        try { round(0); } catch (Refused e) { throw new IOException(e.getMessage(), e); }
      }
      return null;
    } catch (IOException e) {
      return "the primary at " + primary + " was not reached, or not to the end (" + reason(e) + ")" + stillThere;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "the promotion was interrupted";
    } catch (Engine.JournalDown e) {
      return e.getMessage();
    }
  }
}
