package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.List;

/**
 * The small condition language used by a step's "when":
 * {@code input.total > 400 && steps.check.output.ok == true}.
 * Values are paths into the run (input, steps.ID.output, steps.ID.status, run.id),
 * numbers, quoted strings, true, false and null.
 */
final class Expr {
  private Expr() {}

  sealed interface Node permits Lit, Ref, Bin, Not {}
  record Lit(JsonNode v) implements Node {}
  record Ref(List<String> parts) implements Node {}
  record Bin(String op, Node l, Node r) implements Node {}
  record Not(Node n) implements Node {}

  /** Longest condition accepted, and how deep brackets and '!' may nest: both keep parsing and evaluating off deep recursion. */
  static final int MAX_LENGTH = 2000, MAX_DEPTH = 32;

  static Node parse(String src) {
    return parse(src, true);
  }

  /**
   * @param limits false when reading a condition back from the journal: it was accepted when it was saved,
   *               so limits added since must not stop the engine opening
   */
  static Node parse(String src, boolean limits) {
    if (limits && src.length() > MAX_LENGTH) throw new IllegalArgumentException("it is " + src.length() + " characters long; the limit is " + MAX_LENGTH);
    P p = new P(src);
    p.maxDepth = limits ? MAX_DEPTH : 400;
    Node n = p.or();
    p.ws();
    if (p.i < src.length()) throw p.err("unexpected '" + src.charAt(p.i) + "'");
    return n;
  }

  /** Every path the expression reads. */
  static void refs(Node n, List<List<String>> out) {
    switch (n) {
      case Lit l -> { }
      case Ref r -> out.add(r.parts());
      case Not x -> refs(x.n(), out);
      case Bin b -> { refs(b.l(), out); refs(b.r(), out); }
    }
  }

  static JsonNode eval(Node n, JsonNode ctx) {
    return switch (n) {
      case Lit l -> l.v();
      case Ref r -> lookup(ctx, r.parts());
      case Not x -> BooleanNode.valueOf(!truthy(eval(x.n(), ctx)));
      case Bin b -> switch (b.op()) {
        case "&&" -> BooleanNode.valueOf(truthy(eval(b.l(), ctx)) && truthy(eval(b.r(), ctx)));
        case "||" -> BooleanNode.valueOf(truthy(eval(b.l(), ctx)) || truthy(eval(b.r(), ctx)));
        default -> BooleanNode.valueOf(compare(b.op(), eval(b.l(), ctx), eval(b.r(), ctx)));
      };
    };
  }

  static boolean truthy(JsonNode v) {
    if (v == null || v.isNull() || v.isMissingNode()) return false;
    if (v.isBoolean()) return v.booleanValue();
    if (v.isNumber()) return v.doubleValue() != 0;
    if (v.isTextual()) return !v.textValue().isEmpty();
    return v.size() > 0;
  }

  /** Follows a path through objects and arrays; anything missing is null. */
  static JsonNode lookup(JsonNode ctx, List<String> parts) {
    JsonNode cur = ctx;
    for (String p : parts) {
      if (cur == null) break;
      if (cur.isArray() && p.chars().allMatch(Character::isDigit) && p.length() < 10) cur = cur.get(Integer.parseInt(p));
      else cur = cur.get(p);
    }
    return cur == null || cur.isMissingNode() ? NullNode.instance : cur;
  }

  private static boolean compare(String op, JsonNode a, JsonNode b) {
    int c;
    // Two whole numbers are compared as such: as doubles, ids above 2^53 that differ by one would be equal.
    if (a.isIntegralNumber() && b.isIntegralNumber() && a.canConvertToLong() && b.canConvertToLong()) c = Long.compare(a.longValue(), b.longValue());
    else if (a.isNumber() && b.isNumber()) c = Double.compare(a.doubleValue(), b.doubleValue());
    else if (a.isTextual() && b.isTextual()) c = a.textValue().compareTo(b.textValue());
    else {
      boolean eq = a.equals(b);
      return switch (op) { case "==" -> eq; case "!=" -> !eq; default -> false; };
    }
    return switch (op) {
      case "==" -> c == 0; case "!=" -> c != 0;
      case ">" -> c > 0; case ">=" -> c >= 0;
      case "<" -> c < 0; default -> c <= 0;
    };
  }

  private static final class P {
    private static final String[] OPS = {"==", "!=", ">=", "<=", ">", "<"};
    final String s;
    int i, depth, maxDepth = MAX_DEPTH;

    P(String s) { this.s = s; }

    IllegalArgumentException err(String m) { return new IllegalArgumentException(m + " at position " + (i + 1) + " of \"" + s + "\""); }

    void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }

    boolean eat(String tok) {
      ws();
      if (!s.startsWith(tok, i)) return false;
      i += tok.length();
      return true;
    }

    Node or() { Node l = and(); while (eat("||")) l = new Bin("||", l, and()); return l; }
    Node and() { Node l = cmp(); while (eat("&&")) l = new Bin("&&", l, cmp()); return l; }

    Node cmp() {
      Node l = unary();
      for (String op : OPS) if (eat(op)) return new Bin(op, l, unary());
      return l;
    }

    Node unary() {
      ws();
      boolean not = i < s.length() && s.charAt(i) == '!' && !s.startsWith("!=", i);
      if (!not && !s.startsWith("(", i)) return atom();
      if (++depth > maxDepth) throw err("brackets and '!' are nested more than " + maxDepth + " deep");
      i++;
      Node n;
      if (not) n = new Not(unary());
      else {
        n = or();
        if (!eat(")")) throw err("missing ')'");
      }
      depth--;
      return n;
    }

    Node atom() {
      ws();
      if (i >= s.length()) throw err("the expression ends too soon");
      char c = s.charAt(i);
      if (c == '\'' || c == '"') {
        int end = s.indexOf(c, i + 1);
        if (end < 0) throw err("a quoted string is not closed");
        String v = s.substring(i + 1, end);
        i = end + 1;
        return new Lit(TextNode.valueOf(v));
      }
      if (Character.isDigit(c) || c == '-') {
        int st = i++;
        while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
        String num = s.substring(st, i);
        try {
          return new Lit(num.contains(".") ? DoubleNode.valueOf(Double.parseDouble(num)) : LongNode.valueOf(Long.parseLong(num)));
        } catch (NumberFormatException e) { i = st; throw err("'" + num + "' is not a number"); }
      }
      if (Character.isLetter(c) || c == '_') {
        List<String> parts = new ArrayList<>();
        while (true) {
          int st = i;
          while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '-')) i++;
          if (st == i) throw err("a path has an empty part");
          parts.add(s.substring(st, i));
          if (i < s.length() && s.charAt(i) == '.') i++; else break;
        }
        if (parts.size() == 1) {
          switch (parts.get(0)) {
            case "true": return new Lit(BooleanNode.TRUE);
            case "false": return new Lit(BooleanNode.FALSE);
            case "null": return new Lit(NullNode.instance);
            default: break;
          }
        }
        return new Ref(List.copyOf(parts));
      }
      throw err("unexpected '" + c + "'");
    }
  }
}
