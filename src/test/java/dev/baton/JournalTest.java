package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalTest {
  @TempDir Path dir;

  private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }

  private List<String> readAll(Path file, long[] dropped) throws IOException {
    List<String> out = new ArrayList<>();
    try (Journal j = Journal.open(file, r -> out.add(new String(r, StandardCharsets.UTF_8)))) {
      if (dropped != null) dropped[0] = j.droppedBytes();
    }
    return out;
  }

  @Test void keepsWhatWasAppended() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) {
      j.append(b("one"));
      j.append(b("two"));
      j.sync();
    }
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("three")); }
    assertEquals(List.of("one", "two", "three"), readAll(file, null));
  }

  @Test void dropsARecordCutShortByACrash() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("first")); j.append(b("second record")); }
    byte[] all = Files.readAllBytes(file);
    Files.write(file, java.util.Arrays.copyOf(all, all.length - 5));
    long[] dropped = new long[1];
    assertEquals(List.of("first"), readAll(file, dropped));
    assertEquals(8 + 13 - 5, dropped[0]);
    // The file is usable again: the next record follows the last good one.
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("third")); }
    assertEquals(List.of("first", "third"), readAll(file, null));
  }

  @Test void dropsEverythingFromADamagedRecordOn() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("aaaa")); j.append(b("bbbb")); j.append(b("cccc")); }
    byte[] all = Files.readAllBytes(file);
    all[12 + 8 + 1] ^= 0x40;  // one flipped bit inside the second record
    Files.write(file, all);
    long[] dropped = new long[1];
    assertEquals(List.of("aaaa"), readAll(file, dropped));
    assertEquals(24, dropped[0]);
  }

  @Test void rewriteReplacesTheContents() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) {
      for (int i = 0; i < 100; i++) j.append(b("record " + i));
      long before = j.size();
      j.rewrite(List.of(b("kept 1"), b("kept 2")));
      assertTrue(j.size() < before);
      j.append(b("after"));
    }
    assertEquals(List.of("kept 1", "kept 2", "after"), readAll(file, null));
  }

  @Test void anInterruptedWriterDoesNotBreakTheJournal() throws Exception {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) {
      Thread writer = new Thread(() -> {
        Thread.currentThread().interrupt();
        j.append(b("written while interrupted"));
        j.sync();
      });
      writer.start();
      writer.join();
      j.append(b("written afterwards"));
      j.sync();
    }
    assertEquals(List.of("written while interrupted", "written afterwards"), readAll(file, null));
  }

  @Test void onlyOneProcessMayUseAFolder() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) {
      // The same JVM asking again is told the same thing another process would be.
      IOException e = assertThrows(IOException.class, () -> Journal.open(file, r -> { }));
      assertTrue(e.getMessage().contains("is using " + dir.toAbsolutePath()), e.getMessage());
    }
  }

  @Test void aJournalThatCouldNotBeReadIsLetGoOf() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("one")); }
    assertThrows(IllegalStateException.class, () -> Journal.open(file, r -> { throw new IllegalStateException("cannot make sense of this"); }));
    // The failed attempt did not keep the file locked, so the folder can be opened again without restarting the process.
    assertEquals(List.of("one"), readAll(file, null));
  }
}
