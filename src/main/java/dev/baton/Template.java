package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fills {{path}} placeholders in a step's parameters from the run.
 * A string that is exactly one placeholder becomes the value itself (a number
 * stays a number, an object stays an object, and a value that is not there is null);
 * inside longer text it is written out, and there a value that is not there is an
 * error: "/orders/null" is never what the author of the workflow meant.
 */
final class Template {
  private Template() {}

  /** A placeholder inside longer text read a value that is not there. */
  static final class Missing extends RuntimeException {
    private static final long serialVersionUID = 1L;
    Missing(String placeholder, String text) {
      super("{{" + placeholder + "}} has no value, and it is part of the text '" + (text.length() > 120 ? text.substring(0, 120) + "…" : text)
          + "', where it would have been written as 'null'");
    }
  }

  /** A secret a step asks for is not set. */
  static final class NoSecret extends RuntimeException {
    private static final long serialVersionUID = 1L;
    NoSecret(String name) { super("the secret '" + name + "' is not set; start the server with " + ENV + name + " in its environment"); }
  }

  static final String ENV = "BATON_SECRET_";

  private static final Pattern T = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_.\\-]*)\\s*\\}\\}");

  /** Where a step reads its secrets: a name to a value, or null if there is none of that name. */
  interface Secrets { String get(String name); }

  /** As below, leaving {{secret.NAME}} as it stands: what is recorded and shown. */
  static JsonNode resolve(JsonNode node, JsonNode ctx) { return resolve(node, ctx, null); }

  /** @param secrets where to read secrets, for what is handed to the step and nothing else */
  static JsonNode resolve(JsonNode node, JsonNode ctx, Secrets secrets) {
    if (node == null) return null;
    if (node.isTextual()) {
      String s = node.textValue();
      Matcher m = T.matcher(s);
      if (!m.find()) return node;
      if (m.start() == 0 && m.end() == s.length()) return isSecret(path(m.group(1))) ? TextNode.valueOf(secret(m, secrets)) : Expr.lookup(ctx, path(m.group(1)));
      StringBuilder sb = new StringBuilder();
      m.reset();
      while (m.find()) {
        if (isSecret(path(m.group(1)))) { m.appendReplacement(sb, Matcher.quoteReplacement(secret(m, secrets))); continue; }
        JsonNode v = Expr.lookup(ctx, path(m.group(1)));
        if (v.isNull()) throw new Missing(m.group(1), s);
        m.appendReplacement(sb, Matcher.quoteReplacement(v.isValueNode() ? v.asText() : Json.text(v)));
      }
      m.appendTail(sb);
      return TextNode.valueOf(sb.toString());
    }
    if (node.isObject()) {
      ObjectNode out = Json.obj();
      node.fields().forEachRemaining(e -> out.set(e.getKey(), resolve(e.getValue(), ctx, secrets)));
      return out;
    }
    if (node.isArray()) {
      ArrayNode out = Json.arr();
      node.forEach(n -> out.add(resolve(n, ctx, secrets)));
      return out;
    }
    return node;
  }

  /** Whether this text is one placeholder and nothing else, and so becomes the value itself. */
  static boolean isPlaceholder(String text) { return T.matcher(text).matches(); }

  static boolean isSecret(List<String> path) { return path.get(0).equals("secret"); }

  private static String secret(Matcher m, Secrets secrets) {
    if (secrets == null) return m.group();
    String name = path(m.group(1)).get(1), value = secrets.get(name);
    if (value == null) throw new NoSecret(name);
    return value;
  }

  /** The names of the secrets this value asks for. */
  static Set<String> secretsIn(JsonNode node) {
    List<List<String>> refs = new ArrayList<>();
    refs(node, refs);
    Set<String> out = new LinkedHashSet<>();
    for (List<String> r : refs) if (isSecret(r)) out.add(r.get(1));
    return out;
  }

  /** Puts the placeholder back wherever one of these secrets appears, as in the answer of a server that repeats what it was sent. */
  static String hide(String text, Map<String, String> secrets) {
    if (text == null) return null;
    for (Map.Entry<String, String> e : secrets.entrySet()) if (!e.getValue().isEmpty()) text = text.replace(e.getValue(), "{{secret." + e.getKey() + "}}");
    return text;
  }

  static JsonNode hide(JsonNode node, Map<String, String> secrets) {
    if (node == null || secrets.isEmpty()) return node;
    if (node.isTextual()) return TextNode.valueOf(hide(node.textValue(), secrets));
    if (node.isObject()) {
      ObjectNode out = Json.obj();
      node.fields().forEachRemaining(e -> out.set(hide(e.getKey(), secrets), hide(e.getValue(), secrets)));
      return out;
    }
    if (node.isArray()) {
      ArrayNode out = Json.arr();
      node.forEach(n -> out.add(hide(n, secrets)));
      return out;
    }
    return node;
  }

  /** Every path the placeholders in this value read. */
  static void refs(JsonNode node, List<List<String>> out) {
    if (node == null) return;
    if (node.isTextual()) {
      Matcher m = T.matcher(node.textValue());
      while (m.find()) out.add(path(m.group(1)));
    } else if (node.isContainerNode()) {
      node.forEach(n -> refs(n, out));
    }
  }

  private static final Pattern BRACES = Pattern.compile("\\{\\{[^{}]*\\}\\}");
  private static final Pattern GAP = Pattern.compile("\\.\\.|\\.\\s*\\}");
  /** Only what starts like a path into the run: two braces may open anything else in a body that is not JSON. */
  private static final Pattern OPEN = Pattern.compile("\\{\\{\\s*(?:input|steps|run|secret)\\b[^{}\\s]*+(?!\\s*\\}\\})(?:\\s*\\})?");

  /**
   * The first thing in this value that is written like a placeholder but is not one, or null. Left alone it
   * would be sent as it stands, braces and all: {{input.items[0]}} or {{ input.first name }}.
   */
  static String malformed(JsonNode node) {
    if (node == null) return null;
    if (node.isTextual()) {
      Matcher m = BRACES.matcher(node.textValue());
      while (m.find()) if (!T.matcher(m.group()).matches() || GAP.matcher(m.group()).find()) return m.group();
      Matcher open = OPEN.matcher(node.textValue());
      if (open.find()) return open.group().strip();
    } else if (node.isContainerNode()) {
      for (JsonNode n : node) { String bad = malformed(n); if (bad != null) return bad; }
    }
    return null;
  }

  /** The first name of a field in this value with a placeholder in it, or null: only values are filled in. */
  static String inName(JsonNode node) {
    if (node == null || !node.isContainerNode()) return null;
    for (var it = node.fieldNames(); it.hasNext(); ) { String name = it.next(); if (T.matcher(name).find()) return name; }
    for (JsonNode n : node) { String bad = inName(n); if (bad != null) return bad; }
    return null;
  }

  private static List<String> path(String s) { return Arrays.asList(s.split("\\.")); }
}
