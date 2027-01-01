package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.Arrays;
import java.util.List;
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

  private static final Pattern T = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_.\\-]*)\\s*\\}\\}");

  static JsonNode resolve(JsonNode node, JsonNode ctx) {
    if (node == null) return null;
    if (node.isTextual()) {
      String s = node.textValue();
      Matcher m = T.matcher(s);
      if (!m.find()) return node;
      if (m.start() == 0 && m.end() == s.length()) return Expr.lookup(ctx, path(m.group(1)));
      StringBuilder sb = new StringBuilder();
      m.reset();
      while (m.find()) {
        JsonNode v = Expr.lookup(ctx, path(m.group(1)));
        if (v.isNull()) throw new Missing(m.group(1), s);
        m.appendReplacement(sb, Matcher.quoteReplacement(v.isValueNode() ? v.asText() : Json.text(v)));
      }
      m.appendTail(sb);
      return TextNode.valueOf(sb.toString());
    }
    if (node.isObject()) {
      ObjectNode out = Json.obj();
      node.fields().forEachRemaining(e -> out.set(e.getKey(), resolve(e.getValue(), ctx)));
      return out;
    }
    if (node.isArray()) {
      ArrayNode out = Json.arr();
      node.forEach(n -> out.add(resolve(n, ctx)));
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
  private static final Pattern OPEN = Pattern.compile("\\{\\{\\s*(?:input|steps|run)\\b[^{}\\s]*+(?!\\s*\\}\\})(?:\\s*\\})?");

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
