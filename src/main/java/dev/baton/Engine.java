package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Runs workflows and remembers how far each one has got.
 *
 * Everything that happens to a run is first written to the journal as an event
 * and only then applied to the copy in memory, by the same {@link #apply} that
 * rebuilds that copy when the process starts. So a restarted engine is in the
 * state the journal describes, and carries on from there.
 *
 * A step whose result did not reach the journal before a crash is run again.
 * Steps therefore run at least once, and should be safe to repeat.
 *
 * A step may say how to undo itself. When a run fails for good or is cancelled,
 * the undo of every step that completed is run, one at a time, newest completion
 * first. A step that was cut off while it ran may have done its work all the same, so it is undone as well, before
 * the others. That is recorded and resumed in the same way as everything else, so an
 * undo whose result reached the journal is never run a second time.
 *
 * A 'map' step does one thing for each item of a list. Each item is recorded, retried, resumed and undone as a
 * step of its own, called by the map step's id and the item's place in the list: "resize/0", "resize/1" and so on.
 */
public final class Engine implements AutoCloseable {
  /**
   * COMPENSATING: the run did not complete and is undoing its completed steps.
   * COMPENSATED: every one of those undos succeeded. COMPENSATION_FAILED: an undo
   * failed for good or was stopped, and the rest were left alone for a person to look at.
   */
  public enum RunStatus { RUNNING, COMPLETED, FAILED, CANCELLED, COMPENSATING, COMPENSATED, COMPENSATION_FAILED }
  public enum StepStatus { PENDING, RUNNING, WAITING, RETRYING, COMPLETED, FAILED, SKIPPED, CANCELLED }
  /** Where the undo of one step has got to. PENDING is "its turn has not come", or never came. */
  public enum UndoStatus { PENDING, RUNNING, RETRYING, COMPLETED, FAILED }

  public static final class NotFound extends RuntimeException {
    private static final long serialVersionUID = 1L;
    NotFound(String m) { super(m); }
  }

  public static final class Conflict extends RuntimeException {
    private static final long serialVersionUID = 1L;
    Conflict(String m) { super(m); }
  }

  /** The engine has been closed, so it can no longer change anything; what it remembers can still be read. */
  public static final class Closed extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    Closed() { super("the engine has been closed, so nothing was changed"); }
  }

  /** The journal cannot be written, as when the disk is full. The message says whether the change was recorded. */
  public static final class JournalDown extends UncheckedIOException {
    private static final long serialVersionUID = 1L;
    JournalDown(String m, IOException cause) { super(m, cause); }
  }

  /** This server is not the one that does the work, so it can change nothing. The message says which it is, and what to do. */
  public static final class NotPrimary extends RuntimeException {
    private static final long serialVersionUID = 1L;
    NotPrimary(String m) { super(m); }
  }

  /**
   * What this server is to the journal it holds. Only a PRIMARY starts anything or takes changes. A STANDBY copies
   * another server's journal. SUPERSEDED: another server was promoted in this one's place. HELD: it was the primary of
   * a standby when it stopped, and has not yet heard from it that it is a standby still.
   */
  public enum Standing {
    PRIMARY, HELD, STANDBY, SUPERSEDED;
    public String word() { return name().toLowerCase(Locale.ROOT); }
  }

  /** @param primary the address of the server to follow  @param key a key of that server with the role admin, or null if it asks for none */
  public record Following(java.net.URI primary, String key) {}

  /** The result of asking for a run to start: the run, and whether this call created it. */
  public record Started(ObjectNode run, boolean created) {}

  private static final int MAX_OUTPUT_BYTES = 256 << 10;
  static final int MAX_SIGNAL_NAME = 200;

  /**
   * The most a step's parameters may come to once their placeholders are filled in. They are written to the
   * journal with every attempt, and a parameter can repeat a large output many times over; a record bigger than
   * the journal reads back would be taken for damage at the next start, and everything after it lost.
   */
  private static final int MAX_PARAMS_BYTES = 1 << 20;
  private static final String PARAMS_TOO_LARGE = "its parameters, once filled in, are larger than 1 MB";

  private static boolean tooLarge(JsonNode params) { return Json.bytes(params).length > MAX_PARAMS_BYTES; }

  /** A step's or an undo's parameters with their placeholders filled in, or why they could not be. */
  private record Filled(JsonNode params, Sent sent, String error) {
    Filled(String error) { this(null, null, error); }
  }

  /** What a step is handed when its parameters have secrets in them, which are left out of what is recorded; and those secrets. */
  private record Sent(JsonNode params, Map<String, String> secrets) {}

  private Filled fill(JsonNode params, Run run, String stepId) {
    try {
      JsonNode ctx = context(run, stepId);
      JsonNode p = Template.resolve(params, ctx);
      if (Json.tooDeep(p)) return new Filled("its parameters, once filled in, are nested more than " + Json.MAX_DEPTH + " levels deep");
      if (tooLarge(p)) return new Filled(PARAMS_TOO_LARGE);
      // Read from the definition, never from what was filled in: a run's input that says {{secret.X}} is only text.
      Map<String, String> used = new LinkedHashMap<>();
      for (String name : Template.secretsIn(params)) { String value = secrets.get(name); if (value != null) used.put(name, value); }
      JsonNode sent = Template.secretsIn(params).isEmpty() ? p : Template.resolve(params, ctx, used::get);
      return new Filled(p, new Sent(sent, used), null);
    } catch (Template.Missing | Template.NoSecret e) {
      return new Filled(e.getMessage());
    }
  }

  /**
   * Records an attempt that failed before it began because its parameters could not be filled in. Trying again
   * would fill them in the same way, so it fails for good. The parameters themselves are left out of the record.
   */
  private void failUnfilled(Run run, String stepId, int attempt, String error, boolean undo) {
    ObjectNode e = ev(undo ? "undo_started" : "step_started", run).put("step", stepId).put("attempt", attempt);
    e.set("params", Json.obj());
    emit(e);
    emit(ev(undo ? "undo_failed" : "step_failed", run).put("step", stepId).put("attempt", attempt).put("error", error).put("retry_at", 0));
  }

  private static final class Attempt {
    final int n;
    final long start;
    long end;
    String error;
    boolean interrupted;
    boolean repeated;   // it succeeded, and the step is to run again all the same
    boolean begun, left;   // for a step with an undo: whether its handler has been entered, and has come back. Not in the journal
    Attempt(int n, long start) { this.n = n; this.start = start; }
  }

  private static final class StepState {
    StepStatus status = StepStatus.PENDING;
    int attempt;        // number of the latest attempt
    int failures;       // failed attempts that count towards the retry limit
    long startedAt, endedAt, wakeAt;
    int times;          // how often it has succeeded, for a step that repeats
    int timesBefore;    // of those, how many were before the run was last retried, which gives it its full number again
    String waitKind;    // "timer", "signal", or "repeat" between two times, while WAITING
    String signal;
    JsonNode params, output;
    String error;
    final List<Attempt> attempts = new ArrayList<>();
    long completedSeq;  // its place among the run's completed steps, 1 for the first
    UndoState undo;     // null unless the run is, or was, undoing this step
    String cutOff;      // why nobody knows whether it took effect, if its run ended while that was so
    List<StepState> items;   // for a 'map' step that has begun: one for each item of its list, in order; otherwise null

    boolean repeating() { return status == StepStatus.WAITING && "repeat".equals(waitKind); }
  }

  private static final class UndoState {
    final int order;    // 1 for the first step to be undone
    UndoStatus status = UndoStatus.PENDING;
    int attempt, failures;
    long startedAt, endedAt, wakeAt;
    JsonNode params, output;
    String error;
    final List<Attempt> attempts = new ArrayList<>();
    UndoState(int order) { this.order = order; }
  }

  private static final class Run {
    final String id;
    final Defs.Workflow def;
    final JsonNode input;
    final String key;
    final long startedAt;
    RunStatus status = RunStatus.RUNNING;
    long endedAt;
    String error;
    final Map<String, StepState> steps = new LinkedHashMap<>();
    final Map<String, JsonNode> signals = new HashMap<>();  // received, not yet used by a step
    final List<ObjectNode> history = new ArrayList<>();
    long completions;
    List<String> undoOrder = List.of();   // steps being undone, first to last; empty if there was nothing to undo
    String undoReason;                    // FAILED or CANCELLED: what the run was when the undoing began
    String undoError;                     // why the undoing stopped short, if it did
    long undoStartedAt, undoEndedAt;
    long clockFrom;                       // when its time limit began to count: the start, or the latest retry

    /** The map step that an item such as "resize/3" belongs to, or null if this is the id of a step. */
    static String mapOf(String id) { int at = id.indexOf('/'); return at < 0 ? null : id.substring(0, at); }

    static int indexOf(String itemId) { return Integer.parseInt(itemId.substring(itemId.indexOf('/') + 1)); }

    /** How a step stands, or an item of a map step. */
    StepState state(String id) {
      String map = mapOf(id);
      return map == null ? steps.get(id) : steps.get(map).items.get(indexOf(id));
    }

    /** What a step does, or an item of a map step. */
    Defs.Step step(String id) {
      String map = mapOf(id);
      return map == null ? def.step(id) : def.step(map).item(id);
    }

    /** Every step, and after each map step the items of its list. */
    java.util.Collection<Map.Entry<String, StepState>> all() {
      if (steps.values().stream().allMatch(s -> s.items == null)) return steps.entrySet();
      List<Map.Entry<String, StepState>> out = new ArrayList<>();
      for (Map.Entry<String, StepState> en : steps.entrySet()) {
        out.add(en);
        List<StepState> items = en.getValue().items;
        if (items != null) for (int i = 0; i < items.size(); i++) out.add(Map.entry(en.getKey() + "/" + i, items.get(i)));
      }
      return out;
    }

    /** When the run is failed if it is still going, or 0 if it may take as long as it needs. */
    long deadline() { return def.timeoutMs() > 0 ? clockFrom + def.timeoutMs() : 0; }

    Run(String id, Defs.Workflow def, JsonNode input, String key, long startedAt) {
      this.id = id; this.def = def; this.input = input; this.key = key; this.startedAt = this.clockFrom = startedAt;
      for (Defs.Step s : def.steps()) steps.put(s.id(), new StepState());
    }
  }

  private final ReentrantLock lock = new ReentrantLock();
  private final Journal journal;
  private final Map<String, Steps.Handler> handlers = new LinkedHashMap<>();
  private final Template.Secrets secrets;
  private final Map<String, TreeMap<Integer, Defs.Workflow>> workflows = new TreeMap<>();
  private final Map<String, TreeMap<Integer, Defs.Workflow>> deleted = new TreeMap<>();   // kept while a remembered run is on one of their versions
  private final List<ObjectNode> defEvents = new ArrayList<>();
  private final LinkedHashMap<String, Run> runs = new LinkedHashMap<>();
  private final Map<String, String> byKey = new HashMap<>();
  private final ArrayDeque<String> finished = new ArrayDeque<>();
  private final Map<String, Future<?>> inflight = new HashMap<>();
  private final ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
  private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, r -> {
    Thread t = new Thread(r, "baton-timers");
    t.setDaemon(true);
    return t;
  });
  private final Map<String, Future<?>> limits = new HashMap<>();   // by run: the timer that ends it if it takes too long
  private final Map<String, Future<?>> alarms = new HashMap<>();   // by run and step: the timer that ends its wait or tries it again
  private final Slots slots;
  private final int workers;
  private final int retain;
  private final SecureRandom random = new SecureRandom();
  private final Object changeMonitor = new Object();
  private final long openedAt = System.currentTimeMillis();
  private long changes;
  private long liveEvents, droppedEvents;
  private int recoveredRuns, interruptedSteps;
  private volatile boolean closed;
  private volatile boolean draining;                 // about to close: nothing new starts, and what is running may finish
  private final AtomicInteger working = new AtomicInteger();   // steps let in under the limits whose result is not yet recorded

  // While the journal cannot be written nothing changes, since a change is only made once it is written down.
  private static final long JOURNAL_RETRY_MS = 500;
  private volatile String journalError;        // why the last write failed; null while writes succeed
  private boolean errorOnAppend;      // whether that was in adding a record, rather than in getting records onto the disk
  private boolean heldUp;             // an event could not be written, so some run may be waiting to be looked at again
  private long probedAt;
  private long compactAfter;          // a rewrite that failed is not tried again before this

  // What an administrator has set. Like everything else it changes only in apply(), from an event in the journal.
  private boolean paused;
  private long pausedAt;
  private String pausedBy;
  private final Map<String, ObjectNode> pausedWorkflows = new TreeMap<>();   // name -> when and by whom
  private Integer maxSteps;                                                  // null: the number the engine was started with
  private final Map<String, Integer> workflowLimits = new TreeMap<>();
  private final ArrayDeque<ObjectNode> audit = new ArrayDeque<>();           // administrative actions, oldest first
  private final Map<String, AccessKey> keys = new LinkedHashMap<>();         // by id, oldest first
  private volatile List<AccessKey> keyList = List.of();                      // the same keys, for checking a request without the lock
  private int loadedWorkflows, loadedRuns;                                   // what the journal held when the engine opened
  private boolean pausedAtOpen;

  /**
   * One server's time as the primary. Each promotion begins another, with the next number and a random id, and the
   * journal says after how many records: so two servers can tell whether one's journal is the beginning of the other's.
   */
  private record Era(String id, int number, long after, String sign) {}

  // Who does the work. The eras and the standby are in the journal; that this server must not work is in a file beside it.
  private volatile Standing standing = Standing.PRIMARY;
  private final List<Era> eras = new ArrayList<>();   // empty until a first standby joins
  private String standbyId;                           // the one standby there may be
  private long baseSeq, baseRecords;                  // a rewritten journal begins with this many records, which stand for that many
  private volatile Mark mark;
  private volatile long heardAt, heardSeq;            // when the standby last called, and how many records it had by then
  private boolean replacing;
  private final ArrayDeque<String> unrecovered = new ArrayDeque<>();   // after a promotion, runs not yet picked up
  private final Object promoting = new Object();
  private final Standby link;                         // what follows the other server, or tells it that it has been replaced; or null
  private boolean keptPrimary;

  /**
   * @param dataDir where the journal lives, or null to keep everything in memory
   * @param workers how many steps may run at the same moment, unless a limit set later says otherwise
   * @param retain  how many finished runs to keep; older ones are forgotten
   * @param extra   step types beyond the built-in ones, by name
   */
  public Engine(Path dataDir, int workers, int retain, Map<String, Steps.Handler> extra) throws IOException {
    this(dataDir, workers, retain, extra, name -> System.getenv(Template.ENV + name));
  }

  /** @param reach where http steps may call; without one, any public address and nothing internal */
  public Engine(Path dataDir, int workers, int retain, Map<String, Steps.Handler> extra, Reach reach) throws IOException {
    this(dataDir, workers, retain, extra, name -> System.getenv(Template.ENV + name), reach);
  }

  /** @param secrets looks up what {{secret.NAME}} stands for, or returns null if there is no such secret; asked as each step begins */
  public Engine(Path dataDir, int workers, int retain, Map<String, Steps.Handler> extra, java.util.function.UnaryOperator<String> secrets) throws IOException {
    this(dataDir, workers, retain, extra, secrets, new Reach());
  }

  public Engine(Path dataDir, int workers, int retain, Map<String, Steps.Handler> extra, java.util.function.UnaryOperator<String> secrets, Reach reach) throws IOException {
    this(dataDir, workers, retain, extra, secrets, reach, null);
  }

  /** @param following the server whose journal to copy, to be able to take its place; or null for an engine of its own */
  public Engine(Path dataDir, int workers, int retain, Map<String, Steps.Handler> extra, java.util.function.UnaryOperator<String> secrets, Reach reach, Following following) throws IOException {
    if (following != null && dataDir == null) throw new IllegalArgumentException("a standby needs a data folder to keep its copy of the journal in");
    this.secrets = secrets::apply;
    handlers.putAll(Steps.builtins(reach));
    if (extra != null) {
      for (String type : extra.keySet()) if (Steps.NATIVE.contains(type)) throw new IllegalArgumentException("a step type cannot be called '" + type + "': the engine has one of that name that cannot be replaced");
      handlers.putAll(extra);
    }
    this.workers = Math.max(1, workers);
    this.slots = new Slots(this.workers);
    this.retain = Math.max(1, retain);
    this.journal = dataDir == null ? Journal.memory()
        : Journal.open(dataDir.resolve("journal.log"), bytes -> { apply((ObjectNode) Json.parse(bytes)); liveEvents++; });
    timers.setRemoveOnCancelPolicy(true);   // a run that finished in a second must not leave a timer behind for the rest of its day
    lock.lock();
    try {
      settle();
      takeStand(dataDir, following);
      loadedWorkflows = workflows.size();
      loadedRuns = runs.size();
      pausedAtOpen = paused;
      if (standing == Standing.PRIMARY) recover(); else slots.hold(true);
    } catch (IOException | RuntimeException e) {
      // As when the disk is full: nobody has this engine to close it, and the folder would stay locked until the process ended.
      closed = true;
      timers.shutdownNow();
      exec.shutdownNow();
      journal.close();
      throw e;
    } finally {
      lock.unlock();
    }
    timers.scheduleWithFixedDelay(this::flush, 20, 20, TimeUnit.MILLISECONDS);
    link = following == null ? null : new Standby(this, following);
    if (standing == Standing.STANDBY) link.follow();
    else if (link != null) link.tell(serverId(), last().number());
  }

  /** A compacted journal has the events of one run after another, so the runs did not finish again in the order they once did. */
  private void settle() {
    List<String> byEnd = new ArrayList<>(finished);
    byEnd.sort(java.util.Comparator.comparingLong(id -> runs.get(id).endedAt));
    finished.clear();
    finished.addAll(byEnd);
    evict();
  }

  /** Whether this engine is to do nothing by itself: it is closed, or another server does the work. */
  private boolean idle() { return closed || standing != Standing.PRIMARY; }

  private static long now() { return System.currentTimeMillis(); }

  // ---------------------------------------------------------------- events

  private ObjectNode ev(String type, Run run) {
    ObjectNode e = Json.obj().put("t", type);
    if (run != null) e.put("run", run.id);
    return e;
  }

  /** Records an event and applies it. The caller holds the lock. */
  private void emit(ObjectNode e) {
    // After close() the journal takes nothing and no step can be started: better to say so than to change memory alone.
    if (closed) throw new Closed();
    if (standing != Standing.PRIMARY) throw notPrimary();
    e.put("ts", now());
    try {
      journal.append(Json.bytes(e));
    } catch (UncheckedIOException ex) {
      // Nothing was applied. Runs are looked at again once the journal takes a record, or one would stay where it is until a restart.
      heldUp = true;
      String why = journalFailed(ex, true);
      throw new JournalDown("the engine cannot write its journal (" + why + "), so this was not recorded; it is accepted again once the journal can be written", ex.getCause());
    }
    journalWorks(true);
    apply(e);
    liveEvents++;
    synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
  }

  /** Keeps why the journal could not be written, and says so once rather than at every attempt. Caller holds the lock. */
  private String journalFailed(UncheckedIOException ex, boolean append) {
    IOException c = ex.getCause();
    String why = c == null || c.getMessage() == null ? String.valueOf(c) : c.getMessage();
    if (journalError == null) {
      System.err.println("baton: cannot write the journal (" + why + "); nothing more is recorded, and no run moves on, until it can be written again");
      synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
    }
    journalError = why;
    errorOnAppend = append;
    return why;
  }

  /** The journal did what it had failed to do. Getting old records onto the disk does not show that a new one fits. */
  private void journalWorks(boolean append) {
    if (journalError == null || errorOnAppend != append) return;
    journalError = null;
    System.err.println("baton: the journal is being written again");
    synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
  }

  /** Does what follows an event already recorded. If the journal shuts on the way, the rest is picked up when it opens again. */
  private void follow(Runnable next) {
    try { next.run(); } catch (JournalDown e) { /* heldUp is set */ }
  }

  /** Moves on every run that may have been held up while the journal could not be written. Caller holds the lock. */
  private void pickUp() {
    heldUp = false;
    recoverRest();
    for (Run run : new ArrayList<>(runs.values())) {
      if (run.status == RunStatus.RUNNING && run.deadline() > 0 && run.deadline() <= now()) {
        timeOut(run);
      } else if (run.status == RunStatus.RUNNING) {
        for (Map.Entry<String, StepState> en : run.all()) {
          StepState st = en.getValue();
          String step = en.getKey();
          if (st.items != null) continue;   // a map step has no thread of its own; its items do
          // Its start was recorded and then nothing more could be: no thread has it, so it is run again.
          if (st.status == StepStatus.RUNNING && !inflight.containsKey(run.id + "/" + step)) {
            emit(ev("step_failed", run).put("step", step).put("attempt", st.attempt)
                .put("error", "interrupted while the journal could not be written").put("interrupted", true).put("retry_at", now()));
          }
          // A timer that came due found the journal shut and was dropped. One still to come is still set.
          if ((st.status == StepStatus.RETRYING || st.status == StepStatus.WAITING) && st.wakeAt > 0 && st.wakeAt <= now()) schedule(run.id, step, 0);
        }
        for (String name : new ArrayList<>(run.signals.keySet())) deliver(run, name);
        advance(run);
      } else if (run.status == RunStatus.COMPENSATING) {
        for (String step : run.undoOrder) {
          UndoState u = run.state(step).undo;
          if (u.status == UndoStatus.RUNNING && !inflight.containsKey(run.id + "/" + step + "/undo")) {
            emit(ev("undo_failed", run).put("step", step).put("attempt", u.attempt)
                .put("error", "interrupted while the journal could not be written").put("interrupted", true).put("retry_at", now()));
          }
          if (u.status == UndoStatus.RETRYING && u.wakeAt <= now()) scheduleUndo(run.id, step, 0);
        }
        advanceUndo(run);
      }
    }
  }

  /** The only place state changes. Used for live events and for replaying the journal. */
  private void apply(ObjectNode e) {
    String t = e.path("t").asText();
    long ts = e.path("ts").asLong();
    if (t.equals("workflow_saved")) {
      Defs.Workflow w = Defs.parse(e.get("def"), e.get("version").asInt(), handlers, false);
      // Saved again after it was deleted, a workflow has its old versions back: runs may still be on them.
      TreeMap<Integer, Defs.Workflow> old = deleted.remove(w.name());
      workflows.computeIfAbsent(w.name(), k -> old != null ? old : new TreeMap<>()).put(w.version(), w);
      defEvents.add(e);
      return;
    }
    if (t.equals("admin")) { applyAdmin(e); remember(e); return; }
    if (t.equals("audit")) { remember(e); return; }
    if (t.equals("settings")) { applySettings(e); return; }
    if (t.equals("run_started")) {
      String name = e.get("workflow").asText();
      TreeMap<Integer, Defs.Workflow> versions = workflows.containsKey(name) ? workflows.get(name) : deleted.get(name);
      Defs.Workflow w = versions == null ? null : versions.get(e.get("version").asInt());
      if (w == null) return;
      String key = e.path("key").isTextual() ? e.get("key").textValue() : null;
      Run r = new Run(e.get("run").asText(), w, e.get("input"), key, ts);
      r.history.add(e);
      runs.put(r.id, r);
      if (key != null) byKey.put(w.name() + "\n" + key, r.id);
      return;
    }
    Run r = runs.get(e.path("run").asText());
    if (r == null) return;
    r.history.add(e);
    StepState st = e.has("step") ? r.state(e.get("step").asText()) : null;
    switch (t) {
      case "step_started" -> {
        unset(r.id + "/" + e.get("step").asText());
        st.status = StepStatus.RUNNING;
        st.attempt = e.get("attempt").asInt();
        st.params = e.get("params");
        st.error = null;
        if (st.startedAt == 0) st.startedAt = ts;
        st.attempts.add(new Attempt(st.attempt, ts));
      }
      case "map_started" -> {
        st.status = StepStatus.RUNNING;
        st.attempt = e.get("attempt").asInt();
        st.params = e.get("params");
        st.error = null;
        if (st.startedAt == 0) st.startedAt = ts;
        st.attempts.add(new Attempt(st.attempt, ts));
        // Begun again when its run is retried, it has the same list, and keeps the items it had done.
        if (st.items == null) {
          st.items = new ArrayList<>();
          for (int i = st.params.get("over").size(); i > 0; i--) st.items.add(new StepState());
        }
      }
      case "step_waiting" -> {
        st.status = StepStatus.WAITING;
        st.attempt = e.get("attempt").asInt();
        st.waitKind = e.get("kind").asText();
        st.wakeAt = e.path("until").asLong(0);
        st.signal = e.path("signal").isTextual() ? e.get("signal").textValue() : null;
        st.params = e.get("params");
        st.error = null;
        if (st.startedAt == 0) st.startedAt = ts;
        st.attempts.add(new Attempt(st.attempt, ts));
      }
      case "step_completed" -> {
        unset(r.id + "/" + e.get("step").asText());
        st.status = StepStatus.COMPLETED;
        st.output = st.items == null ? e.get("output") : gathered(st.items);
        st.endedAt = ts;
        st.wakeAt = 0;
        st.completedSeq = ++r.completions;
        st.times++;
        if (!st.attempts.isEmpty()) st.attempts.get(st.attempts.size() - 1).end = ts;
        if ("signal".equals(st.waitKind) && st.signal != null) r.signals.remove(st.signal);
      }
      case "step_repeated" -> {
        Attempt a = st.attempts.get(st.attempts.size() - 1);
        a.end = ts;
        a.repeated = true;
        st.status = StepStatus.WAITING;
        st.waitKind = "repeat";
        st.wakeAt = e.get("next_at").asLong();
        st.output = e.get("output");
        st.times++;
        st.failures = 0;   // each time has its own retries
      }
      case "step_failed" -> {
        boolean interrupted = e.path("interrupted").asBoolean(false);
        if (!st.attempts.isEmpty()) {
          Attempt a = st.attempts.get(st.attempts.size() - 1);
          a.end = ts;
          a.error = e.path("error").asText();
          a.interrupted = interrupted;
        }
        if (!interrupted) st.failures++;
        if (e.has("output")) { st.output = e.get("output"); st.times++; }   // it ran for the last time it may, and this is what it returned
        st.error = e.path("error").asText();
        long retryAt = e.path("retry_at").asLong(0);
        if (retryAt > 0) { st.status = StepStatus.RETRYING; st.wakeAt = retryAt; }
        else { st.status = StepStatus.FAILED; st.endedAt = ts; st.wakeAt = 0; }
      }
      case "step_skipped" -> {
        st.status = StepStatus.SKIPPED;
        st.startedAt = ts;
        st.endedAt = ts;
      }
      case "signal" -> r.signals.put(e.get("name").asText(), e.get("payload"));
      case "run_finished" -> {
        r.status = RunStatus.valueOf(e.get("status").asText());
        r.endedAt = ts;
        String error = e.path("error").isTextual() ? e.get("error").textValue() : null;
        if (r.status == RunStatus.COMPENSATED || r.status == RunStatus.COMPENSATION_FAILED) {
          // The run keeps the reason it did not complete; why the undoing stopped is kept beside it.
          r.undoError = error;
          r.undoEndedAt = ts;
        } else {
          r.error = error;
        }
        markCutOff(r, e);
        stopSteps(r, ts);
        stopClock(r);
        finished.add(r.id);
      }
      case "compensation_started" -> {
        finished.remove(r.id);   // a run that had stopped as failed or cancelled is in progress again
        r.status = RunStatus.COMPENSATING;
        r.endedAt = 0;
        if (e.path("error").isTextual()) r.error = e.get("error").textValue();
        r.undoReason = e.get("reason").asText();
        r.undoStartedAt = ts;
        r.undoEndedAt = 0;
        r.undoError = null;
        markCutOff(r, e);
        stopSteps(r, ts);
        stopClock(r);
        List<String> order = new ArrayList<>();
        for (JsonNode id : e.get("steps")) {
          StepState s = r.state(id.asText());
          if (s == null) continue;
          order.add(id.asText());
          s.undo = new UndoState(order.size());
        }
        r.undoOrder = List.copyOf(order);
      }
      case "undo_started" -> {
        UndoState u = st.undo;
        unset(r.id + "/" + e.get("step").asText() + "/undo");
        u.status = UndoStatus.RUNNING;
        u.attempt = e.get("attempt").asInt();
        u.params = e.get("params");
        u.error = null;
        if (u.startedAt == 0) u.startedAt = ts;
        u.attempts.add(new Attempt(u.attempt, ts));
      }
      case "undo_completed" -> {
        UndoState u = st.undo;
        u.status = UndoStatus.COMPLETED;
        u.output = e.get("output");
        u.endedAt = ts;
        u.wakeAt = 0;
        if (!u.attempts.isEmpty()) u.attempts.get(u.attempts.size() - 1).end = ts;
      }
      case "undo_failed" -> {
        UndoState u = st.undo;
        boolean interrupted = e.path("interrupted").asBoolean(false);
        if (!u.attempts.isEmpty()) {
          Attempt a = u.attempts.get(u.attempts.size() - 1);
          if (a.end == 0) {
            a.end = ts;
            a.error = e.path("error").asText();
            a.interrupted = interrupted;
          }
        }
        if (!interrupted) u.failures++;
        u.error = e.path("error").asText();
        long retryAt = e.path("retry_at").asLong(0);
        if (retryAt > 0) { u.status = UndoStatus.RETRYING; u.wakeAt = retryAt; }
        else { u.status = UndoStatus.FAILED; u.endedAt = ts; u.wakeAt = 0; }
      }
      case "compensation_resumed" -> {
        r.status = RunStatus.COMPENSATING;
        r.endedAt = 0;
        r.undoEndedAt = 0;
        r.undoError = null;
        finished.remove(r.id);
        for (String id : r.undoOrder) {
          UndoState u = r.state(id).undo;
          if (u.status == UndoStatus.FAILED) {
            u.status = UndoStatus.PENDING;
            u.failures = 0;
            u.error = null;
            u.endedAt = 0;
          }
        }
      }
      case "run_retried" -> {
        r.status = RunStatus.RUNNING;
        r.endedAt = 0;
        r.error = null;
        r.clockFrom = ts;
        finished.remove(r.id);
        for (Map.Entry<String, StepState> en : r.all()) {
          StepState s = en.getValue();
          if (s.status == StepStatus.FAILED || s.status == StepStatus.CANCELLED) {
            s.status = StepStatus.PENDING;
            s.failures = 0;
            s.timesBefore = s.times;
            s.output = null;
            s.error = null;
            s.cutOff = null;   // it runs again, and its attempts still say that one was interrupted
            s.endedAt = 0;
          }
        }
      }
      default -> { }
    }
  }

  /** What a map step returns: what was returned for each item, in the order of the list. The items' own records have it, so the journal does not hold it twice. */
  private static ArrayNode gathered(List<StepState> items) {
    ArrayNode out = Json.arr();
    for (StepState i : items) out.add(i.output == null ? NullNode.instance : i.output);
    return out;
  }

  private static void markCutOff(Run r, ObjectNode e) {
    e.path("cut_off").fields().forEachRemaining(en -> { StepState s = r.state(en.getKey()); if (s != null) s.cutOff = en.getValue().asText(); });
  }

  /** Marks every step that has not finished as cancelled: nothing more of the run's own work will happen. */
  private void stopSteps(Run r, long ts) {
    for (Map.Entry<String, StepState> en : r.all()) {
      StepState s = en.getValue();
      unset(r.id + "/" + en.getKey());
      if (s.undo != null) unset(r.id + "/" + en.getKey() + "/undo");
      if (s.status == StepStatus.PENDING || s.status == StepStatus.RUNNING || s.status == StepStatus.WAITING || s.status == StepStatus.RETRYING) {
        if (!s.attempts.isEmpty() && s.attempts.get(s.attempts.size() - 1).end == 0) {
          Attempt a = s.attempts.get(s.attempts.size() - 1);
          a.end = ts;
          if (s.status == StepStatus.RUNNING && s.items == null) a.interrupted = true;
        }
        s.status = StepStatus.CANCELLED;
        if (s.startedAt != 0) s.endedAt = ts;
        s.wakeAt = 0;
      }
    }
  }

  // ---------------------------------------------------------------- the time a whole run may take

  private void startClock(Run run) {
    if (run.deadline() == 0 || run.status != RunStatus.RUNNING) return;
    stopClock(run);
    limits.put(run.id, timers.schedule(() -> onDeadline(run.id), Math.max(0, run.deadline() - now()), TimeUnit.MILLISECONDS));
  }

  private void stopClock(Run run) {
    Future<?> f = limits.remove(run.id);
    if (f != null) f.cancel(false);
  }

  private void onDeadline(String runId) {
    lock.lock();
    try {
      Run run = runs.get(runId);
      if (idle() || run == null || run.status != RunStatus.RUNNING || run.deadline() == 0) return;
      if (run.deadline() > now()) startClock(run); else timeOut(run);
    } catch (JournalDown ex) {
      // picked up again once the journal can be written
    } finally {
      lock.unlock();
    }
  }

  /** Fails a run that has used up its time. The steps in progress are interrupted, and its completed ones undone if the workflow does so. */
  private void timeOut(Run run) {
    String error = "the run took longer than the " + run.def.timeoutMs() + " ms it may";
    // A step may have failed already, with the run waiting for others to finish: that is still why it failed.
    for (Map.Entry<String, StepState> en : run.all())
      if (en.getValue().status == StepStatus.FAILED) { error = "step '" + en.getKey() + "' failed: " + en.getValue().error; break; }
    String why = error;
    ending(run, () -> {
      Map<String, String> cut = cutOff(run, "the run ran out of time");
      List<String> order = run.def.autoCompensate() ? undoOrder(run, cut) : List.of();
      if (!order.isEmpty()) compensate(run, "FAILED", why, order, cut);
      else finish(run, "FAILED", why, cut);
    });
  }

  /**
   * Does something that ends what a run is doing, then interrupts the steps it had in progress. Only once it is
   * recorded: a step interrupted for something that was then refused would be left with no thread and no result.
   */
  private void ending(Run run, Runnable what) {
    RunStatus before = run.status;
    List<String> running = inflight.keySet().stream().filter(k -> k.startsWith(run.id + "/")).toList();
    try {
      what.run();
    } finally {
      if (run.status != before) for (String k : running) { Future<?> f = inflight.remove(k); if (f != null) f.cancel(true); }
    }
  }

  // ---------------------------------------------------------------- moving a run forward

  private static boolean satisfied(StepStatus s) { return s == StepStatus.COMPLETED || s == StepStatus.SKIPPED; }

  /**
   * What a step's parameters and conditions can read. An item of a map step also has 'item' and 'index', and in
   * place of what the map step returned, which is not there yet, what was returned for the item: its undo reads that.
   */
  private ObjectNode context(Run run, String stepId) {
    ObjectNode ctx = Json.obj();
    ctx.set("input", run.input == null ? NullNode.instance : run.input);
    ctx.putObject("run").put("id", run.id).put("workflow", run.def.name());
    ObjectNode steps = ctx.putObject("steps");
    run.steps.forEach((id, st) -> {
      ObjectNode s = steps.putObject(id).put("status", st.status.name());
      s.set("output", st.output == null ? NullNode.instance : st.output);
    });
    String map = Run.mapOf(stepId);
    if (map != null) {
      int index = Run.indexOf(stepId);
      StepState item = run.state(stepId);
      ctx.set("item", run.steps.get(map).params.get("over").get(index));
      ctx.put("index", index);
      steps.putObject(map).put("status", item.status.name()).set("output", item.output == null ? NullNode.instance : item.output);
    }
    return ctx;
  }

  /** Starts every step that has become ready, and finishes the run when nothing is left. Caller holds the lock. */
  private void advance(Run run) {
    if (run.status != RunStatus.RUNNING) return;
    settleMaps(run);
    boolean changed = !paused && !draining;   // while the engine is paused no step starts; what is already running is still recorded below
    while (changed && run.status == RunStatus.RUNNING) {
      changed = false;
      if (run.steps.values().stream().anyMatch(s -> s.status == StepStatus.FAILED)) break;
      for (Defs.Step s : run.def.steps()) {
        StepState st = run.steps.get(s.id());
        if (st.status == StepStatus.RUNNING && st.items != null) { if (startItems(run, s, st)) changed = true; continue; }
        if (st.status != StepStatus.PENDING) continue;
        if (!s.needs().stream().allMatch(n -> satisfied(run.steps.get(n).status))) continue;
        if (s.cond() != null && !Expr.truthy(Expr.eval(s.cond(), context(run, s.id())))) {
          emit(ev("step_skipped", run).put("step", s.id()).put("reason", "'when' was false: " + s.when()));
        } else {
          begin(run, s, st);
        }
        changed = true;
      }
      if (settleMaps(run)) changed = true;
    }
    String failedId = null;
    boolean running = false, waiting = false, pending = false;
    for (Map.Entry<String, StepState> en : run.steps.entrySet()) {
      switch (en.getValue().status) {
        case FAILED -> { if (failedId == null) failedId = en.getKey(); }
        case RUNNING -> {
          // A map step is only as busy as its items: with none running it holds a failed run up no longer.
          List<StepState> items = en.getValue().items;
          if (items == null || items.stream().anyMatch(i -> i.status == StepStatus.RUNNING)) running = true; else waiting = true;
        }
        case WAITING, RETRYING -> waiting = true;
        case PENDING -> pending = true;
        default -> { }
      }
    }
    if (failedId != null) {
      // Let steps that are executing right now finish; nothing new starts, and waits are abandoned.
      if (running) return;
      stopInflight(run);
      String error = "step '" + failedId + "' failed: " + run.steps.get(failedId).error;
      Map<String, String> cut = cutOff(run, "the run failed");
      List<String> order = run.def.autoCompensate() ? undoOrder(run, cut) : List.of();
      if (!order.isEmpty()) compensate(run, "FAILED", error, order, cut);
      else finish(run, "FAILED", error, cut);
    } else if (!running && !waiting && !pending) {
      emit(ev("run_finished", run).put("status", "COMPLETED"));
      evict();
    }
  }

  /**
   * Completes every map step whose items are all done, and fails one that has a failed item, once the items that
   * are running have finished. This starts nothing, so it is done while the engine is paused as well.
   */
  private boolean settleMaps(Run run) {
    boolean any = false;
    for (Map.Entry<String, StepState> en : run.steps.entrySet()) {
      StepState st = en.getValue();
      if (st.items == null || st.status != StepStatus.RUNNING) continue;
      int failed = -1;
      boolean running = false, done = true;
      for (int i = 0; i < st.items.size(); i++) {
        StepStatus is = st.items.get(i).status;
        if (is == StepStatus.FAILED && failed < 0) failed = i;
        if (is == StepStatus.RUNNING) running = true;
        if (is != StepStatus.COMPLETED) done = false;
      }
      if (done) emit(ev("step_completed", run).put("step", en.getKey()).put("attempt", st.attempt));
      else if (failed >= 0 && !running)
        emit(ev("step_failed", run).put("step", en.getKey()).put("attempt", st.attempt)
            .put("error", "item " + failed + " failed: " + st.items.get(failed).error).put("retry_at", 0));
      else continue;
      any = true;
    }
    return any;
  }

  /** Starts as many items of a map step as may be in progress at once, in order. One waiting to be tried again keeps its place. */
  private boolean startItems(Run run, Defs.Step s, StepState st) {
    int busy = 0;
    for (StepState i : st.items) {
      if (i.status == StepStatus.FAILED) return false;   // as for a run: nothing new starts after a failure
      if (i.status == StepStatus.RUNNING || i.status == StepStatus.RETRYING) busy++;
    }
    boolean any = false;
    for (int i = 0; i < st.items.size() && busy < s.each().maxAtOnce(); i++) {
      StepState item = st.items.get(i);
      if (item.status != StepStatus.PENDING) continue;
      Defs.Step step = s.item(s.id() + "/" + i);
      Filled filled = fill(step.params(), run, step.id());
      if (filled.error() != null) { failUnfilled(run, step.id(), item.attempt + 1, filled.error(), false); return true; }
      dispatch(run, step, item.attempt + 1, filled);
      busy++;
      any = true;
    }
    return any;
  }

  private void stopInflight(Run run) {
    for (Map.Entry<String, Future<?>> f : new ArrayList<>(inflight.entrySet()))
      if (f.getKey().startsWith(run.id + "/")) { f.getValue().cancel(true); inflight.remove(f.getKey()); }
  }

  private void begin(Run run, Defs.Step s, StepState st) {
    Filled filled = fill(s.params(), run, s.id());
    int attempt = st.attempt + 1;
    if (filled.error() != null) { failUnfilled(run, s.id(), attempt, filled.error(), false); return; }
    JsonNode params = filled.params();
    switch (s.type()) {
      case "sleep" -> {
        long until = now() + params.path("duration_ms").asLong(0);
        ObjectNode e = ev("step_waiting", run).put("step", s.id()).put("attempt", attempt).put("kind", "timer").put("until", until);
        e.set("params", params);
        emit(e);
        schedule(run.id, s.id(), until - now());
      }
      case "wait" -> {
        JsonNode signal = params.path("signal");
        String name = signal.asText();
        // Filled in from data that was not there it would be the word 'null', and the run would wait for that for ever.
        String unfit = signal.isNull() || signal.isContainerNode() || name.isBlank() ? "the name of the signal to wait for, '" + s.params().path("signal").asText() + "', came out as " + (signal.isContainerNode() ? "an object or a list" : "nothing")
            : name.length() > MAX_SIGNAL_NAME ? "the name of the signal to wait for came out longer than " + MAX_SIGNAL_NAME + " characters" : null;
        if (unfit != null) { failUnfilled(run, s.id(), attempt, unfit, false); return; }
        long timeout = params.path("timeout_ms").asLong(0);
        long until = timeout > 0 ? now() + timeout : 0;
        ObjectNode e = ev("step_waiting", run).put("step", s.id()).put("attempt", attempt).put("kind", "signal")
            .put("signal", name).put("until", until);
        e.set("params", params);
        emit(e);
        if (run.signals.containsKey(name)) deliver(run, name);  // the signal arrived before the step did
        else if (until > 0) schedule(run.id, s.id(), timeout);
      }
      case "map" -> {
        JsonNode over = params.get("over");
        String unfit = !over.isArray() ? "the list to go through, " + s.params().get("over").asText() + ", came out as "
                + (over.isNull() ? "nothing" : over.isObject() ? "an object" : over.isTextual() ? "text" : over.isNumber() ? "a number" : "true or false") + ", not a list"
            : over.size() > Defs.MAX_ITEMS ? "the list to go through has " + over.size() + " items; a map step takes at most " + Defs.MAX_ITEMS : null;
        if (unfit != null) { failUnfilled(run, s.id(), attempt, unfit, false); return; }
        ObjectNode e = ev("map_started", run).put("step", s.id()).put("attempt", attempt);
        e.set("params", params);
        emit(e);
      }
      default -> dispatch(run, s, attempt, filled);
    }
  }

  private void dispatch(Run run, Defs.Step s, int attempt, Filled filled) {
    ObjectNode e = ev("step_started", run).put("step", s.id()).put("attempt", attempt);
    e.set("params", filled.params());
    emit(e);
    String runId = run.id;
    String workflow = run.def.name();
    int time = run.state(s.id()).times + 1;
    inflight.put(runId + "/" + s.id(), exec.submit(() -> execute(runId, workflow, s, attempt, time, filled.sent())));
  }

  /** How one attempt went: a result, or an error, whether trying again could help, and how long to leave it first at the least. */
  private record Outcome(JsonNode out, String err, boolean fatal, long afterMs) {
    /** When to try again after this many failures, or 0 for not at all. */
    long retryAt(Defs.Retry retry, int failures) {
      return !fatal && failures < retry.maxAttempts() ? now() + Math.max(retry.delayAfter(failures), afterMs) : 0;
    }
  }

  /** Runs a handler under the concurrency limits and its time limit. Null if the thread was interrupted. Whoever gets a result calls {@link #settled} when done with it. */
  private Outcome call(String workflow, Steps.Handler handler, Steps.Ctx ctx, long timeoutMs, Map<String, String> secrets) {
    JsonNode out = null;
    String err = null;
    boolean fatal = false, held = false;
    long afterMs = 0;
    try {
      slots.enter(workflow);
      held = true;
      working.incrementAndGet();
      if (timeoutMs > 0) {
        Future<JsonNode> inner = exec.submit(() -> handler.run(ctx));
        try {
          out = inner.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
          inner.cancel(true);
          err = "timed out after " + timeoutMs + " ms";
        } catch (ExecutionException ee) {
          Throwable c = ee.getCause();
          err = message(c);
          fatal = c instanceof Steps.Fatal;
          if (c instanceof Steps.Later l) afterMs = l.afterMs;
        } catch (InterruptedException ie) {
          inner.cancel(true);
          throw ie;
        }
      } else {
        out = handler.run(ctx);
      }
      if (err == null) {
        out = out == null ? NullNode.instance : Template.hide(out, secrets);
        if (Json.tooDeep(out)) { err = "the step's output is nested more than " + Json.MAX_DEPTH + " levels deep"; fatal = true; }
        else if (Json.bytes(out).length > MAX_OUTPUT_BYTES) { err = "the step's output is larger than 256 KB"; fatal = true; }
      }
    } catch (InterruptedException ie) {
      if (held) settled();
      return null;
    } catch (Steps.Fatal f) {
      err = f.getMessage();
      fatal = true;
    } catch (Exception | Error ex) {
      // An Error too: left uncaught it would end this thread with nothing recorded, and the step would stay running for ever.
      err = message(ex);
      if (ex instanceof Steps.Later l) afterMs = l.afterMs;
    } finally {
      if (held) slots.leave(workflow);
    }
    return new Outcome(out, Template.hide(err, secrets), fatal, afterMs);
  }

  /** The result of a step has been recorded, or will not be. */
  private void settled() {
    synchronized (working) { working.decrementAndGet(); working.notifyAll(); }
  }

  /** Steps and undos that are doing their work at this moment, or have done it and are about to be recorded. */
  public int working() { return working.get(); }

  /**
   * Gets ready to close: starts nothing more, and waits for the steps that are running to finish and be recorded,
   * so that they are not done a second time at the next start. What had not begun is begun then.
   *
   * @return whether they all finished in the time given
   */
  public boolean drain(long maxWaitMs) throws InterruptedException {
    draining = true;
    slots.hold(true);
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
    synchronized (working) {
      while (working.get() > 0) {
        long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (left <= 0) return false;
        working.wait(left);
      }
    }
    return true;
  }

  /**
   * The handler of a step that has an undo, noting when it is entered and when it has come back. A run that ends in
   * between has to undo the step, and not before it has stopped.
   */
  private Steps.Handler watched(Steps.Handler handler) {
    return ctx -> {
      Attempt a;
      lock.lock();
      try {
        Run run = runs.get(ctx.runId());
        StepState st = run == null ? null : run.state(ctx.stepId());
        // The run ended just now, and this step was counted as not begun.
        if (idle() || run == null || run.status != RunStatus.RUNNING || st.status != StepStatus.RUNNING || st.attempt != ctx.attempt()) throw new InterruptedException();
        a = st.attempts.get(st.attempts.size() - 1);
        a.begun = true;
      } finally {
        lock.unlock();
      }
      try {
        return handler.run(ctx);
      } finally {
        lock.lock();
        try {
          a.left = true;
          Run run = runs.get(ctx.runId());
          if (run != null && run.status == RunStatus.COMPENSATING && run.state(ctx.stepId()).cutOff != null) scheduleUndo(run.id, ctx.stepId(), 0);
        } finally {
          lock.unlock();
        }
      }
    };
  }

  /** Runs one attempt of a step on its own thread, then records how it went. */
  private void execute(String runId, String workflow, Defs.Step s, int attempt, int time, Sent sent) {
    Steps.Handler handler = s.undo() == null ? handlers.get(s.type()) : watched(handlers.get(s.type()));
    Outcome o = call(workflow, handler, new Steps.Ctx(runId, s.id(), attempt, sent.params(), false, s.timeoutMs(), time), s.timeoutMs(), sent.secrets());
    if (o == null) return;  // cancelled, or the engine is closing; nothing is recorded, so a restart runs the step again

    try { recordStep(runId, s, attempt, o); } finally { settled(); }
  }

  private void recordStep(String runId, Defs.Step s, int attempt, Outcome o) {
    // The step did its work, so its result is held and offered to the journal until it is taken: dropped, the step
    // would stay running until a restart, and then be done a second time.
    while (true) {
      lock.lock();
      try {
        if (idle()) return;
        Run run = runs.get(runId);
        if (run == null || run.status != RunStatus.RUNNING) return;
        StepState st = run.state(s.id());
        if (st.status != StepStatus.RUNNING || st.attempt != attempt) return;
        if (o.err() == null && (s.repeat() == null || satisfied(run, s, o.out()))) {
          ObjectNode e = ev("step_completed", run).put("step", s.id()).put("attempt", attempt);
          e.set("output", o.out());
          emit(e);
        } else if (o.err() == null) {
          repeat(run, s, st, attempt, o.out());
        } else {
          int failures = st.failures + 1;
          long retryAt = o.retryAt(s.retry(), failures);
          emit(ev("step_failed", run).put("step", s.id()).put("attempt", attempt).put("error", o.err()).put("retry_at", retryAt));
          if (retryAt > 0) schedule(runId, s.id(), retryAt - now());
        }
        inflight.remove(runId + "/" + s.id());
        follow(() -> advance(run));
        return;
      } catch (JournalDown ex) {
        // tried again below
      } finally {
        lock.unlock();
      }
      try { Thread.sleep(JOURNAL_RETRY_MS); } catch (InterruptedException ie) { return; }
    }
  }

  /** Whether what a step returned this time is what its 'until' asks for. */
  private boolean satisfied(Run run, Defs.Step s, JsonNode out) {
    ObjectNode ctx = context(run, s.id());
    ((ObjectNode) ctx.get("steps").get(s.id())).set("output", out);
    return Expr.truthy(Expr.eval(s.repeat().cond(), ctx));
  }

  /** Records that a step is to run once more, or, if it has run as often as it may, that it failed. Caller holds the lock. */
  private void repeat(Run run, Defs.Step s, StepState st, int attempt, JsonNode out) {
    int time = st.times - st.timesBefore + 1, most = s.repeat().maxTimes();
    if (time >= most) {
      ObjectNode e = ev("step_failed", run).put("step", s.id()).put("attempt", attempt)
          .put("error", "it ran " + (most == 1 ? "once" : most + " times") + ", the most it may, and its 'until' was still false: " + s.repeat().until()).put("retry_at", 0);
      e.set("output", out);
      emit(e);
      return;
    }
    long next = now() + s.repeat().delayMs();
    ObjectNode e = ev("step_repeated", run).put("step", s.id()).put("attempt", attempt).put("time", time).put("next_at", next);
    e.set("output", out);
    emit(e);
    schedule(run.id, s.id(), next - now());
  }

  // ---------------------------------------------------------------- undoing a run

  /**
   * The steps that have an undo and may have taken effect without the engine knowing, each with the reason: one that
   * is running as its run ends, or one that has not succeeded since an attempt at it was cut off. A step that is only
   * waiting for a place under a limit has not begun, and did nothing.
   *
   * @param ending what is ending the run, said of the steps that are running; of a run that has ended already, what was found then stands
   */
  private static Map<String, String> cutOff(Run run, String ending) {
    if (!run.def.hasUndo()) return Map.of();
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, StepState> en : run.all()) {
      StepState st = en.getValue();
      if (run.status != RunStatus.RUNNING) { if (st.cutOff != null) out.put(en.getKey(), st.cutOff); continue; }
      if (st.attempts.isEmpty() || st.status == StepStatus.COMPLETED || st.status == StepStatus.FAILED) continue;
      Defs.Undo undo = run.step(en.getKey()).undo();
      if (undo == null) continue;
      String why = null;
      if (st.status == StepStatus.RUNNING && st.attempts.get(st.attempts.size() - 1).begun) why = "it was running when " + ending;
      for (int i = st.attempts.size() - 1; i >= 0 && why == null && !st.attempts.get(i).repeated; i--)
        if (st.attempts.get(i).interrupted) why = "an attempt at it was " + (st.attempts.get(i).error == null ? "interrupted" : st.attempts.get(i).error);
      if (why != null) out.put(en.getKey(), why + ", so whether it took effect is not known"
          + (readsOwnOutput(undo, en.getKey()) ? "; it is not undone, because its undo reads what the step returns, and it did not get to return it" : ""));
    }
    return out;
  }

  /** Whether an undo needs what its step returned. There is none from a step that was cut off, and a call made without it could undo the wrong thing. */
  private static boolean readsOwnOutput(Defs.Undo undo, String id) {
    String step = Run.mapOf(id) == null ? id : Run.mapOf(id);
    List<List<String>> refs = new ArrayList<>();
    Template.refs(undo.params(), refs);
    return refs.stream().anyMatch(r -> r.size() > 2 && r.get(0).equals("steps") && r.get(1).equals(step) && r.get(2).equals("output"));
  }

  /** Ends a run that is not to be undone, or has nothing to undo. Caller holds the lock. */
  private void finish(Run run, String status, String error, Map<String, String> cut) {
    ObjectNode e = ev("run_finished", run).put("status", status);
    if (error != null) e.put("error", error);
    putCutOff(e, cut);
    emit(e);
    evict();
  }

  private static void putCutOff(ObjectNode e, Map<String, String> cut) {
    if (cut.isEmpty()) return;
    ObjectNode o = e.putObject("cut_off");
    cut.forEach(o::put);
  }

  /**
   * The steps to undo: those that were cut off, the latest to begin first, and then the completed ones, the one that
   * completed last first.
   */
  private static List<String> undoOrder(Run run, Map<String, String> cut) {
    if (!run.def.hasUndo()) return List.of();
    List<Map.Entry<String, StepState>> out = new ArrayList<>();
    for (Map.Entry<String, StepState> en : run.all()) {
      StepState st = en.getValue();
      boolean unknown = cut.containsKey(en.getKey());
      if (!unknown && st.status != StepStatus.COMPLETED) continue;
      Defs.Undo undo = run.step(en.getKey()).undo();
      if (undo == null || (st.undo != null && st.undo.status == UndoStatus.COMPLETED) || (unknown && readsOwnOutput(undo, en.getKey()))) continue;
      out.add(en);
    }
    out.sort(java.util.Comparator.<Map.Entry<String, StepState>>comparingLong(en -> cut.containsKey(en.getKey()) ? Long.MAX_VALUE : en.getValue().completedSeq)
        .thenComparingLong(en -> cut.containsKey(en.getKey()) ? en.getValue().attempts.get(en.getValue().attempts.size() - 1).start : 0).reversed());
    return out.stream().map(Map.Entry::getKey).toList();
  }

  /** Records which steps will be undone and in what order, then starts on the first. Caller holds the lock. */
  private void compensate(Run run, String reason, String error, List<String> order, Map<String, String> cut) {
    ObjectNode e = ev("compensation_started", run).put("reason", reason);
    if (error != null) e.put("error", error);
    ArrayNode steps = e.putArray("steps");
    order.forEach(steps::add);
    putCutOff(e, cut);
    emit(e);
    follow(() -> advanceUndo(run));
  }

  /** How long the undo of a step that was cut off waits for a handler that takes no notice of being interrupted. */
  private static final long STOPPING_MS = 30_000;

  /**
   * Starts the next undo, or finishes the run when none is left. One undo runs at a time, and the
   * first one to fail for good stops the rest: undoing an earlier step past a later one that is
   * still in place could leave things worse than stopping. Caller holds the lock.
   */
  private void advanceUndo(Run run) {
    if (run.status != RunStatus.COMPENSATING) return;
    for (String id : run.undoOrder) {
      UndoState u = run.state(id).undo;
      switch (u.status) {
        case COMPLETED -> { continue; }
        case RUNNING, RETRYING -> { return; }
        case FAILED -> {
          emit(ev("run_finished", run).put("status", "COMPENSATION_FAILED").put("error", "the undo of step '" + id + "' failed: " + u.error));
          evict();
          return;
        }
        case PENDING -> {
          if (paused || draining) return;   // it starts when the engine is resumed
          StepState st = run.state(id);
          if (st.cutOff != null) {
            // Undone while it is still at work, the step could take effect afterwards. It has been interrupted, and says when it has stopped.
            Attempt a = st.attempts.get(st.attempts.size() - 1);
            long wait = a.begun && !a.left ? run.undoStartedAt + STOPPING_MS - now() : 0;
            if (wait > 0) { scheduleUndo(run.id, id, wait); return; }
          }
          Defs.Step s = run.step(id);
          Filled filled = fill(s.undo().params(), run, s.id());
          if (filled.error() != null) {
            failUnfilled(run, id, u.attempt + 1, filled.error(), true);
            advanceUndo(run);
            return;
          }
          dispatchUndo(run, s, u.attempt + 1, filled);
          return;
        }
      }
    }
    emit(ev("run_finished", run).put("status", "COMPENSATED"));
    evict();
  }

  private void dispatchUndo(Run run, Defs.Step s, int attempt, Filled filled) {
    ObjectNode e = ev("undo_started", run).put("step", s.id()).put("attempt", attempt);
    e.set("params", filled.params());
    emit(e);
    String runId = run.id;
    String workflow = run.def.name();
    inflight.put(runId + "/" + s.id() + "/undo", exec.submit(() -> executeUndo(runId, workflow, s, attempt, filled.sent())));
  }

  /** Runs one attempt of a step's undo on its own thread, then records how it went. */
  private void executeUndo(String runId, String workflow, Defs.Step s, int attempt, Sent sent) {
    Defs.Undo undo = s.undo();
    Outcome o = call(workflow, handlers.get(undo.type()), new Steps.Ctx(runId, s.id(), attempt, sent.params(), true, undo.timeoutMs()), undo.timeoutMs(), sent.secrets());
    if (o == null) return;  // stopped, or the engine is closing; nothing is recorded, so a restart runs the undo again

    try { recordUndo(runId, s, attempt, o); } finally { settled(); }
  }

  private void recordUndo(String runId, Defs.Step s, int attempt, Outcome o) {
    Defs.Undo undo = s.undo();
    while (true) {   // as for a step: the result is kept until the journal takes it
      lock.lock();
      try {
        if (idle()) return;
        Run run = runs.get(runId);
        if (run == null || run.status != RunStatus.COMPENSATING) return;
        UndoState u = run.state(s.id()).undo;
        if (u == null || u.status != UndoStatus.RUNNING || u.attempt != attempt) return;
        if (o.err() == null) {
          ObjectNode e = ev("undo_completed", run).put("step", s.id()).put("attempt", attempt);
          e.set("output", o.out());
          emit(e);
        } else {
          int failures = u.failures + 1;
          long retryAt = o.retryAt(undo.retry(), failures);
          emit(ev("undo_failed", run).put("step", s.id()).put("attempt", attempt).put("error", o.err()).put("retry_at", retryAt));
          if (retryAt > 0) scheduleUndo(runId, s.id(), retryAt - now());
        }
        inflight.remove(runId + "/" + s.id() + "/undo");
        follow(() -> advanceUndo(run));
        return;
      } catch (JournalDown ex) {
        // tried again below
      } finally {
        lock.unlock();
      }
      try { Thread.sleep(JOURNAL_RETRY_MS); } catch (InterruptedException ie) { return; }
    }
  }

  private void scheduleUndo(String runId, String stepId, long delayMs) {
    if (idle()) return;
    set(runId + "/" + stepId + "/undo", timers.schedule(() -> onUndoTimer(runId, stepId), Math.max(0, delayMs), TimeUnit.MILLISECONDS));
  }

  /** Keeps a step's timer, in place of the one it had. Caller holds the lock. */
  private void set(String key, Future<?> timer) {
    Future<?> old = alarms.put(key, timer);
    if (old != null) old.cancel(false);
  }

  /** A wait that is answered in a minute may have a month to run: its timer goes with it. Caller holds the lock. */
  private void unset(String key) {
    Future<?> f = alarms.remove(key);
    if (f != null) f.cancel(false);
  }

  /** It is time to try a failed undo again. */
  private void onUndoTimer(String runId, String stepId) {
    lock.lock();
    try {
      if (idle()) return;
      Run run = runs.get(runId);
      if (run == null || run.status != RunStatus.COMPENSATING) return;
      UndoState u = run.state(stepId).undo;
      if (u != null && u.status == UndoStatus.PENDING) { advanceUndo(run); return; }   // the step it undoes has stopped, or been given long enough to
      if (u == null || u.status != UndoStatus.RETRYING) return;
      long now = now();
      if (u.wakeAt > now) { scheduleUndo(runId, stepId, u.wakeAt - now); return; }
      if (paused || draining) return;   // tried again when the engine is resumed
      Defs.Step s = run.step(stepId);
      Filled filled = fill(s.undo().params(), run, s.id());
      if (filled.error() == null) dispatchUndo(run, s, u.attempt + 1, filled);
      else { failUnfilled(run, stepId, u.attempt + 1, filled.error(), true); advanceUndo(run); }
    } catch (JournalDown ex) {
      // picked up again once the journal can be written
    } catch (RuntimeException ex) {
      System.err.println("baton: timer for the undo of " + runId + "/" + stepId + " failed: " + ex);
    } finally {
      lock.unlock();
    }
  }

  private static String message(Throwable t) {
    if (t == null) return "unknown error";
    String m = t.getMessage();
    if (t instanceof java.net.ConnectException) return "could not connect" + (m == null ? "" : ": " + m);
    if (t instanceof java.net.http.HttpTimeoutException) return "the request timed out";
    return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
  }

  private void schedule(String runId, String stepId, long delayMs) {
    if (idle()) return;
    set(runId + "/" + stepId, timers.schedule(() -> onTimer(runId, stepId), Math.max(0, delayMs), TimeUnit.MILLISECONDS));
  }

  /** A sleep ended, a wait ran out of time, or it is time to try a failed step again or to repeat one. */
  private void onTimer(String runId, String stepId) {
    lock.lock();
    try {
      if (idle()) return;
      Run run = runs.get(runId);
      if (run == null || run.status != RunStatus.RUNNING) return;
      StepState st = run.state(stepId);
      Defs.Step s = run.step(stepId);
      if (Run.mapOf(stepId) != null) {
        // Another item has failed for good, so this one is not tried again unless the run is.
        StepState map = run.steps.get(Run.mapOf(stepId));
        if (map.status != StepStatus.RUNNING || map.items.stream().anyMatch(i -> i.status == StepStatus.FAILED)) return;
      }
      long now = now();
      if ((st.status == StepStatus.WAITING || st.status == StepStatus.RETRYING) && st.wakeAt > now) {
        schedule(runId, stepId, st.wakeAt - now);
      } else if (st.status == StepStatus.WAITING && !st.repeating() && st.wakeAt > 0) {
        if ("timer".equals(st.waitKind)) {
          ObjectNode e = ev("step_completed", run).put("step", stepId).put("attempt", st.attempt);
          e.putObject("output").put("slept_ms", now - st.attempts.get(st.attempts.size() - 1).start);
          emit(e);
        } else {
          emit(ev("step_failed", run).put("step", stepId).put("attempt", st.attempt)
              .put("error", "no '" + st.signal + "' signal arrived within " + s.params().path("timeout_ms").asLong() + " ms").put("retry_at", 0));
        }
        advance(run);
      } else if ((st.status == StepStatus.RETRYING || st.repeating()) && !paused && !draining) {   // a paused engine tries again when it is resumed
        Filled filled = fill(s.params(), run, s.id());
        if (filled.error() == null) dispatch(run, s, st.attempt + 1, filled);
        else { failUnfilled(run, stepId, st.attempt + 1, filled.error(), false); advance(run); }
      }
    } catch (JournalDown ex) {
      // picked up again once the journal can be written
    } catch (RuntimeException ex) {
      System.err.println("baton: timer for " + runId + "/" + stepId + " failed: " + ex);
    } finally {
      lock.unlock();
    }
  }

  /** Gives a received signal to the step waiting for it, if there is one. */
  private void deliver(Run run, String name) {
    for (Map.Entry<String, StepState> en : run.steps.entrySet()) {
      StepState st = en.getValue();
      if (st.status == StepStatus.WAITING && "signal".equals(st.waitKind) && name.equals(st.signal)) {
        ObjectNode e = ev("step_completed", run).put("step", en.getKey()).put("attempt", st.attempt);
        e.set("output", run.signals.get(name));
        emit(e);
        return;
      }
    }
  }

  /** After the journal has been replayed: pick up everything that was in progress. */
  private void recover() {
    for (Run run : runs.values()) {
      if (run.status != RunStatus.RUNNING && run.status != RunStatus.COMPENSATING) continue;
      recoveredRuns++;
      unrecovered.add(run.id);
      if (run.status != RunStatus.RUNNING) continue;
      for (Map.Entry<String, StepState> en : run.all()) {
        StepState st = en.getValue();
        // Whether it had begun when the engine stopped was not recorded, so it may have; and it is not at work any more.
        if (st.status == StepStatus.RUNNING && st.items == null) { Attempt a = st.attempts.get(st.attempts.size() - 1); a.begun = a.left = true; }
      }
    }
    recoverRest();
  }

  /** Picks up what is left. If the journal shuts on the way, this goes on from there when it opens again. */
  private void recoverRest() {
    while (!unrecovered.isEmpty()) {
      Run run = runs.get(unrecovered.peek());
      if (run != null) recover(run);
      unrecovered.poll();
    }
  }

  private void recover(Run run) {
    if (run.status == RunStatus.COMPENSATING) {
      for (String id : run.undoOrder) {
        UndoState u = run.state(id).undo;
        if (u.status == UndoStatus.RUNNING && !inflight.containsKey(run.id + "/" + id + "/undo")) {
          // Cut off by the stop, with no result recorded: it runs again, and does not count against its retry limit.
          interruptedSteps++;
          emit(ev("undo_failed", run).put("step", id).put("attempt", u.attempt)
              .put("error", "interrupted when the engine stopped").put("interrupted", true).put("retry_at", now()));
          scheduleUndo(run.id, id, 0);
        } else if (u.status == UndoStatus.RETRYING) {
          scheduleUndo(run.id, id, u.wakeAt - now());
        }
      }
      advanceUndo(run);
      return;
    }
    if (run.status != RunStatus.RUNNING) return;
    // A run whose time ran out while the engine was stopped is not started on again only to be stopped.
    if (run.deadline() > 0 && run.deadline() <= now()) { timeOut(run); return; }
    startClock(run);
    for (Map.Entry<String, StepState> en : run.all()) {
      StepState st = en.getValue();
      String step = en.getKey();
      if (st.items != null) continue;   // a map step goes on from where its items are
      if (st.status == StepStatus.RUNNING && !inflight.containsKey(run.id + "/" + step)) {
        // The attempt was cut off by the stop. It does not count against the retry limit.
        interruptedSteps++;
        emit(ev("step_failed", run).put("step", step).put("attempt", st.attempt)
            .put("error", "interrupted when the engine stopped").put("interrupted", true).put("retry_at", now()));
        schedule(run.id, step, 0);
      } else if (st.status == StepStatus.RETRYING || (st.status == StepStatus.WAITING && st.wakeAt > 0)) {
        schedule(run.id, step, st.wakeAt - now());
      }
    }
    // A signal and its delivery are two records. If the stop came between them, the step would wait for ever for what the run already has.
    for (String name : new ArrayList<>(run.signals.keySet())) deliver(run, name);
    advance(run);
  }

  /** Forgets the oldest finished runs beyond the number to keep. Caller holds the lock. */
  private void evict() {
    while (finished.size() > retain) forget(finished.pollFirst());
  }

  /** Lets go of a run. Its events stay in the journal file until the next rewrite. */
  private void forget(String id) {
    Run r = runs.remove(id);
    if (r == null) return;
    if (r.key != null) byKey.remove(r.def.name() + "\n" + r.key, r.id);
    droppedEvents += r.history.size();
    liveEvents -= r.history.size();
  }

  private void flush() {
    try {
      sync();
      lock.lock();
      try {
        if (!closed && journalError != null && errorOnAppend && now() - probedAt >= JOURNAL_RETRY_MS) {
          probedAt = now();
          // Asked of the journal itself: an engine with nothing to write would otherwise go on saying that it cannot.
          if (journal.accepts()) journalWorks(true);
        }
        if (!idle() && heldUp && journalError == null) follow(this::pickUp);
      } finally {
        lock.unlock();
      }
      // Rewrite the journal once more than half of it describes runs that have been forgotten.
      if (droppedEvents > 5000 && droppedEvents > liveEvents && now() >= compactAfter) {
        try {
          compact();
        } catch (UncheckedIOException e) {
          compactAfter = now() + 60_000;   // not again fifty times a second: each try writes the whole journal out
          System.err.println("baton: could not rewrite the journal without the runs that have been forgotten, and will try again in a minute: " + e.getCause());
        }
      }
    } catch (JournalDown e) {
      // said once by journalFailed, not fifty times a second for as long as it lasts
    } catch (RuntimeException e) {
      System.err.println("baton: could not write the journal: " + e);
    }
  }

  /** Rewrites the journal so it holds only what is still remembered. */
  public void compact() {
    lock.lock();
    try {
      List<byte[]> records = new ArrayList<>();
      // The definition of a deleted workflow goes with the last run that needs it to be read back.
      java.util.Set<String> used = new java.util.HashSet<>();
      for (Run r : runs.values()) used.add(r.def.name());
      List<String> gone = deleted.keySet().stream().filter(n -> !used.contains(n)).toList();
      gone.forEach(deleted::remove);
      defEvents.removeIf(e -> gone.contains(e.path("def").path("name").asText()));
      for (ObjectNode e : defEvents) records.add(Json.bytes(e));
      // Past actions are kept as a record only; what they set is written once, as it stands now.
      for (ObjectNode e : audit) records.add(Json.bytes(e.deepCopy().put("t", "audit").without("hash")));
      long all = records.size() + 1L, seq = seq();
      for (Run r : runs.values()) all += r.history.size();
      records.add(Json.bytes(settings(all)));
      for (Run r : runs.values()) for (ObjectNode e : r.history) records.add(Json.bytes(e));
      journal.rewrite(records);
      if (!eras.isEmpty()) { baseSeq = seq; baseRecords = all; }
      liveEvents = records.size();
      droppedEvents = 0;
    } finally {
      lock.unlock();
    }
  }

  /** Returns once everything recorded so far is on disk. */
  public void sync() {
    boolean wrote;
    try {
      wrote = journal.sync();
    } catch (UncheckedIOException e) {
      lock.lock();
      try {
        throw new JournalDown("the engine could not confirm that its journal is on disk (" + journalFailed(e, false)
            + "); check whether this took effect before sending it again", e.getCause());
      } finally {
        lock.unlock();
      }
    }
    if (!wrote || journalError == null) return;
    lock.lock();
    try { journalWorks(false); } finally { lock.unlock(); }
  }

  /** Why the engine cannot do its work at this moment, or null if it can. Being paused is not trouble: someone chose it. */
  public String trouble() {
    if (!closed && standing != Standing.PRIMARY) return notPrimary().getMessage();
    return closed ? "the engine is shutting down" : journalError != null ? "the journal cannot be written" : null;
  }

  Journal journal() { return journal; }

  int timersSet() { return timers.getQueue().size(); }

  // ---------------------------------------------------------------- commands

  /** Checks a definition without saving it. Throws {@link Defs.Invalid} with the reason if it could not run. */
  public ObjectNode validate(JsonNode def) {
    return workflowJson(Defs.parse(def, 0, handlers), 0);
  }

  /** Saves a definition as the next version of its workflow. Runs already started keep the version they began with. */
  public ObjectNode saveWorkflow(JsonNode def) {
    ObjectNode out;
    // Checked before the lock is taken: the host of an http step may have to be looked up, and every run would wait for that.
    Defs.Workflow parsed = Defs.parse(def, 1, handlers);
    lock.lock();
    try {
      TreeMap<Integer, Defs.Workflow> versions = workflows.get(parsed.name());
      TreeMap<Integer, Defs.Workflow> before = versions != null ? versions : deleted.get(parsed.name());
      int version = before == null ? 1 : before.lastKey() + 1;
      if (versions != null && versions.lastEntry().getValue().raw().equals(def)) return workflowJson(versions.lastEntry().getValue(), versions.size());
      ObjectNode e = Json.obj().put("t", "workflow_saved").put("version", version);
      e.set("def", def.deepCopy());
      emit(e);
      out = workflowJson(workflows.get(parsed.name()).get(version), version);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  /**
   * Starts a run of the newest version of a workflow. With a key, a second call
   * with the same key returns the first run instead of starting another.
   */
  public Started start(String workflow, JsonNode input, String key) {
    Started res = startUnsynced(workflow, input, key);
    if (res.created()) sync();
    return res;
  }

  /** As {@link #start}, but returns before the run is on disk; the journal catches up within 20 ms. */
  public Started startUnsynced(String workflow, JsonNode input, String key) {
    Started res;
    lock.lock();
    try {
      TreeMap<Integer, Defs.Workflow> versions = workflows.get(workflow);
      if (versions == null) throw new NotFound("there is no workflow called '" + workflow + "'");
      if (key != null && (key.isBlank() || key.length() > 200)) throw new IllegalArgumentException("'key' must be 1 to 200 characters");
      if (Json.tooDeep(input)) throw new IllegalArgumentException("the input is nested more than " + Json.MAX_DEPTH + " levels deep");
      if (key != null) {
        Run existing = runs.get(byKey.getOrDefault(workflow + "\n" + key, ""));
        if (existing != null) return new Started(summary(existing), false);
      }
      if (pausedWorkflows.containsKey(workflow))
        throw new Conflict("the workflow '" + workflow + "' is paused, so no new run of it was started; resume it to start runs again");
      Defs.Workflow def = versions.lastEntry().getValue();
      String id = newRunId();
      ObjectNode e = Json.obj().put("t", "run_started").put("run", id).put("workflow", def.name()).put("version", def.version());
      e.set("input", input == null ? NullNode.instance : input);
      if (key != null) e.put("key", key);
      emit(e);
      Run run = runs.get(id);
      startClock(run);
      follow(() -> advance(run));   // the run is recorded: refusing the call now would have it started twice
      res = new Started(summary(run), true);
    } finally {
      lock.unlock();
    }
    return res;
  }

  /**
   * The time plus five random characters. Thousands of runs can start in the same millisecond,
   * so an id that is already taken is drawn again rather than replacing the run that has it.
   */
  private String newRunId() {
    while (true) {
      byte[] rnd = new byte[5];
      random.nextBytes(rnd);
      StringBuilder id = new StringBuilder("run_").append(Long.toString(now(), 36));
      for (byte b : rnd) id.append(Character.forDigit((b & 0xff) % 36, 36));
      if (!runs.containsKey(id.toString())) return id.toString();
    }
  }

  /** Sends a named signal to a run. A step waiting for it continues; otherwise it is kept for a step that will. */
  public ObjectNode signal(String runId, String name, JsonNode payload) {
    ObjectNode out;
    lock.lock();
    try {
      Run run = need(runId);
      if (name == null || name.isBlank()) throw new IllegalArgumentException("a signal needs a 'name'");
      if (name.length() > MAX_SIGNAL_NAME) throw new IllegalArgumentException("a signal's 'name' can be at most " + MAX_SIGNAL_NAME + " characters");
      // The payload becomes the output of the step that waits for it, and is held to the same limit as any other output.
      if (payload != null && Json.bytes(payload).length > MAX_OUTPUT_BYTES)
        throw new IllegalArgumentException("the signal's payload is larger than 256 KB, the most a step's output can be");
      if (Json.tooDeep(payload)) throw new IllegalArgumentException("the signal's payload is nested more than " + Json.MAX_DEPTH + " levels deep");
      if (run.status != RunStatus.RUNNING) throw new Conflict("this run " + said(run.status) + " and no longer accepts signals");
      unheard(run, name);
      if (run.signals.containsKey(name))
        throw new Conflict("a '" + name + "' signal is already being kept for a step that has not started, so this one was not delivered");
      ObjectNode e = ev("signal", run).put("name", name);
      e.set("payload", payload == null ? NullNode.instance : payload);
      emit(e);
      follow(() -> { deliver(run, name); advance(run); });
      out = summary(run);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  /**
   * Refuses a signal that no step of the run can take, or can take any more. It would be kept and never used, and
   * whoever sent 'aprove' would be told it had worked while the run went on waiting for 'approve'; so would whoever
   * sent a refusal just after someone else had approved.
   */
  private static void unheard(Run run, String name) {
    List<String> names = new ArrayList<>();
    String taken = null;
    for (Defs.Step s : run.def.steps()) {
      if (!s.type().equals("wait")) continue;
      StepState st = run.steps.get(s.id());
      String waited = st.signal != null ? st.signal : s.params().path("signal").asText();
      boolean over = st.status != StepStatus.PENDING && st.status != StepStatus.WAITING;
      // A name built from the run's data is only known when the step starts.
      if (!over && (waited.equals(name) || (st.signal == null && waited.contains("{{")))) return;
      if (waited.equals(name)) taken = "step '" + s.id() + "' " + switch (st.status) {
        case COMPLETED -> "has already had its '" + name + "' signal";
        case SKIPPED -> "waits for '" + name + "' but was skipped";
        default -> "no longer waits for '" + name + "'";
      };
      if (!names.contains(waited)) names.add(waited);
    }
    if (taken != null) throw new Conflict(taken + ", so this one was not delivered");
    if (names.isEmpty()) throw new IllegalArgumentException("no step of this run waits for a signal, so '" + name + "' could not be delivered");
    throw new IllegalArgumentException("no step of this run waits for a signal called '" + name + "'; it waits for "
        + String.join(" and ", names.stream().map(n -> "'" + n + "'").toList()));
  }

  /** Stops a run. Its completed steps are undone if the workflow undoes automatically. */
  public ObjectNode cancel(String runId) { return cancel(runId, null); }

  /**
   * Stops a run. Steps in the middle of running are interrupted. One that has an undo may have taken effect all the
   * same, and is undone with the completed ones, unless its undo needs what the step would have returned.
   *
   * @param undo whether to undo what the run has done; null for the workflow's own setting.
   *             Cancelling a run that is already undoing stops the undoing where it is.
   */
  public ObjectNode cancel(String runId, Boolean undo) {
    ObjectNode out;
    lock.lock();
    try {
      Run run = need(runId);
      cancel(run, undo);
      out = summary(run);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  private void cancel(Run run, Boolean undo) {
    RunStatus before = run.status;
    if (before != RunStatus.COMPENSATING && before != RunStatus.RUNNING)
      throw new Conflict("this run has already " + (run.status == RunStatus.CANCELLED ? "been cancelled" : "finished"));
    ending(run, () -> {
      if (before == RunStatus.COMPENSATING) {
        for (String id : run.undoOrder) {
          UndoState u = run.state(id).undo;
          if (u.status == UndoStatus.RUNNING || u.status == UndoStatus.RETRYING)
            emit(ev("undo_failed", run).put("step", id).put("attempt", u.attempt)
                .put("error", "stopped before it finished").put("interrupted", true).put("retry_at", 0));
        }
        emit(ev("run_finished", run).put("status", "COMPENSATION_FAILED").put("error", "the undoing was stopped before it finished"));
        evict();
      } else {
        Map<String, String> cut = cutOff(run, "the run was cancelled");
        List<String> order = (undo != null ? undo : run.def.autoCompensate()) ? undoOrder(run, cut) : List.of();
        if (!order.isEmpty()) compensate(run, "CANCELLED", null, order, cut);
        else finish(run, "CANCELLED", null, cut);
      }
    });
  }

  /**
   * Continues a run that stopped short. A failed run carries on from the steps that failed; steps that
   * completed are not run again. A run whose undoing failed carries on undoing from the undo that failed;
   * undos that completed are not run again. A run that was undone cannot be continued.
   */
  public ObjectNode retry(String runId) {
    ObjectNode out;
    lock.lock();
    try {
      Run run = need(runId);
      retry(run);
      out = summary(run);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  private void retry(Run run) {
    if (run.status == RunStatus.COMPENSATION_FAILED) {
      emit(ev("compensation_resumed", run));
      follow(() -> advanceUndo(run));
    } else if (run.status == RunStatus.COMPENSATED) {
      throw new Conflict("this run's completed steps have been undone, so there is nothing to continue from; start a new run");
    } else if (run.status != RunStatus.FAILED) {
      throw new Conflict("only a failed run can be retried; this one " + said(run.status));
    } else {
      emit(ev("run_retried", run));
      startClock(run);
      follow(() -> advance(run));
    }
  }

  /**
   * Undoes the completed steps of a run that stopped as failed or cancelled without undoing them:
   * one from a workflow whose compensation is manual, or one cancelled with the undo turned off.
   */
  public ObjectNode compensate(String runId) {
    ObjectNode out;
    lock.lock();
    try {
      Run run = need(runId);
      switch (run.status) {
        case FAILED, CANCELLED -> { }
        case RUNNING -> throw new Conflict("this run is still running; cancel it to undo its steps");
        case COMPENSATION_FAILED -> throw new Conflict("this run's undoing failed part of the way; retry it to carry on");
        default -> throw new Conflict("only a failed or cancelled run can be undone; this one " + said(run.status));
      }
      Map<String, String> cut = cutOff(run, null);
      List<String> order = undoOrder(run, cut);
      if (order.isEmpty()) throw new Conflict("none of this run's completed steps has an undo");
      compensate(run, run.status.name(), null, order, cut);
      out = summary(run);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  // ---------------------------------------------------------------- administration

  private static final int MAX_AUDIT = 2000;

  /** Keeps an administrative action for the audit trail, and lets go of the oldest beyond the number kept. */
  private void remember(ObjectNode e) {
    audit.add(e);
    while (audit.size() > MAX_AUDIT) { audit.pollFirst(); droppedEvents++; liveEvents--; }
  }

  /** What an administrative action changes. Like every other event it is applied live and again on replay. */
  private void applyAdmin(ObjectNode e) {
    JsonNode d = e.path("detail");
    switch (e.path("action").asText()) {
      case "engine.pause" -> { paused = true; pausedAt = e.path("ts").asLong(); pausedBy = e.path("by").asText(); slots.hold(true); }
      case "engine.resume" -> { paused = false; pausedAt = 0; pausedBy = null; slots.hold(draining); }
      case "workflow.pause" -> pausedWorkflows.put(d.path("workflow").asText(), Json.obj().put("at", e.path("ts").asLong()).put("by", e.path("by").asText()));
      case "workflow.resume" -> pausedWorkflows.remove(d.path("workflow").asText());
      case "workflow.delete" -> dropWorkflow(d.path("workflow").asText());
      case "limits.set" -> {
        Integer max = d.path("max_steps").isInt() ? d.get("max_steps").intValue() : null;
        if (d.path("workflow").isTextual()) limitWorkflow(d.get("workflow").textValue(), max);
        else limitAll(max);
      }
      case "key.create" -> {
        keys.put(d.path("id").asText(), new AccessKey(d.path("id").asText(), d.path("name").asText(), d.path("prefix").asText(),
            HexFormat.of().parseHex(e.path("hash").asText()), e.path("ts").asLong(), e.path("by").asText(), Role.recorded(d.path("role"))));
        publishKeys();
      }
      case "key.revoke" -> { keys.remove(d.path("id").asText()); publishKeys(); }
      // Finished runs that had ended by the moment given are forgotten, here and whenever the journal is read again.
      case "standby.join" -> {
        standbyId = d.path("server").asText();
        if (eras.isEmpty()) eras.add(era(d.get("era")));
      }
      case "standby.forget" -> standbyId = null;
      case "engine.promote" -> { eras.add(era(d.get("era"))); standbyId = null; }
      case "runs.purge" -> {
        long before = d.path("before").asLong();
        for (String id : new ArrayList<>(finished)) {
          Run r = runs.get(id);
          if (r != null && r.endedAt <= before) { finished.remove(id); forget(id); }
        }
      }
      default -> { }
    }
  }

  private void dropWorkflow(String name) {
    TreeMap<Integer, Defs.Workflow> versions = workflows.remove(name);
    if (versions != null) deleted.put(name, versions);
    pausedWorkflows.remove(name);
    limitWorkflow(name, null);
  }

  private void limitAll(Integer max) {
    maxSteps = max;
    slots.limit(max == null ? workers : max);
  }

  private void limitWorkflow(String workflow, Integer max) {
    if (max == null) workflowLimits.remove(workflow); else workflowLimits.put(workflow, max);
    slots.limit(workflow, max == null ? Slots.UNLIMITED : max);
  }

  /**
   * Everything an administrator has set, as one record: what compaction writes in place of the actions that set it.
   *
   * @param records how many records the rewritten journal will begin with, this one included
   */
  private ObjectNode settings(long records) {
    ObjectNode e = Json.obj().put("t", "settings").put("ts", now()).put("paused", paused);
    if (paused) e.put("paused_at", pausedAt).put("paused_by", pausedBy);
    ObjectNode pw = e.putObject("paused_workflows");
    pausedWorkflows.forEach((name, v) -> pw.set(name, v));
    if (maxSteps != null) e.put("max_steps", maxSteps);
    if (!deleted.isEmpty()) { ArrayNode del = e.putArray("deleted_workflows"); deleted.keySet().forEach(del::add); }
    ObjectNode wl = e.putObject("workflow_limits");
    workflowLimits.forEach(wl::put);
    ArrayNode ks = e.putArray("keys");
    for (AccessKey k : keys.values())
      ks.addObject().put("id", k.id()).put("name", k.name()).put("prefix", k.prefix()).put("hash", HexFormat.of().formatHex(k.hash()))
          .put("created_at", k.createdAt()).put("created_by", k.createdBy()).put("role", k.role().word());
    if (!eras.isEmpty()) {
      ObjectNode j = e.putObject("journal").put("seq", seq()).put("records", records);
      if (standbyId != null) j.put("standby", standbyId);
      ArrayNode es = j.putArray("eras");
      for (Era one : eras) es.add(eraJson(one));
    }
    return e;
  }

  private void applySettings(ObjectNode e) {
    paused = e.path("paused").asBoolean(false);
    slots.hold(paused);
    pausedAt = e.path("paused_at").asLong(0);
    for (JsonNode name : e.path("deleted_workflows")) dropWorkflow(name.asText());
    pausedBy = e.path("paused_by").isTextual() ? e.get("paused_by").textValue() : null;
    pausedWorkflows.clear();
    e.path("paused_workflows").fields().forEachRemaining(en -> pausedWorkflows.put(en.getKey(), (ObjectNode) en.getValue()));
    limitAll(e.path("max_steps").isInt() ? e.get("max_steps").intValue() : null);
    for (String name : new ArrayList<>(workflowLimits.keySet())) limitWorkflow(name, null);
    e.path("workflow_limits").fields().forEachRemaining(en -> limitWorkflow(en.getKey(), en.getValue().intValue()));
    keys.clear();
    for (JsonNode k : e.path("keys"))
      keys.put(k.path("id").asText(), new AccessKey(k.path("id").asText(), k.path("name").asText(), k.path("prefix").asText(),
          HexFormat.of().parseHex(k.path("hash").asText()), k.path("created_at").asLong(), k.path("created_by").asText(), Role.recorded(k.path("role"))));
    publishKeys();
    JsonNode j = e.get("journal");
    if (j != null) {
      baseSeq = j.path("seq").asLong();
      baseRecords = j.path("records").asLong();
      eras.clear();
      for (JsonNode one : j.path("eras")) eras.add(era(one));
      standbyId = j.path("standby").isTextual() ? j.get("standby").textValue() : null;
    }
  }

  /** While a standby reads a new copy of the journal the old keys stay in force: with none at all, for that moment, anyone could read it. */
  private void publishKeys() { if (!replacing) keyList = List.copyOf(keys.values()); }

  /** Records an administrative action, which also applies it. The caller holds the lock. */
  private void admin(String action, String by, String text, ObjectNode detail) { emit(adminEvent(action, by, text, detail)); }

  private static ObjectNode adminEvent(String action, String by, String text, ObjectNode detail) {
    ObjectNode e = Json.obj().put("t", "admin").put("action", action).put("by", by == null || by.isBlank() ? "unknown" : by).put("text", text);
    if (detail != null) e.set("detail", detail);
    return e;
  }

  /**
   * Stops the engine starting anything: no step, retry or undo begins until it is resumed. Steps that are
   * running finish and are recorded, signals are kept, and new runs are accepted and wait. The pause is in
   * the journal, so an engine that is stopped while paused is still paused when it starts again.
   *
   * @param by who asked, for the audit trail
   */
  public ObjectNode pauseEngine(String by) {
    lock.lock();
    try {
      if (paused) throw new Conflict("the engine is already paused");
      admin("engine.pause", by, "Paused the engine", null);
    } finally {
      lock.unlock();
    }
    sync();
    return Json.obj().put("paused", true);
  }

  /** Lets the engine start steps again, and starts everything that became ready while it was paused. */
  public ObjectNode resumeEngine(String by) {
    lock.lock();
    try {
      if (!paused) throw new Conflict("the engine is not paused");
      admin("engine.resume", by, "Resumed the engine", null);
      follow(this::goOn);
    } finally {
      lock.unlock();
    }
    sync();
    return Json.obj().put("paused", false);
  }

  /** Starts everything that became ready while nothing was being started. */
  private void goOn() {
    for (Run run : new ArrayList<>(runs.values())) {
      if (run.status == RunStatus.RUNNING) {
        // A retry, or a repeat, whose time came during the pause was left alone; its timer is set again and fires at once.
        for (Map.Entry<String, StepState> en : run.all())
          if (en.getValue().status == StepStatus.RETRYING || en.getValue().repeating()) schedule(run.id, en.getKey(), en.getValue().wakeAt - now());
        advance(run);
      } else if (run.status == RunStatus.COMPENSATING) {
        for (String id : run.undoOrder) if (run.state(id).undo.status == UndoStatus.RETRYING) scheduleUndo(run.id, id, run.state(id).undo.wakeAt - now());
        advanceUndo(run);
      }
    }
  }

  /** Refuses new runs of one workflow until it is resumed. Runs of it that have started carry on. */
  public ObjectNode pauseWorkflow(String name, String by) {
    lock.lock();
    try {
      if (!workflows.containsKey(name)) throw new NotFound("there is no workflow called '" + name + "'");
      if (pausedWorkflows.containsKey(name)) throw new Conflict("the workflow '" + name + "' is already paused");
      admin("workflow.pause", by, "Paused the workflow '" + name + "'", Json.obj().put("workflow", name));
    } finally {
      lock.unlock();
    }
    sync();
    return Json.obj().put("workflow", name).put("paused", true);
  }

  public ObjectNode resumeWorkflow(String name, String by) {
    lock.lock();
    try {
      if (!workflows.containsKey(name)) throw new NotFound("there is no workflow called '" + name + "'");
      if (!pausedWorkflows.containsKey(name)) throw new Conflict("the workflow '" + name + "' is not paused");
      admin("workflow.resume", by, "Resumed the workflow '" + name + "'", Json.obj().put("workflow", name));
    } finally {
      lock.unlock();
    }
    sync();
    return Json.obj().put("workflow", name).put("paused", false);
  }

  /**
   * Deletes a workflow, so that no run of it can be started. The runs that are remembered stay, and can still be
   * read, retried and undone; the definition is kept for them, and leaves the journal with the last of them.
   */
  public ObjectNode deleteWorkflow(String name, String by) {
    ObjectNode out;
    lock.lock();
    try {
      if (!workflows.containsKey(name)) throw new NotFound("there is no workflow called '" + name + "'");
      int active = 0, kept = 0;
      for (Run r : runs.values())
        if (r.def.name().equals(name)) { if (r.status == RunStatus.RUNNING || r.status == RunStatus.COMPENSATING) active++; else kept++; }
      if (active > 0)
        throw new Conflict("the workflow '" + name + "' has " + count(active, "run") + " in progress, so it was not deleted; cancel "
            + (active == 1 ? "it or let it" : "them or let them") + " finish first, and pause the workflow to have no more started meanwhile");
      admin("workflow.delete", by, "Deleted the workflow '" + name + "'", Json.obj().put("workflow", name));
      out = Json.obj().put("workflow", name).put("deleted", true).put("runs_kept", kept);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  /**
   * Sets how many steps may run at the same moment, from now on and after a restart.
   *
   * @param workflow the workflow the limit is for, or null for the limit across all of them
   * @param max      1 to 10,000; or null to go back to no limit for a workflow, or to the number the engine was started with
   */
  public ObjectNode setLimit(String workflow, Integer max, String by) {
    lock.lock();
    try {
      if (workflow != null && !workflows.containsKey(workflow)) throw new NotFound("there is no workflow called '" + workflow + "'");
      if (max != null && (max < 1 || max > 10_000)) throw new IllegalArgumentException("'max_steps' must be a whole number from 1 to 10000, or null to remove the limit");
      ObjectNode d = Json.obj();
      if (workflow != null) d.put("workflow", workflow);
      if (max != null) d.put("max_steps", max); else d.putNull("max_steps");
      String text = workflow == null
          ? (max == null ? "Set the limit on steps running at once back to the start-up value of " + workers : "Set the limit on steps running at once to " + max)
          : (max == null ? "Removed the limit on steps of '" + workflow + "' running at once" : "Set the limit on steps of '" + workflow + "' running at once to " + max);
      admin("limits.set", by, text, d);
    } finally {
      lock.unlock();
    }
    sync();
    return limits();
  }

  /** The limits and how much of each is in use at this moment. */
  public ObjectNode limits() {
    lock.lock();
    try {
      ObjectNode o = Json.obj().put("max_steps", slots.max()).put("default_max_steps", workers).put("overridden", maxSteps != null)
          .put("running", slots.running()).put("queued", slots.queued());
      ObjectNode per = o.putObject("workflows");
      for (String name : workflows.keySet()) {
        ObjectNode w = per.putObject(name);
        if (workflowLimits.containsKey(name)) w.put("max_steps", workflowLimits.get(name)); else w.putNull("max_steps");
        w.put("running", slots.running(name)).put("queued", slots.queued(name));
      }
      return o;
    } finally {
      lock.unlock();
    }
  }

  // ---------------------------------------------------------------- a primary and its standby

  private static Era era(JsonNode e) { return new Era(e.path("id").asText(), e.path("number").asInt(), e.path("after").asLong(), e.path("sign").asText("")); }

  private static ObjectNode eraJson(Era e) { return Json.obj().put("id", e.id()).put("number", e.number()).put("after", e.after()).put("sign", e.sign()); }

  private Era last() { return eras.isEmpty() ? new Era("", 0, 0, "") : eras.get(eras.size() - 1); }

  private String token() { byte[] b = new byte[8]; random.nextBytes(b); return HexFormat.of().formatHex(b); }

  /** How many records have been written since the journal was begun, those that a rewrite has dropped included. */
  private long seq(long records) { return records <= baseRecords ? baseSeq : baseSeq + records - baseRecords; }

  private long seq() { return seq(journal.count()); }

  /** The name this server had as a standby, which the era it began by its promotion is signed with. */
  private String serverId() { return mark != null ? mark.server() : last().sign().replaceFirst("/.*", ""); }

  public Standing standingNow() { return standing; }

  /** Whether the server to follow was named and is not followed, because this one has since been promoted in its place. */
  boolean keptPrimary() { return keptPrimary; }

  /** Works out from the journal, and the file beside it, whether this engine may do any work. */
  private void takeStand(Path folder, Following following) throws IOException {
    if (folder == null) return;
    mark = Mark.read(folder);
    // Promoted, and stopped before the file could be taken away: the journal has the last word.
    if (mark != null && last().sign().equals(mark.server() + "/" + last().number())) { Mark.delete(folder); mark = null; }
    if (following == null) {
      if (mark != null && mark.standby())
        throw new IOException("this folder holds a standby's copy of the journal of " + mark.primary() + ", so it is not started as an engine of its own: start it with --follow " + mark.primary() + ", and promote it if it is to take over");
      standing = mark != null ? Standing.SUPERSEDED : standbyId != null ? Standing.HELD : Standing.PRIMARY;
      return;
    }
    if (mark == null && last().number() > 1) {   // promoted here; started as before, it must not go back to following the server it replaced
      keptPrimary = true;
      standing = standbyId != null ? Standing.HELD : Standing.PRIMARY;
      return;
    }
    if (mark == null && journal.count() > 0 && eras.isEmpty())
      throw new IOException("this folder holds the journal of an engine that has never had a standby, and following " + following.primary() + " would replace it; give the standby a folder of its own");
    String server = mark != null && mark.standby() ? mark.server() : "srv_" + token();
    mark = new Mark("standby", server, following.primary().toString(), 0);
    mark.write(folder);
    standing = Standing.STANDBY;
  }

  private NotPrimary notPrimary() {
    return new NotPrimary(switch (standing) {
      case STANDBY -> "this server is a standby: it follows " + mark.primary() + ", starts nothing and takes no changes; send them there, or promote this server if that one is gone";
      case SUPERSEDED -> "another server has been promoted in place of this one, so this one starts nothing and takes no changes; start it with --follow and that server's address to make it the standby";
      default -> "this server had a standby when it last ran, and has not heard from it since it started, so it does not know whether the standby was promoted meanwhile; "
          + "it starts nothing and takes no changes until the standby calls, or until it is promoted itself";
    });
  }

  /** Throws unless this engine is the one that does the work. */
  void needPrimary() { if (standing != Standing.PRIMARY) throw notPrimary(); }

  /** Which server this is to the journal, and how the other one is. */
  public ObjectNode standing() {
    lock.lock();
    try {
      ObjectNode o = Json.obj().put("role", standing.word()).put("era", last().number()).put("records", seq());
      if (standing != Standing.PRIMARY) o.put("why", notPrimary().getMessage());
      if (standing == Standing.STANDBY) o.set("primary", link == null ? Json.obj() : link.view(seq()));
      if (standbyId != null && (standing == Standing.PRIMARY || standing == Standing.HELD)) {
        ObjectNode s = o.putObject("standby").put("id", standbyId).put("connected", standbyNear()).put("heard_at", heardAt);
        if (heardAt > 0) s.put("behind", Math.max(0, seq() - heardSeq));
      }
      if (standing == Standing.PRIMARY && link != null && link.problem() != null) o.put("other_not_told", link.problem());
      return o;
    } finally {
      lock.unlock();
    }
  }

  /** Whether the standby has called lately. It calls again at least this often. */
  private boolean standbyNear() { return heardAt > 0 && now() - heardAt < Standby.WAIT_MS + 5000; }

  /** What a standby says of itself when it calls. */
  record Position(String server, String era, long seq, Integer crc) {}

  Position position() {
    lock.lock();
    try {
      // After a rewrite the last record is no longer the one it was, and says nothing about what came before it.
      return new Position(mark.server(), last().id(), seq(), journal.count() > baseRecords ? journal.lastCrc() : null);
    } finally {
      lock.unlock();
    }
  }

  String history() { lock.lock(); try { return eras.isEmpty() ? "" : eras.get(0).id(); } finally { lock.unlock(); } }

  int eraNumber() { lock.lock(); try { return last().number(); } finally { lock.unlock(); } }

  /** Records for a standby, how many there are in all, and whether this server still works as the primary. */
  record Feed(byte[] frames, long seq, boolean working) {}

  /** A part of the journal file for a standby that needs all of it. */
  record Part(byte[] bytes, long generation, long size) {}

  /** The standby cannot go on from where it is. 'why' is empty, behind, diverged, or ahead: then it has records that this server has lost. */
  static final class NeedsCopy extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final transient ObjectNode body;
    NeedsCopy(ObjectNode body) { super("the standby cannot go on from where it is"); this.body = body; }
  }

  private NeedsCopy needsCopy(String why) {
    return new NeedsCopy(Json.obj().put("error", "this server's journal does not go on from there, so a full copy is needed").put("why", why)
        .put("history", history()).put("era", last().id()).put("number", last().number()));
  }

  private void mayFeed(String server) {
    if (closed) throw new Closed();
    if (!journal.onDisk()) throw new Conflict("this server keeps everything in memory, so it has no journal to follow");
    if (standing == Standing.STANDBY) throw notPrimary();
    if (standing == Standing.SUPERSEDED && !server.equals(mark.server())) throw notPrimary();
    if (standbyId != null && !standbyId.equals(server))
      throw new Conflict("this server already has a standby, and can have only one; if that one is gone for good, and was never promoted, make room with DELETE /api/admin/standby");
  }

  /** A standby is calling as a standby, so it has not been promoted: if that was what this server was waiting to hear, it goes to work. */
  private void heard(String server, long seq, String who) {
    if (standbyId == null) {
      ObjectNode d = Json.obj().put("server", server);
      if (eras.isEmpty()) d.set("era", eraJson(new Era(token(), 1, 0, "")));
      admin("standby.join", who, "A standby began to follow this server", d);
    }
    heardAt = now();
    heardSeq = seq;
    if (standing != Standing.HELD) return;
    standing = Standing.PRIMARY;
    System.err.println("baton: the standby has called and was not promoted, so this server carries on as the primary");
    toWork();
  }

  private void toWork() {
    draining = false;
    slots.hold(paused);
    loadedWorkflows = workflows.size();
    loadedRuns = runs.size();
    pausedAtOpen = paused;
    follow(this::recover);
    synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
  }

  /**
   * What a standby asks for again and again: the records after those it has, waiting for one if there is none yet.
   * By asking it confirms that it has the ones before on its own disk.
   */
  Feed feed(Position at, long maxWaitMs, String who) throws InterruptedException {
    long generation, index;
    lock.lock();
    try {
      mayFeed(at.server());
      if (at.era().isEmpty()) { heard(at.server(), 0, who); throw needsCopy("empty"); }
      int n = -1;
      for (int i = 0; i < eras.size(); i++) if (eras.get(i).id().equals(at.era())) n = i;
      if (n < 0) throw needsCopy("diverged");
      boolean now = n == eras.size() - 1;
      if (at.seq() > (now ? seq() : eras.get(n + 1).after())) throw needsCopy(now ? "ahead" : "diverged");
      index = baseRecords + at.seq() - baseSeq;
      if (at.crc() != null && at.seq() > baseSeq && journal.checksumOf(index) != at.crc()) throw needsCopy(now ? "ahead" : "diverged");
      heard(at.server(), at.seq(), who);
      if (at.seq() < baseSeq) throw needsCopy("behind");
      generation = journal.generation();
    } finally {
      lock.unlock();
    }
    journal.awaitSynced(index, maxWaitMs, () -> standing == Standing.PRIMARY);
    byte[] frames = journal.frames(generation, index, Standby.BATCH);   // none if the journal was rewritten just now; it asks again
    return new Feed(frames, syncedSeq(), standing == Standing.PRIMARY);
  }

  private long syncedSeq() { lock.lock(); try { return seq(journal.synced()); } finally { lock.unlock(); } }

  /** @param generation as the part before gave it, or -1 for the first */
  Part part(String server, long generation, long from, String who) {
    lock.lock();
    try {
      mayFeed(server);
      if (from == 0) { heard(server, 0, who); sync(); generation = journal.generation(); }
      else heardAt = now();
    } finally {
      lock.unlock();
    }
    byte[] b = journal.part(generation, from, Standby.BATCH);
    if (b == null) throw new Conflict("the journal was rewritten while it was being copied; begin again");
    return new Part(b, generation, journal.syncedBytes());
  }

  /** Adds records of the primary to this standby's journal, exactly as they are, and applies them. They are on disk when this returns. */
  void receive(List<byte[]> records) {
    lock.lock();
    try {
      if (closed) throw new Closed();
      if (standing != Standing.STANDBY) throw new IllegalStateException("not a standby");
      for (byte[] r : records) {
        ObjectNode e = (ObjectNode) Json.parse(r);
        // Found out before it is written: a step type that only the primary has could not be read back either.
        if (e.path("t").asText().equals("workflow_saved")) Defs.parse(e.get("def"), e.get("version").asInt(), handlers, false);
        try {
          journal.append(r);
        } catch (UncheckedIOException ex) {
          throw new JournalDown("this standby cannot write its journal (" + journalFailed(ex, true) + ")", ex.getCause());
        }
        journalWorks(true);
        apply(e);
        liveEvents++;
        if (e.path("t").asText().equals("run_finished")) evict();
      }
      synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
    } finally {
      lock.unlock();
    }
    sync();
  }

  /**
   * Puts a full copy of the primary's journal in place of this standby's own.
   *
   * @param keep whether the old one has records the copy does not, in which case it is kept beside it under another name
   * @return what the old file is called now, or null
   */
  Path replace(Path copy, boolean keep) throws IOException {
    lock.lock();
    try {
      if (closed) throw new Closed();
      if (standing != Standing.STANDBY) throw new IllegalStateException("not a standby");
      Path aside = keep ? journal.path().resolveSibling(journal.path().getFileName() + ".superseded-" + now()) : null;
      replacing = true;
      try {
        journal.replace(copy, aside, this::forgetAll, bytes -> { apply((ObjectNode) Json.parse(bytes)); liveEvents++; });
        settle();
      } finally {
        replacing = false;
        publishKeys();
      }
      synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
      return aside;
    } finally {
      lock.unlock();
    }
  }

  private void forgetAll() {
    workflows.clear(); deleted.clear(); defEvents.clear(); runs.clear(); byKey.clear(); finished.clear(); audit.clear(); keys.clear();
    eras.clear(); standbyId = null; baseSeq = baseRecords = 0; liveEvents = droppedEvents = 0;
    paused = false; pausedAt = 0; pausedBy = null; pausedWorkflows.clear();
    limitAll(null);
    for (String name : new ArrayList<>(workflowLimits.keySet())) limitWorkflow(name, null);
  }

  /** How long a primary that is asked to step down lets the steps that are running finish first. */
  static final long STEP_DOWN_MS = 5000;

  /**
   * Another server takes this one's place. Asked by its standby before it is promoted, this one starts nothing new,
   * gives the running steps a moment to finish, and stops; the answer says how many records the standby has to have.
   * Told by a server that was promoted already, it stops at once: every step it still did would be done twice.
   *
   * @param promoted the number of the era the other server has begun, or 0 if it has not been promoted yet
   */
  ObjectNode stepDown(String server, String history, int promoted) throws InterruptedException {
    lock.lock();
    try {
      if (closed) throw new Closed();
      if (eras.isEmpty() || !eras.get(0).id().equals(history)) throw new Conflict("this server holds another journal than the one that is being taken over, so it did not step down");
      if (promoted > 0) {
        if (standing == Standing.STANDBY || (standing == Standing.SUPERSEDED && mark.server().equals(server))) return steppedDown();
        if (promoted <= Math.max(last().number(), mark == null ? 0 : mark.era()))
          throw new Conflict("this server was promoted as well, in era " + last().number() + " to the other's " + promoted + ", so it did not step down; stop one of the two");
        giveWay(server, promoted);
        return steppedDown();
      }
      if (standing == Standing.SUPERSEDED && mark.server().equals(server)) return steppedDown();
      if (standing == Standing.STANDBY || standing == Standing.SUPERSEDED) throw new Conflict("this server is not the primary: " + notPrimary().getMessage());
      if (!server.equals(standbyId)) throw new Conflict("the server that asked is not this one's standby, so it did not step down");
    } finally {
      lock.unlock();
    }
    try {
      if (standing == Standing.PRIMARY) drain(STEP_DOWN_MS);
    } catch (InterruptedException e) {
      lock.lock();
      try { draining = false; slots.hold(paused); follow(this::goOn); } finally { lock.unlock(); }
      throw e;
    }
    lock.lock();
    try {
      if (closed) throw new Closed();
      if (standing == Standing.PRIMARY || standing == Standing.HELD) giveWay(server, last().number() + 1);
      return steppedDown();
    } finally {
      lock.unlock();
    }
  }

  private ObjectNode steppedDown() { return Json.obj().put("role", standing.word()).put("records", syncedSeq()); }

  private void giveWay(String server, int number) {
    try { sync(); } catch (JournalDown e) { /* what is not on disk was never confirmed to anyone, and is not sent */ }
    mark = new Mark("superseded", server, null, number);
    // Not written, it changes nothing: started again with a standby in its journal, this server waits to hear from it.
    try { mark.write(journal.path().toAbsolutePath().getParent()); }
    catch (IOException e) { System.err.println("baton: could not note beside the journal that this server was replaced: " + e.getMessage()); }
    standing = Standing.SUPERSEDED;
    journal.wake();   // a standby that is waiting for more hears of it at once
    slots.hold(true);
    for (Map<String, Future<?>> all : List.of(inflight, alarms, limits)) { for (Future<?> f : all.values()) f.cancel(all == inflight); all.clear(); }
    unrecovered.clear();
    System.err.println("baton: another server has taken this one's place as the primary; this one starts nothing more and takes no changes");
    synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
  }

  /**
   * Makes this server the primary. A standby first asks the primary to step down and fetches what it still lacks; if
   * that one does not answer, whoever asks has to say that it is stopped, because nothing here can find out.
   *
   * @param otherStopped that the other server is stopped and will stay so, or has been cut off
   */
  public ObjectNode promote(boolean otherStopped, String by) {
    synchronized (promoting) {
      if (closed) throw new Closed();
      Standing was = standing;
      if (was == Standing.PRIMARY) throw new Conflict("this server is the primary already");
      if (was != Standing.STANDBY) {
        if (!otherStopped) throw new Conflict("this server cannot ask its standby whether that one has been promoted: it is the standby that calls. Make sure that it is stopped, or is not the primary, and send {\"other_stopped\": true}");
        if (link != null) link.pause();
        ObjectNode out = promoted(by, "Promoted this server to primary; the other one was said to be stopped");
        if (link != null) link.tell(serverId(), eraNumber());
        return out;
      }
      if (history().isEmpty()) throw new Conflict("this standby has not had a copy of the primary's journal yet, so it has nothing to carry on with");
      link.pause();
      try {
        String undone = link.takeOver();
        if (undone != null && !otherStopped) throw new Conflict(undone);
        ObjectNode out = promoted(by, undone == null ? "Promoted this server to primary; the one before stepped down, and nothing is missing"
            : "Promoted this server to primary without the one before, which was said to be stopped");
        if (undone != null) link.tell(serverId(), eraNumber());
        return out.put("handed_over", undone == null);
      } catch (RuntimeException e) {
        if (standing == Standing.STANDBY) link.follow();
        throw e;
      }
    }
  }

  private ObjectNode promoted(String by, String text) {
    lock.lock();
    try {
      if (closed) throw new Closed();
      Standing was = standing;
      int number = Math.max(last().number(), mark == null ? 0 : mark.era()) + 1;
      long before = seq();
      ObjectNode d = Json.obj();
      d.set("era", eraJson(new Era(token(), number, before, (mark == null ? "srv_" + token() : mark.server()) + "/" + number)));
      standing = Standing.PRIMARY;
      // On disk before anything is done as the primary, and before the file that says this is none goes.
      try { admin("engine.promote", by, text, d); sync(); } catch (RuntimeException e) { standing = was; throw e; }
      try { Mark.delete(journal.path().toAbsolutePath().getParent()); }
      catch (IOException e) { System.err.println("baton: could not delete the note beside the journal that this server is no primary; the journal says otherwise and is believed: " + e.getMessage()); }
      mark = null;
      heardAt = heardSeq = 0;
      recoveredRuns = interruptedSteps = 0;
      toWork();
      System.err.println("baton: this server is now the primary (era " + number + "), and carries on " + count(recoveredRuns, "run"));
      return Json.obj().put("role", standing.word()).put("era", number).put("records", before).put("resumed_runs", recoveredRuns).put("restarted_steps", interruptedSteps);
    } finally {
      lock.unlock();
    }
  }

  /** Lets go of a standby that is gone for good, which makes room for another. */
  public ObjectNode forgetStandby(String by) {
    lock.lock();
    try {
      needPrimary();
      if (standbyId == null) throw new NotFound("this server has no standby");
      admin("standby.forget", by, "Let go of the standby", Json.obj().put("server", standbyId));
      heardAt = heardSeq = 0;
    } finally {
      lock.unlock();
    }
    sync();
    return Json.obj().put("forgotten", true);
  }

  /** Before closing: waits until the standby, if there is one within reach, has every record. @return whether it has */
  public boolean awaitStandby(long maxWaitMs) throws InterruptedException {
    if (standing != Standing.PRIMARY || !standbyNear()) return true;
    try { sync(); } catch (JournalDown e) { return false; }
    long deadline = now() + maxWaitMs;
    while (heardSeq < syncedSeq()) {
      if (now() >= deadline) return false;
      Thread.sleep(5);
    }
    return true;
  }

  // ---------------------------------------------------------------- access keys

  /** What the holder of an access key may do. Each can do what the ones before it can. */
  public enum Role {
    /** See everything but the Admin page: workflows, runs with their inputs and outputs, figures. */
    READ,
    /** Also start, signal, cancel, retry and undo runs. */
    OPERATE,
    /** Also save and delete workflows, and everything on the Admin page, keys included. */
    ADMIN;

    public boolean covers(Role needed) { return compareTo(needed) >= 0; }

    /** The name used in the API and the journal. */
    public String word() { return name().toLowerCase(Locale.ROOT); }

    /** The role of that name, or null if there is none. */
    public static Role of(String word) {
      for (Role r : values()) if (r.word().equals(word)) return r;
      return null;
    }

    /** As recorded with a key. Keys made before there were roles could do everything, and still can; what is not understood gives the least. */
    private static Role recorded(JsonNode role) {
      if (role.isMissingNode()) return ADMIN;
      Role r = of(role.asText());
      return r == null ? READ : r;
    }
  }

  /** Whose key it is, and what they may do with it. */
  public record Holder(String name, Role role) {}

  /** A key for the API. Only the SHA-256 of the key is kept, in memory and in the journal; the key itself is shown once. */
  private record AccessKey(String id, String name, String prefix, byte[] hash, long createdAt, String createdBy, Role role) {}

  private static final int MAX_KEYS = 100;
  private static final java.util.Set<String> RESERVED_KEY_NAMES = java.util.Set.of("no key", "the start-up key", "unknown");

  private static byte[] sha256(String text) {
    try { return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)); }
    catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }

  /** Whether any access key exists. Once one does, the API asks every caller for a key. */
  public boolean hasKeys() { return !keyList.isEmpty(); }

  /**
   * Whose access key this is, or null if it is none of them. The hash of what was sent is compared
   * with the hash of every key, each in constant time and without stopping at a match, so how long the answer
   * takes says nothing about how close a guess was or which key it matched.
   */
  public Holder holder(String presented) {
    if (presented == null) return null;
    byte[] hash = sha256(presented);
    AccessKey found = null;
    for (AccessKey k : keyList) if (MessageDigest.isEqual(hash, k.hash())) found = k;
    return found == null ? null : new Holder(found.name(), found.role());
  }

  /** The name of the access key this is, or null if it is none of them. */
  public String keyName(String presented) {
    Holder h = holder(presented);
    return h == null ? null : h.name();
  }

  private boolean adminKeyBeside(String id) { return keys.values().stream().anyMatch(k -> k.role() == Role.ADMIN && !k.id().equals(id)); }

  /** Makes a key that can do everything. */
  public ObjectNode createKey(String name, String by) { return createKey(name, Role.ADMIN, false, by); }

  /**
   * Makes a new access key. The answer is the only place the key itself ever appears: 32 random bytes, of
   * which the engine keeps the SHA-256.
   *
   * @param otherAdmin whether someone can administer the engine without an access key, as with the server's start-up
   *                   key; if not, the first key has to be an admin one, since from then on nobody could make another
   */
  public ObjectNode createKey(String name, Role role, boolean otherAdmin, String by) {
    ObjectNode out;
    lock.lock();
    try {
      String n = name == null ? "" : name.strip();
      if (n.isEmpty() || n.length() > 60) throw new IllegalArgumentException("give the key a 'name' of 1 to 60 characters, such as who or what will use it");
      // The audit trail names whoever acted by the name of their key, so a key may not borrow the names it uses for others.
      if (RESERVED_KEY_NAMES.contains(n.toLowerCase(Locale.ROOT)))
        throw new IllegalArgumentException("a key cannot be called '" + n + "': the audit trail uses that name for calls made without an access key");
      if (keys.values().stream().anyMatch(k -> k.name().equals(n))) throw new Conflict("there is already an access key called '" + n + "'");
      if (keys.size() >= MAX_KEYS) throw new Conflict("there are already " + MAX_KEYS + " access keys; revoke one first");
      if (role != Role.ADMIN && !otherAdmin && !adminKeyBeside(null))
        throw new Conflict("the first key has to have the role admin: once a key exists every call needs one, and nobody could make another or change a workflow");
      byte[] secret = new byte[32], idBytes = new byte[4];
      random.nextBytes(secret);
      String key = "baton_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
      String id;
      do { random.nextBytes(idBytes); id = "key_" + HexFormat.of().formatHex(idBytes); } while (keys.containsKey(id));
      String prefix = key.substring(0, 11);
      ObjectNode e = adminEvent("key.create", by, "Created the access key '" + n + "' with the role " + role.word(),
          Json.obj().put("id", id).put("name", n).put("prefix", prefix).put("role", role.word()));
      e.put("hash", HexFormat.of().formatHex(sha256(key)));
      emit(e);
      out = keyJson(keys.get(id)).put("key", key);
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  /** Stops an access key working, at once. When the last one is revoked the API no longer asks for a key. */
  public ObjectNode revokeKey(String id, String by) { return revokeKey(id, false, by); }

  /** @param otherAdmin as for {@link #createKey}: if not, the last admin key cannot go while others are left that could not make a new one */
  public ObjectNode revokeKey(String id, boolean otherAdmin, String by) {
    lock.lock();
    try {
      AccessKey k = keys.get(id);
      if (k == null) throw new NotFound("there is no access key '" + id + "'");
      if (k.role() == Role.ADMIN && !otherAdmin && keys.size() > 1 && !adminKeyBeside(id))
        throw new Conflict("'" + k.name() + "' is the last key with the role admin, and the other keys could not make a new one; create another admin key or revoke the others first");
      admin("key.revoke", by, "Revoked the access key '" + k.name() + "'", Json.obj().put("id", id).put("name", k.name()));
    } finally {
      lock.unlock();
    }
    sync();
    return Json.obj().put("revoked", id).put("keys_left", keyList.size());
  }

  private static ObjectNode keyJson(AccessKey k) {
    return Json.obj().put("id", k.id()).put("name", k.name()).put("prefix", k.prefix()).put("role", k.role().word())
        .put("created_at", k.createdAt()).put("created_by", k.createdBy());
  }

  /** The access keys, oldest first: their names and how each begins, never the keys or their hashes. */
  public ArrayNode keys() {
    ArrayNode out = Json.arr();
    for (AccessKey k : keyList) out.add(keyJson(k));
    return out;
  }

  private static final long DAY_MS = 86_400_000L;

  private static String size(long bytes) {
    return bytes < 1024 ? bytes + " bytes" : bytes < 1 << 20 ? String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0) : String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
  }

  private static String count(int n, String one) { return n + " " + one + (n == 1 ? "" : "s"); }

  /** Rewrites the journal now, without the events of runs that have been forgotten, and says how much smaller it became. */
  public ObjectNode compactNow(String by) {
    ObjectNode out;
    lock.lock();
    try {
      if (!journal.onDisk()) throw new Conflict("this engine keeps everything in memory, so there is no journal to compact");
      if (standing != Standing.PRIMARY) throw notPrimary();
      long before = journal.size();
      compact();
      long after = journal.size();
      out = Json.obj().put("before_bytes", before).put("after_bytes", after);
      admin("journal.compact", by, "Compacted the journal: " + size(before) + " to " + size(after), out.deepCopy());
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  private long cutoff(int days) {
    if (days < 0 || days > 3650) throw new IllegalArgumentException("'days' must be a whole number from 0 to 3650; 0 means every finished run");
    return now() - days * DAY_MS;
  }

  private int finishedBefore(long before) {
    int n = 0;
    for (String id : finished) { Run r = runs.get(id); if (r != null && r.endedAt <= before) n++; }
    return n;
  }

  /** How many finished runs deleting those older than this many days would remove. Changes nothing. */
  public ObjectNode purgePreview(int days) {
    lock.lock();
    try {
      long before = cutoff(days);
      return Json.obj().put("days", days).put("before", before).put("count", finishedBefore(before)).put("finished", finished.size());
    } finally {
      lock.unlock();
    }
  }

  /**
   * Deletes the finished runs that ended more than this many days ago, whatever way they ended. Runs in
   * progress are never touched. The journal is rewritten without them straight away.
   */
  public ObjectNode purge(int days, String by) { return purge(days, null, by); }

  /**
   * As {@link #purge(int, String)}, deleting only runs that had ended by the moment a preview was taken, so
   * that what is deleted is what was counted and not also the runs that finished while someone was reading the number.
   *
   * @param asOf the 'before' a preview for the same number of days returned, or null for now
   */
  public ObjectNode purge(int days, Long asOf, String by) {
    lock.lock();
    try {
      long before = cutoff(days);
      if (asOf != null && (asOf <= 0 || asOf > before)) throw new IllegalArgumentException("'before' must be the value a preview for the same 'days' returned");
      return purgeBefore(asOf != null ? asOf : before, days, by, true);
    } finally {
      lock.unlock();
    }
  }

  /** As {@link #purge}, with the moment given directly, and the choice of leaving the journal as it is. */
  ObjectNode purgeBefore(long before, int days, String by, boolean rewrite) {
    ObjectNode out;
    lock.lock();
    try {
      int n = finishedBefore(before);
      out = Json.obj().put("days", days).put("before", before).put("deleted", n);
      if (n > 0) {
        admin("runs.purge", by, "Deleted " + count(n, "finished run") + (days == 0 ? "" : " older than " + count(days, "day")), out.deepCopy());
        // The deletion is in the journal and stands. The rewrite only gives its room back, and is made later if it fails now.
        if (rewrite && journal.onDisk()) {
          try { compact(); } catch (UncheckedIOException e) { System.err.println("baton: could not rewrite the journal after deleting runs: " + e.getCause()); }
        }
      }
      out.put("finished", finished.size());
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  /** The runs of a workflow that a bulk action would act on, oldest first. */
  private List<Run> bulkTargets(String action, String workflow) {
    if (workflow == null || !workflows.containsKey(workflow)) throw new NotFound("there is no workflow called '" + workflow + "'");
    if (!"retry_failed".equals(action) && !"cancel_waiting".equals(action))
      throw new IllegalArgumentException("'action' must be retry_failed or cancel_waiting");
    List<Run> out = new ArrayList<>();
    for (Run r : runs.values()) {
      if (!r.def.name().equals(workflow)) continue;
      if (action.equals("retry_failed") ? r.status == RunStatus.FAILED : waitingOnSignal(r)) out.add(r);
    }
    return out;
  }

  /** How many runs a bulk action would act on. Changes nothing. */
  public ObjectNode bulkPreview(String action, String workflow) {
    lock.lock();
    try {
      return Json.obj().put("action", action).put("workflow", workflow).put("count", bulkTargets(action, workflow).size());
    } finally {
      lock.unlock();
    }
  }

  /**
   * Acts on every run of a workflow that is in one state. retry_failed continues each failed run from the step
   * that failed; cancel_waiting cancels each run that is waiting for a signal, undoing its completed steps if
   * the workflow undoes automatically.
   */
  public ObjectNode bulk(String action, String workflow, String by) {
    ObjectNode out;
    lock.lock();
    try {
      List<Run> targets = bulkTargets(action, workflow);
      boolean retrying = action.equals("retry_failed");
      for (Run r : targets) { if (retrying) retry(r); else cancel(r, null); }
      out = Json.obj().put("action", action).put("workflow", workflow).put("affected", targets.size());
      if (!targets.isEmpty())
        admin(retrying ? "runs.retry_failed" : "runs.cancel_waiting", by,
            (retrying ? "Retried " + count(targets.size(), "failed run") : "Cancelled " + count(targets.size(), "waiting run")) + " of '" + workflow + "'", out.deepCopy());
    } finally {
      lock.unlock();
    }
    sync();
    return out;
  }

  /** The journal and what it holds. The caller holds the lock. */
  private ObjectNode storage() {
    long oldest = Long.MAX_VALUE;
    if (!defEvents.isEmpty()) oldest = Math.min(oldest, defEvents.get(0).path("ts").asLong());
    if (!audit.isEmpty()) oldest = Math.min(oldest, audit.peekFirst().path("ts").asLong());
    for (Run r : runs.values()) { oldest = Math.min(oldest, r.startedAt); break; }
    ObjectNode o = Json.obj().put("on_disk", journal.onDisk()).put("journal_bytes", journal.size()).put("events", liveEvents)
        .put("forgotten_events", droppedEvents).put("oldest_ts", oldest == Long.MAX_VALUE ? 0 : oldest)
        .put("runs", runs.size()).put("finished_runs", finished.size()).put("retained_runs_limit", retain);
    if (journal.onDisk()) o.put("path", journal.location());
    if (journalError != null) o.put("journal_error", journalError);
    return o;
  }

  /** The newest administrative actions first: when, who, and what was done. */
  public ArrayNode audit(int limit) {
    lock.lock();
    try {
      ArrayNode out = Json.arr();
      var it = audit.descendingIterator();
      while (it.hasNext() && out.size() < limit) {
        ObjectNode e = it.next();
        ObjectNode o = out.addObject().put("ts", e.path("ts").asLong()).put("by", e.path("by").asText()).put("action", e.path("action").asText())
            .put("text", e.path("text").asText());
        if (e.has("detail")) o.set("detail", e.get("detail").deepCopy());
      }
      return out;
    } finally {
      lock.unlock();
    }
  }

  /** Everything the Admin page shows. */
  public ObjectNode admin() {
    lock.lock();
    try {
      ObjectNode out = Json.obj().put("now", now());
      ObjectNode eng = out.putObject("engine").put("paused", paused);
      if (paused) eng.put("paused_at", pausedAt).put("paused_by", pausedBy);
      ObjectNode lim = limits();
      JsonNode per = lim.remove("workflows");
      out.set("limits", lim);
      Map<String, int[]> counts = new HashMap<>();   // in progress, failed, waiting for a signal
      for (Run r : runs.values()) {
        int[] c = counts.computeIfAbsent(r.def.name(), k -> new int[3]);
        if (r.status == RunStatus.RUNNING || r.status == RunStatus.COMPENSATING) c[0]++;
        if (r.status == RunStatus.FAILED) c[1]++;
        if (waitingOnSignal(r)) c[2]++;
      }
      ArrayNode wfs = out.putArray("workflows");
      for (String name : workflows.keySet()) {
        ObjectNode w = wfs.addObject().put("name", name).put("paused", pausedWorkflows.containsKey(name));
        if (pausedWorkflows.containsKey(name)) w.put("paused_at", pausedWorkflows.get(name).path("at").asLong()).put("paused_by", pausedWorkflows.get(name).path("by").asText());
        w.setAll((ObjectNode) per.get(name));
        int[] c = counts.getOrDefault(name, new int[3]);
        w.put("active_runs", c[0]).put("failed_runs", c[1]).put("waiting_runs", c[2]);
      }
      out.set("standing", standing());
      out.set("storage", storage());
      out.set("keys", keys());
      Runtime rt = Runtime.getRuntime();
      out.putObject("status").put("started_at", openedAt).put("uptime_ms", now() - openedAt)
          .put("java_version", Runtime.version().toString()).put("java_vendor", System.getProperty("java.vendor", ""))
          .put("os", System.getProperty("os.name", "") + " " + System.getProperty("os.arch", "")).put("processors", rt.availableProcessors())
          .put("pid", ProcessHandle.current().pid())
          .put("step_threads", slots.running() + slots.queued()).put("step_threads_max", slots.max())
          .put("jvm_threads", java.lang.management.ManagementFactory.getThreadMXBean().getThreadCount())
          .put("heap_used_bytes", rt.totalMemory() - rt.freeMemory()).put("heap_max_bytes", rt.maxMemory());
      out.putObject("recovery").put("workflows", loadedWorkflows).put("runs", loadedRuns).put("resumed_runs", recoveredRuns)
          .put("restarted_steps", interruptedSteps).put("dropped_bytes", journal.droppedBytes()).put("paused", pausedAtOpen);
      if (journal.setAside() != null) ((ObjectNode) out.get("recovery")).put("damaged_file", journal.setAside().toString());
      out.set("audit", audit(100));
      out.put("audit_total", audit.size());
      return out;
    } finally {
      lock.unlock();
    }
  }

  /** Whether a run is in progress and held up only by a signal that has not come. */
  private static boolean waitingOnSignal(Run r) {
    return r.status == RunStatus.RUNNING && r.steps.values().stream().anyMatch(s -> s.status == StepStatus.WAITING && "signal".equals(s.waitKind));
  }

  private static String said(RunStatus s) {
    return switch (s) {
      case COMPENSATING -> "is undoing its steps";
      case COMPENSATED -> "has been undone";
      case COMPENSATION_FAILED -> "could not be fully undone";
      default -> "is " + s.name().toLowerCase(Locale.ROOT);
    };
  }

  private Run need(String id) {
    Run r = runs.get(id);
    if (r == null) throw new NotFound("there is no run '" + id + "'");
    return r;
  }

  // ---------------------------------------------------------------- views

  /** Blocks until something has changed since the given counter, or the time is up. Returns the counter now. */
  public long awaitChange(long since, long maxWaitMs) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
    synchronized (changeMonitor) {
      while (changes == since) {
        long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (left <= 0) break;
        changeMonitor.wait(left);
      }
      return changes;
    }
  }

  private ObjectNode summary(Run r) {
    ObjectNode o = Json.obj().put("id", r.id).put("workflow", r.def.name()).put("version", r.def.version())
        .put("status", r.status.name()).put("started_at", r.startedAt).put("ended_at", r.endedAt)
        .put("duration_ms", (r.endedAt > 0 ? r.endedAt : now()) - r.startedAt);
    if (r.key != null) o.put("key", r.key);
    if (r.error != null) o.put("error", r.error);
    ArrayNode progress = o.putArray("progress");
    ArrayNode active = o.putArray("active");
    ArrayNode undone = r.undoOrder.isEmpty() ? null : o.putArray("undo_progress");  // beside 'progress': null, or how far that step's undo got
    int done = 0, attempts = 0;
    String waitingOn = null;
    for (Map.Entry<String, StepState> en : r.steps.entrySet()) {
      StepState st = en.getValue();
      progress.add(st.status.name());
      for (StepState one : st.items == null ? List.of(st) : st.items) {
        attempts += one.attempts.size();
        if (one.undo != null) attempts += one.undo.attempts.size();
      }
      if (undone != null) { UndoStatus u = undoOf(st); if (u == null) undone.addNull(); else undone.add(u.name()); }
      if (st.status == StepStatus.COMPLETED || st.status == StepStatus.SKIPPED) done++;
      if (st.status == StepStatus.RUNNING || st.status == StepStatus.WAITING || st.status == StepStatus.RETRYING) active.add(en.getKey());
      if (st.status == StepStatus.WAITING && "signal".equals(st.waitKind)) waitingOn = st.signal;
    }
    o.put("steps_total", r.steps.size()).put("steps_done", done).put("attempts", attempts);
    if (waitingOn != null) o.put("waiting_for", waitingOn);
    if (!r.undoOrder.isEmpty()) {
      ObjectNode c = o.putObject("compensation").put("reason", r.undoReason).put("started_at", r.undoStartedAt).put("ended_at", r.undoEndedAt);
      ArrayNode order = c.putArray("order");
      int undos = 0;
      String current = null, failed = null;
      for (String id : r.undoOrder) {
        order.add(id);
        UndoStatus us = r.state(id).undo.status;
        if (us == UndoStatus.COMPLETED) undos++;
        if (us == UndoStatus.RUNNING || us == UndoStatus.RETRYING) current = id;
        if (us == UndoStatus.FAILED && failed == null) failed = id;
      }
      c.put("total", r.undoOrder.size()).put("done", undos);
      if (current != null) c.put("current", current);
      if (failed != null) c.put("failed", failed);
      if (r.undoError != null) c.put("error", r.undoError);
    }
    return o;
  }

  /** How far the undo of a step has got, or null if it is not being undone. For a map step, that of its items taken together. */
  private static UndoStatus undoOf(StepState st) {
    if (st.items == null) return st.undo == null ? null : st.undo.status;
    List<UndoStatus> of = st.items.stream().filter(i -> i.undo != null).map(i -> i.undo.status).toList();
    if (of.isEmpty()) return null;
    if (of.contains(UndoStatus.FAILED)) return UndoStatus.FAILED;
    if (of.stream().allMatch(of.get(0)::equals)) return of.get(0);
    return UndoStatus.RUNNING;
  }

  /** @param status one status, or several separated by commas; WAITING means running and held up by a signal */
  public ObjectNode listRuns(String status, String workflow, String query, int limit) { return listRuns(status, workflow, query, limit, 0); }

  /**
   * @param offset how many of the newest matching runs to pass over first, to read the list a page at a time
   */
  public ObjectNode listRuns(String status, String workflow, String query, int limit, int offset) {
    lock.lock();
    try {
      ObjectNode out = Json.obj().put("now", now());
      ArrayNode list = out.putArray("runs");
      ObjectNode counts = out.putObject("counts");
      Map<String, Integer> c = new LinkedHashMap<>();
      for (String k : List.of("RUNNING", "WAITING", "COMPLETED", "FAILED", "CANCELLED", "COMPENSATING", "COMPENSATED", "COMPENSATION_FAILED")) c.put(k, 0);
      List<Run> all = new ArrayList<>(runs.values());
      Collections.reverse(all);
      String q = query == null || query.isBlank() ? null : query.trim().toLowerCase(Locale.ROOT);
      List<String> wanted = status == null || status.isBlank() ? null : List.of(status.split(","));
      int matched = 0;
      for (Run r : all) {
        if (workflow != null && !workflow.isBlank() && !r.def.name().equals(workflow)) continue;
        if (q != null && !r.id.contains(q) && !(r.key != null && r.key.toLowerCase(Locale.ROOT).contains(q))
            && !(r.error != null && r.error.toLowerCase(Locale.ROOT).contains(q)) && !(r.undoError != null && r.undoError.toLowerCase(Locale.ROOT).contains(q))
            && !(r.input != null && Json.text(r.input).toLowerCase(Locale.ROOT).contains(q))) continue;
        boolean waiting = waitingOnSignal(r);
        c.merge(r.status.name(), 1, Integer::sum);
        if (waiting) c.merge("WAITING", 1, Integer::sum);
        if (wanted != null && !(wanted.contains(r.status.name()) || (waiting && wanted.contains("WAITING")))) continue;
        if (matched >= offset && list.size() < limit) list.add(summary(r));
        matched++;
      }
      c.forEach(counts::put);
      out.put("matched", matched).put("offset", offset).put("total", all.size());
      return out;
    } finally {
      lock.unlock();
    }
  }

  public ObjectNode run(String id) {
    lock.lock();
    try {
      Run r = need(id);
      ObjectNode o = summary(r).put("now", now());
      if (paused) o.put("engine_paused", true);
      if (!workflows.containsKey(r.def.name())) o.put("workflow_deleted", true);
      if (r.def.timeoutMs() > 0) o.put("timeout_ms", r.def.timeoutMs());
      if (r.status == RunStatus.RUNNING && r.deadline() > 0) o.put("deadline", r.deadline());
      o.put("compensation_mode", r.def.autoCompensate() ? "automatic" : "manual");
      // Whether asking for this run's steps to be undone would do anything: by cancelling it, or after it stopped.
      o.put("can_undo", (r.status == RunStatus.RUNNING || r.status == RunStatus.FAILED || r.status == RunStatus.CANCELLED) && !undoOrder(r, cutOff(r, "")).isEmpty());
      o.set("input", r.input == null ? NullNode.instance : r.input);
      ArrayNode steps = o.putArray("steps");
      for (Defs.Step s : r.def.steps()) {
        StepState st = r.steps.get(s.id());
        ObjectNode j = stepDefJson(s);
        describe(j, st);
        if (s.repeat() != null) j.put("times", st.times - st.timesBefore);
        if (st.items != null) {
          ArrayNode items = j.putArray("items");
          for (int i = 0; i < st.items.size(); i++) describe(items.addObject().put("id", s.id() + "/" + i).put("index", i), st.items.get(i));
        }
        steps.add(j);
      }
      ArrayNode history = o.putArray("history");
      r.history.forEach(history::add);
      return o.deepCopy();
    } finally {
      lock.unlock();
    }
  }

  /** How a step, or an item of a map step, stands: every attempt, what it was given and what it returned, and how its undo went. */
  private static void describe(ObjectNode j, StepState st) {
    j.put("status", st.status.name()).put("attempt", st.attempt).put("failures", st.failures)
        .put("started_at", st.startedAt).put("ended_at", st.endedAt).put("wake_at", st.wakeAt);
    if (st.status == StepStatus.WAITING) { j.put("wait_kind", st.waitKind); if (st.signal != null) j.put("signal", st.signal); }
    if (st.error != null) j.put("error", st.error);
    if (st.cutOff != null) j.put("cut_off", st.cutOff);
    if (st.params != null) j.set("resolved_params", st.params);
    if (st.output != null) j.set("output", st.output);
    ArrayNode attempts = j.putArray("attempts");
    for (Attempt a : st.attempts) {
      ObjectNode aj = attempts.addObject().put("n", a.n).put("start", a.start).put("end", a.end);
      if (a.error != null) aj.put("error", a.error);
      if (a.interrupted) aj.put("interrupted", true);
      if (a.repeated) aj.put("repeated", true);
    }
    UndoState u = st.undo;
    if (u != null) {
      ObjectNode uj = j.putObject("undo_state").put("status", u.status.name()).put("order", u.order).put("attempt", u.attempt)
          .put("failures", u.failures).put("started_at", u.startedAt).put("ended_at", u.endedAt).put("wake_at", u.wakeAt);
      if (u.error != null) uj.put("error", u.error);
      if (u.params != null) uj.set("resolved_params", u.params);
      if (u.output != null) uj.set("output", u.output);
      ArrayNode ua = uj.putArray("attempts");
      for (Attempt a : u.attempts) {
        ObjectNode aj = ua.addObject().put("n", a.n).put("start", a.start).put("end", a.end);
        if (a.error != null) aj.put("error", a.error);
        if (a.interrupted) aj.put("interrupted", true);
      }
    }
  }

  private static ObjectNode stepDefJson(Defs.Step s) {
    ObjectNode j = Json.obj().put("id", s.id()).put("type", s.type());
    ArrayNode needs = j.putArray("needs");
    s.needs().forEach(needs::add);
    if (s.when() != null) j.put("when", s.when());
    if (s.timeoutMs() > 0) j.put("timeout_ms", s.timeoutMs());
    j.put("max_attempts", s.retry().maxAttempts());
    j.set("params", s.params());
    if (s.repeat() != null) j.putObject("repeat").put("until", s.repeat().until()).put("max_times", s.repeat().maxTimes()).put("delay_ms", s.repeat().delayMs());
    if (s.each() != null) {
      ObjectNode e = stepDefJson(s.each().step());
      e.remove(List.of("id", "needs"));
      j.put("max_at_once", s.each().maxAtOnce()).set("each", e);
    }
    if (s.undo() != null) {
      ObjectNode u = j.putObject("undo").put("type", s.undo().type()).put("max_attempts", s.undo().retry().maxAttempts());
      if (s.undo().timeoutMs() > 0) u.put("timeout_ms", s.undo().timeoutMs());
      u.set("params", s.undo().params());
    }
    return j;
  }

  private ObjectNode workflowJson(Defs.Workflow w, int versionCount) {
    ObjectNode o = Json.obj().put("name", w.name()).put("version", w.version()).put("versions", versionCount)
        .put("description", w.description());
    if (w.timeoutMs() > 0) o.put("timeout_ms", w.timeoutMs());
    if (w.hasUndo()) o.put("compensation", w.autoCompensate() ? "automatic" : "manual");
    ArrayNode steps = o.putArray("steps");
    w.steps().forEach(s -> steps.add(stepDefJson(s)));
    o.set("definition", w.raw());
    if (w.raw().has("example_input")) o.set("example_input", w.raw().get("example_input"));
    return o;
  }

  public ObjectNode workflows() {
    lock.lock();
    try {
      ObjectNode out = Json.obj();
      ArrayNode list = out.putArray("workflows");
      Map<String, int[]> counts = new HashMap<>();   // total, active
      for (Run r : runs.values()) {
        int[] c = counts.computeIfAbsent(r.def.name(), k -> new int[2]);
        c[0]++;
        if (r.status == RunStatus.RUNNING || r.status == RunStatus.COMPENSATING) c[1]++;
      }
      for (TreeMap<Integer, Defs.Workflow> versions : workflows.values()) {
        Defs.Workflow w = versions.lastEntry().getValue();
        ObjectNode o = workflowJson(w, versions.size());
        int[] c = counts.getOrDefault(w.name(), new int[2]);
        o.put("runs", c[0]).put("active", c[1]);
        list.add(o);
      }
      ArrayNode types = out.putArray("step_types");
      handlers.keySet().forEach(types::add);
      Steps.NATIVE.stream().sorted().forEach(types::add);
      return out.deepCopy();
    } finally {
      lock.unlock();
    }
  }

  /** The newest version of a workflow. */
  public ObjectNode workflow(String name) { return workflow(name, null); }

  /**
   * One version of a workflow: the one a run in progress is on, or one to go back to.
   *
   * @param version the version wanted, or null for the newest
   */
  public ObjectNode workflow(String name, Integer version) {
    lock.lock();
    try {
      TreeMap<Integer, Defs.Workflow> versions = workflows.get(name);
      if (versions == null) throw new NotFound("there is no workflow called '" + name + "'");
      Defs.Workflow w = version == null ? versions.lastEntry().getValue() : versions.get(version);
      if (w == null) throw new NotFound("the workflow '" + name + "' has no version " + version + "; "
          + (versions.size() == 1 ? "it has only version 1" : "it has versions " + versions.firstKey() + " to " + versions.lastKey()));
      return workflowJson(w, versions.size()).put("latest_version", versions.lastKey()).deepCopy();
    } finally {
      lock.unlock();
    }
  }

  public boolean hasWorkflow(String name) {
    lock.lock();
    try { return workflows.containsKey(name); } finally { lock.unlock(); }
  }

  /** Runs that are stopped until a person or another system sends a signal. Oldest first. */
  public ArrayNode waiting() { return waiting(Integer.MAX_VALUE); }

  private ArrayNode waiting(int most) {
    lock.lock();
    try {
      ArrayNode out = Json.arr();
      for (Run r : runs.values()) {
        if (r.status != RunStatus.RUNNING) continue;
        for (Map.Entry<String, StepState> en : r.steps.entrySet()) {
          StepState st = en.getValue();
          if (st.status != StepStatus.WAITING || !"signal".equals(st.waitKind)) continue;
          if (out.size() == most) return out;
          ObjectNode o = out.addObject().put("run", r.id).put("workflow", r.def.name()).put("step", en.getKey())
              .put("signal", st.signal).put("since", st.attempts.get(st.attempts.size() - 1).start).put("until", st.wakeAt);
          o.set("input", r.input == null ? NullNode.instance : r.input.deepCopy());
        }
      }
      return out;
    } finally {
      lock.unlock();
    }
  }

  /** How many waiting steps the figures list with their inputs. */
  static final int MAX_WAITING_LISTED = 20;

  public ObjectNode stats() {
    lock.lock();
    try {
      long now = now();
      final int minutes = 30;
      long[] completed = new long[minutes], failed = new long[minutes];
      int running = 0, done = 0, fail = 0, cancelled = 0, retries = 0, undoing = 0, undone = 0, undoFailed = 0, waitingRuns = 0, waitingSteps = 0;
      List<Long> durations = new ArrayList<>();
      Map<String, long[]> perWf = new TreeMap<>();            // total, active, completed, failed
      Map<String, List<Long>> perWfDur = new HashMap<>();
      Map<String, long[]> perStep = new HashMap<>();          // attempts, failed attempts
      List<Run> failedRuns = new ArrayList<>();
      List<Run> all = new ArrayList<>(runs.values());
      Collections.reverse(all);
      for (String name : workflows.keySet()) perWf.put(name, new long[4]);
      for (Run r : all) {
        long[] w = perWf.getOrDefault(r.def.name(), new long[4]);   // a deleted workflow's runs count in the totals only
        w[0]++;
        switch (r.status) {
          case RUNNING -> { running++; w[1]++; if (waitingOnSignal(r)) waitingRuns++; }
          case COMPLETED -> {
            done++; w[2]++;
            durations.add(r.endedAt - r.startedAt);
            perWfDur.computeIfAbsent(r.def.name(), k -> new ArrayList<>()).add(r.endedAt - r.startedAt);
          }
          case FAILED -> {
            fail++; w[3]++;
            failedRuns.add(r);
          }
          case CANCELLED -> cancelled++;
          case COMPENSATING -> { undoing++; w[1]++; }
          // A run that was undone did not do what it was started for, so it counts against the workflow like a failure.
          case COMPENSATED -> { undone++; w[3]++; }
          case COMPENSATION_FAILED -> {
            undoFailed++; w[3]++;
            failedRuns.add(r);
          }
        }
        if (r.endedAt > 0) {
          long ago = (now - r.endedAt) / 60_000;
          if (ago >= 0 && ago < minutes) {
            if (r.status == RunStatus.COMPLETED) completed[(int) (minutes - 1 - ago)]++;
            else if (r.status == RunStatus.FAILED || r.status == RunStatus.COMPENSATED || r.status == RunStatus.COMPENSATION_FAILED) failed[(int) (minutes - 1 - ago)]++;
          }
        }
        for (Map.Entry<String, StepState> en : r.steps.entrySet()) {
          if (r.status == RunStatus.RUNNING && en.getValue().status == StepStatus.WAITING && "signal".equals(en.getValue().waitKind)) waitingSteps++;
          long[] s = perStep.computeIfAbsent(r.def.name() + "\n" + en.getKey(), k -> new long[2]);
          for (StepState one : en.getValue().items == null ? List.of(en.getValue()) : en.getValue().items) {
            for (Attempt a : one.attempts) {
              s[0]++;
              if (a.error != null && !a.interrupted) { s[1]++; }
            }
            List<Attempt> tries = one.attempts;
            for (int i = 1; i < tries.size(); i++) if (!tries.get(i - 1).repeated) retries++;   // running again after a success is no retry
            if (one.undo != null) retries += Math.max(0, one.undo.attempts.size() - 1);
          }
        }
      }
      // A run that waited for days and failed a minute ago comes before one that started and failed an hour ago.
      failedRuns.sort((a, b) -> Long.compare(b.endedAt, a.endedAt));
      ArrayNode failures = Json.arr();
      for (Run r : failedRuns.subList(0, Math.min(8, failedRuns.size()))) failures.add(summary(r));
      ObjectNode out = Json.obj().put("now", now).put("uptime_ms", now - openedAt).put("paused", paused);
      out.putObject("totals").put("runs", all.size()).put("running", running).put("waiting", waitingRuns).put("completed", done).put("failed", fail)
          .put("cancelled", cancelled).put("compensating", undoing).put("compensated", undone).put("compensation_failed", undoFailed).put("retries", retries)
          .put("p50_ms", percentile(durations, 0.5)).put("p95_ms", percentile(durations, 0.95));
      ObjectNode series = out.putObject("series").put("minutes", minutes);
      ArrayNode sc = series.putArray("completed"), sf = series.putArray("failed");
      for (int i = 0; i < minutes; i++) { sc.add(completed[i]); sf.add(failed[i]); }
      ArrayNode wfs = out.putArray("workflows");
      perWf.forEach((name, w) -> wfs.addObject().put("name", name).put("runs", w[0]).put("active", w[1]).put("completed", w[2])
          .put("failed", w[3]).put("p50_ms", percentile(perWfDur.getOrDefault(name, List.of()), 0.5))
          .put("p95_ms", percentile(perWfDur.getOrDefault(name, List.of()), 0.95)));
      ArrayNode flaky = out.putArray("flaky_steps");
      perStep.entrySet().stream().filter(en -> en.getValue()[1] > 0)
          .sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1])).limit(6)
          .forEach(en -> {
            String[] k = en.getKey().split("\n");
            flaky.addObject().put("workflow", k[0]).put("step", k[1]).put("attempts", en.getValue()[0]).put("failed", en.getValue()[1]);
          });
      // How many there are, and the ones that have waited longest: their inputs may be a megabyte each.
      out.put("waiting_count", waitingSteps);
      out.set("waiting", waiting(MAX_WAITING_LISTED));
      out.set("recent_failures", failures);
      out.set("standing", standing());
      out.putObject("storage").put("journal_bytes", journal.size()).put("events", liveEvents).put("retained_runs_limit", retain)
          .put("recovered_runs", recoveredRuns).put("interrupted_steps", interruptedSteps).put("dropped_bytes", journal.droppedBytes());
      if (journalError != null) ((ObjectNode) out.get("storage")).put("journal_error", journalError);
      return out.deepCopy();
    } finally {
      lock.unlock();
    }
  }

  /** The smallest value that at least this share of the values do not exceed (nearest rank); 0 when there are none. */
  static long percentile(List<Long> values, double p) {
    if (values.isEmpty()) return 0;
    List<Long> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int rank = (int) Math.ceil(p * sorted.size());
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
  }

  /** What the journal held when the engine opened: runs still in progress, steps cut off, bytes dropped. */
  public String openingReport() {
    lock.lock();
    try {
      StringBuilder sb = new StringBuilder();
      sb.append(workflows.size()).append(workflows.size() == 1 ? " workflow, " : " workflows, ").append(runs.size()).append(runs.size() == 1 ? " run" : " runs");
      if (recoveredRuns > 0) sb.append("; resumed ").append(recoveredRuns).append(" in progress");
      if (interruptedSteps > 0) sb.append(" (").append(interruptedSteps).append(interruptedSteps == 1 ? " step" : " steps").append(" restarted)");
      if (journal.setAside() != null) sb.append("; found a damaged record and set aside ").append(journal.droppedBytes()).append(" bytes from it on, in ").append(journal.setAside().getFileName());
      else if (journal.droppedBytes() > 0) sb.append("; dropped ").append(journal.droppedBytes()).append(" bytes of an unfinished write");
      return sb.toString();
    } finally {
      lock.unlock();
    }
  }

  @Override public void close() {
    if (link != null) link.close();
    lock.lock();
    try {
      if (closed) return;
      closed = true;
    } finally {
      lock.unlock();
    }
    timers.shutdownNow();
    exec.shutdownNow();
    synchronized (changeMonitor) { changes++; changeMonitor.notifyAll(); }
    journal.close();
  }
}
