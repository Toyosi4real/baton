package dev.baton;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;

/** One shared mapper and the few conversions the rest of the code needs. */
public final class Json {
  private Json() {}

  public static final ObjectMapper M = new ObjectMapper();

  public static ObjectNode obj() { return M.createObjectNode(); }
  public static ArrayNode arr() { return M.createArrayNode(); }

  /** Parses text sent by a client; a problem is the client's, so it is an IllegalArgumentException. */
  public static JsonNode parse(String s) {
    try {
      JsonNode n = s == null || s.isBlank() ? null : M.readTree(s);
      if (n == null || n.isMissingNode()) throw new IllegalArgumentException("the body is empty; send JSON");
      return n;
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("not valid JSON: " + describe(e));
    }
  }

  /** The parser's reason and where it stopped, without its notes about a source it was told not to show. */
  private static String describe(JsonProcessingException e) {
    String why = e.getOriginalMessage().replaceAll("\\[Source: [^\\]]*; line: (\\d+), column: (\\d+)\\]", "line $1, column $2");
    int nl = why.indexOf('\n');
    if (nl >= 0) why = why.substring(0, nl);
    return e.getLocation() == null ? why : why + " (line " + e.getLocation().getLineNr() + ", column " + e.getLocation().getColumnNr() + ")";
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
