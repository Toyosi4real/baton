package dev.baton;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One shared mapper and the few conversions the rest of the code needs. */
public final class Json {
  private Json() {}

  /**
   * Decimals are kept as they were written. Read into a double, 123456789012345678.91 would reach the next step as
   * another number, and 1e999 as the text "Infinity".
   */
  public static final ObjectMapper M = JsonMapper.builder()
      .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
      .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
      .build();

  /** For text a person or a client wrote: whatever plain reading would drop quietly is an error here. */
  private static final ObjectReader STRICT = M.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

  public static ObjectNode obj() { return M.createObjectNode(); }
  public static ArrayNode arr() { return M.createArrayNode(); }

  /**
   * How deep objects and lists may be nested in what a run is given and passes along. Reading stops at 1,000 levels,
   * and a value gains a few each time it is put inside another: one that was written but could not be read back
   * would keep the journal from opening.
   */
  static final int MAX_DEPTH = 500;

  static boolean tooDeep(JsonNode n) { return deeper(n, MAX_DEPTH); }

  private static boolean deeper(JsonNode n, int levels) {
    if (n == null || !n.isContainerNode()) return false;
    if (levels == 0) return true;
    for (JsonNode c : n) if (deeper(c, levels - 1)) return true;
    return false;
  }

  /** Parses text sent by a client; a problem is the client's, so it is an IllegalArgumentException. */
  public static JsonNode parse(String s) {
    if (s != null && s.startsWith("\uFEFF")) s = s.substring(1);
    try {
      JsonNode n = s == null || s.isBlank() ? null : STRICT.readTree(s);
      if (n == null || n.isMissingNode()) throw new IllegalArgumentException("the body is empty; send JSON");
      return n;
    } catch (MismatchedInputException e) {
      // The one way reading into a tree can mismatch: the value was complete and then more followed.
      throw new IllegalArgumentException("not valid JSON: there is something after the end of it" + where(e));
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("not valid JSON: " + describe(e));
    }
  }

  private static final Pattern TWICE = Pattern.compile("Duplicate field '(.*)'");

  /** The parser's reason and where it stopped, without its notes about a source it was told not to show. */
  private static String describe(JsonProcessingException e) {
    String why = e.getOriginalMessage().replaceAll("\\[Source: [^\\]]*; line: (\\d+), column: (\\d+)\\]", "line $1, column $2");
    Matcher twice = TWICE.matcher(why);
    if (twice.matches()) why = "the field '" + twice.group(1) + "' is given twice in the same object";
    int nl = why.indexOf('\n');
    if (nl >= 0) why = why.substring(0, nl);
    return why + where(e);
  }

  private static String where(JsonProcessingException e) {
    return e.getLocation() == null ? "" : " (line " + e.getLocation().getLineNr() + ", column " + e.getLocation().getColumnNr() + ")";
  }

  public static JsonNode parse(byte[] b) {
    try { return M.readTree(b); } catch (IOException e) { throw new UncheckedIOException(e); }
  }

  public static byte[] bytes(JsonNode n) {
    try { return M.writeValueAsBytes(n); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
  }

  public static String text(JsonNode n) {
    try { return M.writeValueAsString(n); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
  }
}
