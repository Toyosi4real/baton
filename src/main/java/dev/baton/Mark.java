package dev.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * The file beside a journal whose engine is not to do any work: because it is the copy of a standby, or because
 * another server was promoted in its place. Without one, the folder is a primary's. It is not in the journal
 * itself, because a standby's journal is the same as the primary's, record for record.
 *
 * @param role    "standby" or "superseded"
 * @param server  this server's own name if it is a standby, or that of the one that took its place
 * @param primary the address a standby follows
 * @param era     for a server that was replaced, the number of the era of the one that replaced it
 */
record Mark(String role, String server, String primary, int era) {
  private static final String FILE = "standing.json";

  boolean standby() { return role.equals("standby"); }

  static Mark read(Path folder) throws IOException {
    String text;
    try { text = Files.readString(folder.resolve(FILE)); } catch (NoSuchFileException e) { return null; }
    try {
      JsonNode j = Json.parse(text);
      String role = j.path("role").asText();
      if ((role.equals("standby") || role.equals("superseded")) && j.path("server").isTextual())
        return new Mark(role, j.get("server").textValue(), j.path("primary").isTextual() ? j.get("primary").textValue() : null, j.path("era").asInt());
    } catch (IllegalArgumentException e) { /* said below */ }
    // Taken for absent, it would let a standby go to work beside its primary.
    throw new IOException(folder.resolve(FILE) + ", which says what this server is to the journal, cannot be understood");
  }

  void write(Path folder) throws IOException {
    ObjectNode j = Json.obj().put("role", role).put("server", server);
    if (primary != null) j.put("primary", primary);
    if (era > 0) j.put("era", era);
    Path tmp = folder.resolve(FILE + ".tmp");
    try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
      ByteBuffer b = ByteBuffer.wrap((Json.text(j) + "\n").getBytes(StandardCharsets.UTF_8));
      while (b.hasRemaining()) out.write(b);
      out.force(true);
    }
    Files.move(tmp, folder.resolve(FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    Journal.syncFolder(folder);
  }

  static void delete(Path folder) throws IOException {
    if (Files.deleteIfExists(folder.resolve(FILE))) Journal.syncFolder(folder);
  }
}
