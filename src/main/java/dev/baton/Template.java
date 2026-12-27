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
 * stays a number, an object stays an object); inside longer text it is written out.
 */
final class Template {
  private Template() {}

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

  private static List<String> path(String s) { return Arrays.asList(s.split("\\.")); }
}
