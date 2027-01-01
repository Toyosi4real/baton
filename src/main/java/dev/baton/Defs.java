package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Workflow definitions: reading them from JSON and refusing ones that could not run. */
public final class Defs {
  private Defs() {}

  public static final class Invalid extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    Invalid(String m) { super(m); }
  }

  public record Retry(int maxAttempts, long backoffMs, double multiplier, long maxBackoffMs) {
    static final Retry NONE = new Retry(1, 0, 1, 0);

    /** How long to wait before the next attempt, after this many failures. */
    long delayAfter(int failures) {
      double d = backoffMs * Math.pow(multiplier, Math.max(0, failures - 1));
      return (long) Math.min(d, maxBackoffMs);
    }
  }

  /** How to reverse a step that completed, should the run later fail or be cancelled. */
  public record Undo(String type, JsonNode params, Retry retry, long timeoutMs) {}

  /** Runs a step again, after it succeeded, until a condition on what it returned is true; and how often at the most. */
  public record Repeat(String until, Expr.Node cond, int maxTimes, long delayMs) {}

  /**
   * What a 'map' step does with each item of its list: a step that takes no part in the order of the workflow, and
   * is run once for every item.
   *
   * @param maxAtOnce how many items may be in progress at the same moment
   */
  public record Each(Step step, int maxAtOnce) {}

  /**
   * @param repeat null for a step that is done once it has succeeded
   * @param each   null for every type but 'map'
   */
  public record Step(String id, String type, List<String> needs, JsonNode params, Retry retry, long timeoutMs,
                     String when, Expr.Node cond, Undo undo, Repeat repeat, Each each) {
    /** Whether it, or what it does with each item, has an undo. */
    boolean undoable() { return undo != null || (each != null && each.step().undo() != null); }

    /** One item of a 'map' step as a step of its own, under the id its events are recorded with. */
    Step item(String itemId) {
      Step e = each.step();
      return new Step(itemId, e.type(), List.of(), e.params(), e.retry(), e.timeoutMs(), null, null, e.undo(), null, null);
    }
  }

  /**
   * @param autoCompensate whether a run that fails or is cancelled undoes its completed steps by itself,
   *                       rather than stopping and leaving that to a person
   * @param timeoutMs      how long a whole run may take before it is failed; 0 for as long as it needs
   */
  public record Workflow(String name, int version, String description, List<Step> steps, ObjectNode raw, boolean autoCompensate, long timeoutMs) {
    public boolean hasUndo() {
      for (Step s : steps) if (s.undoable()) return true;
      return false;
    }

    public Step step(String id) {
      for (Step s : steps) if (s.id().equals(id)) return s;
      return null;
    }
  }

  private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");
  /** Every time a step runs is kept with its run, so there has to be an end to it. */
  private static final int MAX_REPEATS = 1000;
  /** Every item is kept with its run as well, and its events are in the run's history. */
  static final int MAX_ITEMS = 1000;
  private static final int ITEMS_AT_ONCE = 10;
  private static final long MAX_WAIT_MS = 366L * 24 * 3600 * 1000;

  static Workflow parse(JsonNode j, int version, Map<String, Steps.Handler> handlers) {
    return parse(j, version, handlers, true);
  }

  /**
   * @param checkParams false when reading a definition back from the journal: it was accepted when it was
   *                    saved, and a step type whose own check has since become stricter must not stop the engine opening
   */
  static Workflow parse(JsonNode j, int version, Map<String, Steps.Handler> handlers, boolean checkParams) {
    if (j == null || !j.isObject()) throw new Invalid("a workflow is a JSON object with 'name' and 'steps'");
    String name = j.path("name").isTextual() ? j.get("name").textValue() : null;
    if (name == null || !NAME.matcher(name).matches())
      throw new Invalid("'name' must be 1 to 63 characters: lower-case letters, digits, '-' or '_', starting with a letter or digit");
    if (checkParams && (name.equals("new") || name.equals("validate")))
      throw new Invalid("a workflow cannot be called '" + name + "': that address in the " + (name.equals("new") ? "console is the page for writing one" : "API checks a definition"));
    // 'compensate' for 'compensation' would otherwise be saved and ignored, and the run undone when it was meant to stop.
    if (checkParams && Json.tooDeep(j)) throw new Invalid("the workflow is nested more than " + Json.MAX_DEPTH + " levels deep");
    if (checkParams) known(j, WORKFLOW_FIELDS, "the workflow", "A workflow");
    JsonNode steps = j.get("steps");
    if (steps == null || !steps.isArray() || steps.isEmpty()) throw new Invalid("'steps' must be a list with at least one step");
    if (steps.size() > 200) throw new Invalid("a workflow can have at most 200 steps");

    Map<String, Step> byId = new LinkedHashMap<>();
    for (JsonNode s : steps) {
      if (!s.isObject()) throw new Invalid("each step must be an object");
      String id = s.path("id").isTextual() ? s.get("id").textValue() : null;
      if (id == null || !NAME.matcher(id).matches()) throw new Invalid("every step needs an 'id' made of lower-case letters, digits, '-' or '_'");
      if (byId.containsKey(id)) throw new Invalid("two steps are both called '" + id + "'");
      if (checkParams) known(s, STEP_FIELDS, "step '" + id + "'", "A step");
      String type = s.path("type").asText("");
      if (type.isBlank()) throw new Invalid("step '" + id + "' needs a 'type' such as http, wait, sleep or transform");
      if (!Steps.NATIVE.contains(type) && !handlers.containsKey(type)) {
        List<String> known = new ArrayList<>(handlers.keySet());
        known.addAll(Steps.NATIVE);
        throw new Invalid("step '" + id + "' has unknown type '" + type + "'; known types: " + String.join(", ", known.stream().sorted().toList()));
      }
      List<String> needs = new ArrayList<>();
      JsonNode n = s.get("needs");
      if (n != null && !n.isNull()) {
        if (!n.isArray()) throw new Invalid("step '" + id + "': 'needs' must be a list of step ids");
        for (JsonNode d : n) {
          if (!d.isTextual()) throw new Invalid("step '" + id + "': 'needs' must be a list of step ids");
          if (!needs.contains(d.textValue())) needs.add(d.textValue());
        }
      }
      JsonNode params = s.get("params");
      if (params == null || params.isNull()) params = Json.obj();
      if (!params.isObject()) throw new Invalid("step '" + id + "': 'params' must be an object");
      if (checkParams) knownParams(params, type, handlers, "the params of step '" + id + "'");
      try {
        switch (type) {
          case "sleep" -> {
            JsonNode d = params.get("duration_ms");
            if (d == null || !d.isNumber() || d.asLong() < 0 || d.asLong() > MAX_WAIT_MS)
              throw new Invalid("a sleep step needs params.duration_ms, a number of milliseconds up to one year");
          }
          case "wait" -> {
            JsonNode sig = params.get("signal");
            if (sig == null || !sig.isTextual() || sig.textValue().isBlank()) throw new Invalid("a wait step needs params.signal, the name of the signal it waits for");
            if (checkParams && sig.textValue().length() > Engine.MAX_SIGNAL_NAME) throw new Invalid("params.signal can be at most " + Engine.MAX_SIGNAL_NAME + " characters");
            JsonNode t = params.get("timeout_ms");
            if (t != null && (!t.isNumber() || t.asLong() < 0 || t.asLong() > MAX_WAIT_MS)) throw new Invalid("params.timeout_ms must be a number of milliseconds up to one year");
          }
          case "map" -> {
            JsonNode over = params.get("over");
            if (over == null || !(over.isArray() || (over.isTextual() && Template.isPlaceholder(over.textValue()))))
              throw new Invalid("a map step needs params.over, the list to go through: one placeholder such as {{steps.ID.output.items}}, or a list written out");
            if (over.size() > MAX_ITEMS) throw new Invalid("params.over has " + over.size() + " items; a map step takes at most " + MAX_ITEMS);
          }
          default -> { if (checkParams) handlers.get(type).validate(params); }
        }
      } catch (Invalid e) {
        throw new Invalid("step '" + id + "': " + e.getMessage());
      } catch (IllegalArgumentException e) {
        throw new Invalid("step '" + id + "': " + e.getMessage());
      }
      long timeout = longField(s, "timeout_ms", 0, 0, MAX_WAIT_MS, id);
      // The engine handles these two itself and never applies a step's own time limit to them, so say where it belongs.
      if (checkParams && timeout > 0 && type.equals("wait"))
        throw new Invalid("step '" + id + "': a wait step's time limit goes in params.timeout_ms, not in the step's timeout_ms");
      if (checkParams && timeout > 0 && type.equals("map"))
        throw new Invalid("step '" + id + "': a map step has no timeout_ms of its own; put one in 'each', for every try of an item, or on the workflow");
      if (checkParams && timeout > 0 && type.equals("sleep"))
        throw new Invalid("step '" + id + "': a sleep step cannot have a timeout_ms; it ends after params.duration_ms");
      // Nor does it try them again: a sleep cannot fail, and a wait that ran out of time is not helped by waiting once more.
      if (checkParams && s.hasNonNull("retry") && type.equals("map"))
        throw new Invalid("step '" + id + "': a map step tries its items again, not itself; put the 'retry' in 'each'");
      if (checkParams && s.hasNonNull("retry") && Steps.NATIVE.contains(type))
        throw new Invalid("step '" + id + "': a " + type + " step is never tried again, so it cannot have a 'retry'"
            + (type.equals("wait") ? "; give it a longer params.timeout_ms instead" : ""));
      String when = s.path("when").isTextual() && !s.get("when").textValue().isBlank() ? s.get("when").textValue() : null;
      Expr.Node cond = null;
      if (when != null) {
        try { cond = Expr.parse(when, checkParams); } catch (IllegalArgumentException e) { throw new Invalid("step '" + id + "': 'when' is not valid: " + e.getMessage()); }
      } else if (s.has("when") && !s.get("when").isNull() && !s.get("when").isTextual()) {
        throw new Invalid("step '" + id + "': 'when' must be text such as \"input.total > 400\"");
      }
      // A definition saved before steps could be undone may hold anything under "undo"; it was ignored then and still is.
      Undo undo = null;
      try { undo = undo(s.get("undo"), id, type, handlers, checkParams); } catch (Invalid e) { if (checkParams) throw e; }
      Repeat repeat = null;
      try { repeat = repeat(s.get("repeat"), id, type, checkParams); } catch (Invalid e) { if (checkParams) throw e; }   // ignored before there was such a thing, like an undo
      Each each = null;
      if (type.equals("map")) each = each(s.get("each"), params, id, handlers, checkParams);
      else if (checkParams && s.hasNonNull("each")) throw new Invalid("step '" + id + "': only a map step can have an 'each'; this one is of type " + type);
      byId.put(id, new Step(id, type, List.copyOf(needs), params, retry(s.get("retry"), id, checkParams), timeout, when, cond, undo, repeat, each));
    }

    for (Step s : byId.values())
      for (String d : s.needs()) {
        if (d.equals(s.id())) throw new Invalid("step '" + s.id() + "' needs itself");
        if (!byId.containsKey(d)) throw new Invalid("step '" + s.id() + "' needs '" + d + "', which is not a step in this workflow");
      }

    // A workflow must be finishable: if steps wait on each other in a circle, none can ever start.
    Map<String, Integer> waiting = new HashMap<>();
    for (Step s : byId.values()) waiting.put(s.id(), s.needs().size());
    ArrayDeque<String> ready = new ArrayDeque<>();
    waiting.forEach((id, c) -> { if (c == 0) ready.add(id); });
    int done = 0;
    while (!ready.isEmpty()) {
      String id = ready.poll();
      done++;
      for (Step s : byId.values())
        if (s.needs().contains(id) && waiting.merge(s.id(), -1, Integer::sum) == 0) ready.add(s.id());
    }
    if (done < byId.size()) {
      List<String> stuck = waiting.entrySet().stream().filter(e -> e.getValue() > 0).map(Map.Entry::getKey).sorted().toList();
      throw new Invalid("these steps wait on each other in a circle, so none could start: " + String.join(", ", stuck));
    }

    // A step may only read the output of a step that is certain to have finished before it.
    Map<String, Set<String>> before = new HashMap<>();
    for (Step s : byId.values()) {
      List<List<String>> refs = new ArrayList<>();
      if (checkParams) { wellFormed(s.params(), "step '" + s.id() + "'"); plainNames(s.params(), "step '" + s.id() + "'"); }
      Template.refs(s.params(), refs);
      if (s.cond() != null) Expr.refs(s.cond(), refs);
      Set<String> anc = ancestors(s.id(), byId, before);
      for (List<String> r : refs) {
        String shown = String.join(".", r);
        switch (r.get(0)) {
          case "input" -> { }
          case "run" -> { if (checkParams) runPath(r, "step '" + s.id() + "'"); }
          case "secret" -> { if (s.cond() != null) inCondition(s); secretPath(r, s.type(), "step '" + s.id() + "'"); }
          case "steps" -> {
            if (r.size() < 3 || !(r.get(2).equals("output") || r.get(2).equals("status")))
              throw new Invalid("step '" + s.id() + "' reads '" + shown + "'; use steps.ID.output or steps.ID.status");
            if (!byId.containsKey(r.get(1))) throw new Invalid("step '" + s.id() + "' reads '" + shown + "', but there is no step '" + r.get(1) + "'");
            if (checkParams && r.get(1).equals(s.id()))
              throw new Invalid("step '" + s.id() + "' reads '" + shown + "', which is its own "
                  + (r.get(2).equals("status") ? "status" : "output, and that does not exist until the step has finished") + "; only its undo can read it");
            if (!anc.contains(r.get(1)))
              throw new Invalid("step '" + s.id() + "' reads '" + shown + "', but '" + r.get(1) + "' is not certain to finish first; add it to 'needs'");
          }
          default -> throw new Invalid("step '" + s.id() + "' reads '" + shown + "'; a path starts with input, steps, run or secret");
        }
      }
    }

    // The condition of a repeat is looked at each time its step has succeeded, so it can read what that step returned.
    for (Step s : byId.values()) {
      if (s.repeat() == null || !checkParams) continue;
      List<List<String>> refs = new ArrayList<>();
      Expr.refs(s.repeat().cond(), refs);
      Set<String> anc = ancestors(s.id(), byId, before);
      String who = "the repeat of step '" + s.id() + "'", own = "steps." + s.id() + ".output";
      boolean looks = false;
      for (List<String> r : refs) {
        String shown = String.join(".", r);
        switch (r.get(0)) {
          case "input" -> { }
          case "run" -> runPath(r, who);
          case "secret" -> throw new Invalid(who + " reads a secret in its 'until'; a secret can only be used in params");
          case "steps" -> {
            if (r.size() < 3 || !(r.get(2).equals("output") || r.get(2).equals("status")))
              throw new Invalid(who + " reads '" + shown + "'; use steps.ID.output or steps.ID.status");
            if (!byId.containsKey(r.get(1))) throw new Invalid(who + " reads '" + shown + "', but there is no step '" + r.get(1) + "'");
            if (r.get(1).equals(s.id())) {
              if (r.get(2).equals("status")) throw new Invalid(who + " reads '" + shown + "', its own status, which is the same every time; read " + own);
              looks = true;
            } else if (!anc.contains(r.get(1))) {
              throw new Invalid(who + " reads '" + shown + "', but '" + r.get(1) + "' is not certain to finish before '" + s.id() + "'; add it to 'needs'");
            }
          }
          default -> throw new Invalid(who + " reads '" + shown + "'; a path starts with input, steps or run");
        }
      }
      if (!looks) throw new Invalid(who + " has an 'until' that does not look at what the step returned, so repeating it could not change the answer; read " + own);
    }

    // What is done with each item reads what the map step could, and the item. Its undo can also read what it returned for that item.
    for (Step s : byId.values()) {
      if (s.each() == null || !checkParams) continue;
      Step e = s.each().step();
      Set<String> anc = ancestors(s.id(), byId, before);
      for (boolean undo : new boolean[] {false, true}) {
        if (undo && e.undo() == null) continue;
        JsonNode params = undo ? e.undo().params() : e.params();
        String who = (undo ? "the undo in the 'each' of step '" : "the 'each' of step '") + s.id() + "'";
        wellFormed(params, who);
        plainNames(params, who);
        List<List<String>> refs = new ArrayList<>();
        Template.refs(params, refs);
        for (List<String> r : refs) {
          String shown = String.join(".", r);
          switch (r.get(0)) {
            case "input", "item" -> { }
            case "index" -> { if (r.size() > 1) throw new Invalid(who + " reads '" + shown + "'; index is a number, the item's place in the list from 0"); }
            case "run" -> runPath(r, who);
            case "secret" -> secretPath(r, undo ? e.undo().type() : e.type(), who);
            case "steps" -> {
              if (r.size() < 3 || !(r.get(2).equals("output") || r.get(2).equals("status")))
                throw new Invalid(who + " reads '" + shown + "'; use steps.ID.output or steps.ID.status");
              if (!byId.containsKey(r.get(1))) throw new Invalid(who + " reads '" + shown + "', but there is no step '" + r.get(1) + "'");
              if (r.get(1).equals(s.id()) ? !undo : !anc.contains(r.get(1)))
                throw new Invalid(who + " reads '" + shown + "', but " + (r.get(1).equals(s.id())
                    ? "that does not exist until every item is done; only an undo can read it, as what was returned for its item"
                    : "'" + r.get(1) + "' is not certain to finish before '" + s.id() + "'; add it to 'needs'"));
            }
            default -> throw new Invalid(who + " reads '" + shown + "'; a path starts with item, index, input, steps, run or secret");
          }
        }
      }
    }

    // An undo runs after its step completed, so it can read that step and whatever was certain to finish before it.
    for (Step s : byId.values()) {
      if (s.undo() == null || !checkParams) continue;
      List<List<String>> refs = new ArrayList<>();
      wellFormed(s.undo().params(), "the undo of step '" + s.id() + "'");
      plainNames(s.undo().params(), "the undo of step '" + s.id() + "'");
      Template.refs(s.undo().params(), refs);
      Set<String> anc = ancestors(s.id(), byId, before);
      for (List<String> r : refs) {
        String shown = String.join(".", r);
        String who = "the undo of step '" + s.id() + "'";
        switch (r.get(0)) {
          case "input" -> { }
          case "run" -> runPath(r, who);
          case "secret" -> secretPath(r, s.undo().type(), who);
          case "steps" -> {
            if (r.size() < 3 || !(r.get(2).equals("output") || r.get(2).equals("status")))
              throw new Invalid(who + " reads '" + shown + "'; use steps.ID.output or steps.ID.status");
            if (!byId.containsKey(r.get(1))) throw new Invalid(who + " reads '" + shown + "', but there is no step '" + r.get(1) + "'");
            if (!r.get(1).equals(s.id()) && !anc.contains(r.get(1)))
              throw new Invalid(who + " reads '" + shown + "', but '" + r.get(1) + "' is not certain to have finished before '" + s.id()
                  + "'; an undo can read its own step and the steps that one needs");
          }
          default -> throw new Invalid(who + " reads '" + shown + "'; a path starts with input, steps, run or secret");
        }
      }
    }

    boolean auto = true;
    JsonNode mode = j.get("compensation");
    if (mode != null && !mode.isNull()) {
      if (checkParams && (!mode.isTextual() || !(mode.textValue().equals("automatic") || mode.textValue().equals("manual"))))
        throw new Invalid("'compensation' must be \"automatic\" or \"manual\"");
      auto = !mode.asText().equals("manual");
      if (checkParams && byId.values().stream().noneMatch(Step::undoable))
        throw new Invalid("'compensation' is set, but no step has an 'undo'");
    }

    JsonNode limit = j.get("timeout_ms");
    long timeout = 0;
    if (limit != null && !limit.isNull()) {
      boolean ok = limit.isIntegralNumber() && limit.asLong() >= 1 && limit.asLong() <= MAX_WAIT_MS;
      // Saved while the engine did not read it, it was ignored then, and an odd value must not stop the journal being read.
      if (!ok && checkParams) throw new Invalid("the workflow's 'timeout_ms' must be a whole number of milliseconds from 1 to " + MAX_WAIT_MS + " (366 days); leave it out for no limit");
      if (ok) timeout = limit.asLong();
    }

    if (checkParams && j.hasNonNull("description") && !j.get("description").isTextual()) throw new Invalid("'description' must be text");
    String description = j.path("description").isTextual() ? j.get("description").textValue() : "";
    return new Workflow(name, version, description, List.copyOf(byId.values()), (ObjectNode) j.deepCopy(), auto, timeout);
  }

  private static void wellFormed(JsonNode params, String who) {
    String bad = Template.malformed(params);
    if (bad != null)
      throw new Invalid(who + " has '" + bad + "' in its params, which is not a placeholder the engine can fill in and would be sent as it stands; "
          + "write a path of names and numbers separated by dots, such as {{input.items.0.sku}}");
  }

  /** A secret may only go where the value is used and not kept: what these types do with their parameters is put in the journal. */
  private static void secretPath(List<String> r, String type, String who) {
    if (r.size() != 2) throw new Invalid(who + " reads '" + String.join(".", r) + "'; a secret is read as secret.NAME");
    if (Steps.NATIVE.contains(type) || type.equals("transform") || type.equals("simulate"))
      throw new Invalid(who + " reads '" + String.join(".", r) + "', which a " + type + " step would write to the journal; a secret can be used where a call is made, as in an http step");
  }

  private static void inCondition(Step s) {
    List<List<String>> refs = new ArrayList<>();
    Expr.refs(s.cond(), refs);
    if (refs.stream().anyMatch(Template::isSecret)) throw new Invalid("step '" + s.id() + "' reads a secret in its 'when'; a secret can only be used in params");
  }

  private static void plainNames(JsonNode params, String who) {
    String bad = Template.inName(params);
    if (bad != null) throw new Invalid(who + " has a placeholder in the name of the field '" + bad + "' in its params; only values are filled in, so it would be sent as it stands");
  }

  /** The run has an id and the name of its workflow, and nothing else: any other path under 'run' would always be empty. */
  private static void runPath(List<String> r, String who) {
    if (r.size() != 2 || !(r.get(1).equals("id") || r.get(1).equals("workflow")))
      throw new Invalid(who + " reads '" + String.join(".", r) + "'; the run has only run.id and run.workflow");
  }

  /** Reads what a map step does with each item. Its events are recorded under the map step's id and the item's number. */
  private static Each each(JsonNode e, JsonNode mapParams, String id, Map<String, Steps.Handler> handlers, boolean checkParams) {
    String who = "step '" + id + "': ";
    if (e == null || !e.isObject()) throw new Invalid(who + "a map step needs an 'each', what to do with each item: an object with a 'type' and 'params', like a step");
    for (String field : List.of("id", "needs", "when", "repeat", "each"))
      if (e.has(field)) throw new Invalid(who + "'each' cannot have '" + field + "'; it is one step, run once for every item");
    if (checkParams) known(e, EACH_FIELDS, "the 'each' of step '" + id + "'", "It");
    String type = e.path("type").asText("");
    if (type.isBlank()) throw new Invalid(who + "'each' needs a 'type' such as http or transform");
    if (Steps.NATIVE.contains(type)) throw new Invalid(who + "'each' cannot be a " + type + "; it has to do something with the item, such as an http call");
    if (!handlers.containsKey(type))
      throw new Invalid(who + "'each' has unknown type '" + type + "'; known types: " + String.join(", ", handlers.keySet().stream().sorted().toList()));
    JsonNode params = e.get("params");
    if (params == null || params.isNull()) params = Json.obj();
    if (!params.isObject()) throw new Invalid(who + "the 'params' of 'each' must be an object");
    if (checkParams) {
      knownParams(params, type, handlers, "the params in the 'each' of step '" + id + "'");
      try { handlers.get(type).validate(params); }
      catch (IllegalArgumentException x) { throw new Invalid(who + "each: " + x.getMessage()); }
    }
    Step step = new Step(id, type, List.of(), params, retry(e.get("retry"), id, checkParams), longField(e, "timeout_ms", 0, 0, MAX_WAIT_MS, id),
        null, null, undo(e.get("undo"), id, type, handlers, checkParams), null, null);
    return new Each(step, (int) longField(mapParams, "max_at_once", ITEMS_AT_ONCE, 1, MAX_ITEMS, id));
  }

  private static Repeat repeat(JsonNode r, String id, String type, boolean checkParams) {
    if (r == null || r.isNull()) return null;
    String who = "step '" + id + "': ";
    if (!r.isObject()) throw new Invalid(who + "'repeat' must be an object with 'until' and 'max_times'");
    if (Steps.NATIVE.contains(type)) throw new Invalid(who + "a " + type + " step cannot have a 'repeat'; put it on the step whose result is being waited for");
    if (checkParams) known(r, REPEAT_FIELDS, "the 'repeat' of step '" + id + "'", "It");
    JsonNode until = r.get("until");
    if (until == null || !until.isTextual() || until.textValue().isBlank())
      throw new Invalid(who + "'repeat' needs an 'until', the condition that ends it, such as \"steps." + id + ".output.body.ready == true\"");
    Expr.Node cond;
    try { cond = Expr.parse(until.textValue(), checkParams); } catch (IllegalArgumentException e) { throw new Invalid(who + "'until' is not valid: " + e.getMessage()); }
    if (!r.hasNonNull("max_times")) throw new Invalid(who + "'repeat' needs 'max_times', the most times the step may run, from 1 to " + MAX_REPEATS);
    return new Repeat(until.textValue(), cond, (int) longField(r, "max_times", 1, 1, MAX_REPEATS, id), longField(r, "delay_ms", 1000, 0, 86_400_000, id));
  }

  private static Undo undo(JsonNode u, String id, String stepType, Map<String, Steps.Handler> handlers, boolean checkParams) {
    if (u == null || u.isNull()) return null;
    String who = "step '" + id + "': ";
    if (!u.isObject()) throw new Invalid(who + "'undo' must be an object with a 'type' and 'params', like a step");
    if (stepType.equals("map")) throw new Invalid(who + "a map step is undone item by item, so its 'undo' goes in 'each'");
    if (stepType.equals("sleep")) throw new Invalid(who + "a sleep step changes nothing, so it cannot have an 'undo'");
    if (stepType.equals("wait")) throw new Invalid(who + "a wait step changes nothing, so it cannot have an 'undo'; put the undo on the step that acts on the signal");
    for (String field : List.of("needs", "when", "undo", "id", "repeat"))
      if (u.has(field)) throw new Invalid(who + "an undo cannot have '" + field + "'; it runs only when its step completed and the run is being undone");
    if (checkParams) known(u, UNDO_FIELDS, "the undo of step '" + id + "'", "An undo");
    String type = u.path("type").asText("");
    if (type.isBlank()) throw new Invalid(who + "the undo needs a 'type' such as http or transform");
    if (Steps.NATIVE.contains(type)) throw new Invalid(who + "an undo cannot be a " + type + "; it has to do something, such as an http call");
    if (!handlers.containsKey(type))
      throw new Invalid(who + "the undo has unknown type '" + type + "'; known types: " + String.join(", ", handlers.keySet().stream().sorted().toList()));
    JsonNode params = u.get("params");
    if (params == null || params.isNull()) params = Json.obj();
    if (!params.isObject()) throw new Invalid(who + "the undo's 'params' must be an object");
    if (checkParams) {
      knownParams(params, type, handlers, "the undo params of step '" + id + "'");
      try { handlers.get(type).validate(params); }
      catch (IllegalArgumentException e) { throw new Invalid(who + "undo: " + e.getMessage()); }
    }
    return new Undo(type, params, retry(u.get("retry"), id, checkParams), longField(u, "timeout_ms", 0, 0, MAX_WAIT_MS, id));
  }

  private static Set<String> ancestors(String id, Map<String, Step> byId, Map<String, Set<String>> memo) {
    Set<String> known = memo.get(id);
    if (known != null) return known;
    Set<String> out = new HashSet<>();
    for (String d : byId.get(id).needs()) { out.add(d); out.addAll(ancestors(d, byId, memo)); }
    memo.put(id, out);
    return out;
  }

  private static final List<String> WORKFLOW_FIELDS = List.of("name", "description", "steps", "timeout_ms", "compensation", "example_input");
  private static final List<String> STEP_FIELDS = List.of("id", "type", "needs", "params", "retry", "timeout_ms", "when", "undo", "repeat", "each");
  private static final List<String> EACH_FIELDS = List.of("type", "params", "retry", "timeout_ms", "undo");
  private static final List<String> REPEAT_FIELDS = List.of("until", "max_times", "delay_ms");
  private static final List<String> UNDO_FIELDS = List.of("type", "params", "retry", "timeout_ms");
  private static final List<String> RETRY_FIELDS = List.of("max_attempts", "backoff_ms", "multiplier", "max_backoff_ms");

  /**
   * Refuses a field the engine would not look at. A misspelt 'retry' or 'needs' would otherwise be saved
   * and ignored, and the workflow would run without the retries or the ordering its author asked for.
   */
  private static void known(JsonNode o, List<String> fields, String where, String what) {
    for (var it = o.fieldNames(); it.hasNext(); ) {
      String f = it.next();
      if (fields.contains(f)) continue;
      String near = null;
      String low = f.toLowerCase(java.util.Locale.ROOT);
      for (String k : fields) {
        int shared = 0;
        while (shared < Math.min(low.length(), k.length()) && low.charAt(shared) == k.charAt(shared)) shared++;
        // Close in spelling ('need'), or the same word begun the same way ('retries', 'timeout').
        if (distance(low, k) <= (k.length() > 3 ? 2 : 1) || shared >= Math.min(4, k.length())) { near = k; break; }
      }
      throw new Invalid(where + " has a field '" + f + "', which is not one the engine knows" + (near != null ? "; did you mean '" + near + "'?" : "")
          + " " + what + " can have " + (fields.size() == 1 ? "only " + fields.get(0) : String.join(", ", fields.subList(0, fields.size() - 1)) + " and " + fields.get(fields.size() - 1)));
    }
  }

  /** As {@link #known} for what a step type reads. A wait with 'timeout' for 'timeout_ms' would never give up. */
  private static void knownParams(JsonNode params, String type, Map<String, Steps.Handler> handlers, String where) {
    List<String> reads = switch (type) {
      case "sleep" -> List.of("duration_ms");
      case "wait" -> List.of("signal", "timeout_ms");
      case "map" -> List.of("over", "max_at_once");
      default -> handlers.get(type).reads();
    };
    if (reads != null) known(params, reads, where, (type.equals("http") ? "An " : "A ") + type + " step");
  }

  /** How many single-character changes turn one word into the other. */
  private static int distance(String a, String b) {
    int[] row = new int[b.length() + 1];
    for (int j = 0; j <= b.length(); j++) row[j] = j;
    for (int i = 1; i <= a.length(); i++) {
      int diag = row[0];
      row[0] = i;
      for (int j = 1; j <= b.length(); j++) {
        int up = row[j];
        row[j] = Math.min(Math.min(row[j] + 1, row[j - 1] + 1), diag + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
        diag = up;
      }
    }
    return row[b.length()];
  }

  private static Retry retry(JsonNode r, String id, boolean checkParams) {
    if (r == null || r.isNull()) return Retry.NONE;
    if (!r.isObject()) throw new Invalid("step '" + id + "': 'retry' must be an object");
    if (checkParams) known(r, RETRY_FIELDS, "the 'retry' of step '" + id + "'", "It");
    int max = (int) longField(r, "max_attempts", 3, 1, 50, id);
    long backoff = longField(r, "backoff_ms", 1000, 0, 3_600_000, id);
    double mult = r.path("multiplier").asDouble(2);
    if (!r.path("multiplier").isMissingNode() && (!r.get("multiplier").isNumber() || mult < 1 || mult > 10))
      throw new Invalid("step '" + id + "': retry.multiplier must be a number from 1 to 10");
    // The usual cap is there to stop the waits growing, not to shorten the first one that was asked for.
    long cap = longField(r, "max_backoff_ms", Math.max(60_000, backoff), 0, 86_400_000, id);
    if (checkParams && cap < backoff)
      throw new Invalid("step '" + id + "': retry.max_backoff_ms (" + cap + ") is less than backoff_ms (" + backoff + "), so the wait asked for would never be used");
    return new Retry(max, backoff, mult, cap);
  }

  private static long longField(JsonNode o, String field, long dflt, long min, long max, String id) {
    JsonNode v = o.get(field);
    if (v == null || v.isNull()) return dflt;
    if (!v.isIntegralNumber() || v.asLong() < min || v.asLong() > max)
      throw new Invalid("step '" + id + "': " + field + " must be a whole number from " + min + " to " + max);
    return v.asLong();
  }
}
