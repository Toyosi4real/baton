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

  public record Step(String id, String type, List<String> needs, JsonNode params, Retry retry, long timeoutMs,
                     String when, Expr.Node cond) {}

  public record Workflow(String name, int version, String description, List<Step> steps, ObjectNode raw) {
    public Step step(String id) {
      for (Step s : steps) if (s.id().equals(id)) return s;
      return null;
    }
  }

  private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");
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
    JsonNode steps = j.get("steps");
    if (steps == null || !steps.isArray() || steps.isEmpty()) throw new Invalid("'steps' must be a list with at least one step");
    if (steps.size() > 200) throw new Invalid("a workflow can have at most 200 steps");

    Map<String, Step> byId = new LinkedHashMap<>();
    for (JsonNode s : steps) {
      if (!s.isObject()) throw new Invalid("each step must be an object");
      String id = s.path("id").isTextual() ? s.get("id").textValue() : null;
      if (id == null || !NAME.matcher(id).matches()) throw new Invalid("every step needs an 'id' made of lower-case letters, digits, '-' or '_'");
      if (byId.containsKey(id)) throw new Invalid("two steps are both called '" + id + "'");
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
            JsonNode t = params.get("timeout_ms");
            if (t != null && (!t.isNumber() || t.asLong() < 0 || t.asLong() > MAX_WAIT_MS)) throw new Invalid("params.timeout_ms must be a number of milliseconds up to one year");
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
      if (checkParams && timeout > 0 && type.equals("sleep"))
        throw new Invalid("step '" + id + "': a sleep step cannot have a timeout_ms; it ends after params.duration_ms");
      String when = s.path("when").isTextual() && !s.get("when").textValue().isBlank() ? s.get("when").textValue() : null;
      Expr.Node cond = null;
      if (when != null) {
        try { cond = Expr.parse(when, checkParams); } catch (IllegalArgumentException e) { throw new Invalid("step '" + id + "': 'when' is not valid: " + e.getMessage()); }
      } else if (s.has("when") && !s.get("when").isNull() && !s.get("when").isTextual()) {
        throw new Invalid("step '" + id + "': 'when' must be text such as \"input.total > 400\"");
      }
      byId.put(id, new Step(id, type, List.copyOf(needs), params, retry(s.get("retry"), id), timeout, when, cond));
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
      Template.refs(s.params(), refs);
      if (s.cond() != null) Expr.refs(s.cond(), refs);
      Set<String> anc = ancestors(s.id(), byId, before);
      for (List<String> r : refs) {
        String shown = String.join(".", r);
        switch (r.get(0)) {
          case "input", "run" -> { }
          case "steps" -> {
            if (r.size() < 3 || !(r.get(2).equals("output") || r.get(2).equals("status")))
              throw new Invalid("step '" + s.id() + "' reads '" + shown + "'; use steps.ID.output or steps.ID.status");
            if (!byId.containsKey(r.get(1))) throw new Invalid("step '" + s.id() + "' reads '" + shown + "', but there is no step '" + r.get(1) + "'");
            if (!anc.contains(r.get(1)))
              throw new Invalid("step '" + s.id() + "' reads '" + shown + "', but '" + r.get(1) + "' is not certain to finish first; add it to 'needs'");
          }
          default -> throw new Invalid("step '" + s.id() + "' reads '" + shown + "'; a path starts with input, steps or run");
        }
      }
    }

    String description = j.path("description").isTextual() ? j.get("description").textValue() : "";
    return new Workflow(name, version, description, List.copyOf(byId.values()), (ObjectNode) j.deepCopy());
  }

  private static Set<String> ancestors(String id, Map<String, Step> byId, Map<String, Set<String>> memo) {
    Set<String> known = memo.get(id);
    if (known != null) return known;
    Set<String> out = new HashSet<>();
    for (String d : byId.get(id).needs()) { out.add(d); out.addAll(ancestors(d, byId, memo)); }
    memo.put(id, out);
    return out;
  }

  private static Retry retry(JsonNode r, String id) {
    if (r == null || r.isNull()) return Retry.NONE;
    if (!r.isObject()) throw new Invalid("step '" + id + "': 'retry' must be an object");
    int max = (int) longField(r, "max_attempts", 3, 1, 50, id);
    long backoff = longField(r, "backoff_ms", 1000, 0, 3_600_000, id);
    double mult = r.path("multiplier").asDouble(2);
    if (!r.path("multiplier").isMissingNode() && (!r.get("multiplier").isNumber() || mult < 1 || mult > 10))
      throw new Invalid("step '" + id + "': retry.multiplier must be a number from 1 to 10");
    long cap = longField(r, "max_backoff_ms", 60_000, 0, 86_400_000, id);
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
