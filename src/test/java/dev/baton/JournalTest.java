package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

  @Test void aRecordTheDiskHadNoRoomForLeavesNothingBehind() throws IOException {
    Path file = dir.resolve("journal.log");
    java.io.RandomAccessFile[] replaced = new java.io.RandomAccessFile[1];
    try (Journal j = Journal.open(file, r -> { })) {
      j.append(b("before"));
      FullDisk disk = FullDisk.under(j, file, replaced);
      disk.full = true;
      long size = j.size();
      assertTrue(assertThrows(java.io.UncheckedIOException.class, () -> j.append(b("the disk is full while this is written"))).getMessage().contains("No space left"));
      assertEquals(size, j.size(), "half a record was left in the file");
      assertThrows(java.io.UncheckedIOException.class, () -> j.append(b("still full")));
      disk.full = false;
      j.append(b("after"));
      j.append(b("and on"));
    } finally {
      replaced[0].close();
    }
    // Half a record left in the middle would have ended the journal there, and 'after' would have been set aside as damage.
    long[] dropped = new long[1];
    assertEquals(List.of("before", "after", "and on"), readAll(file, dropped));
    assertEquals(0, dropped[0]);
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

  @Test void whatFollowsADamagedRecordIsSetAsideNotDestroyed() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("aaaa")); j.append(b("bbbb")); j.append(b("cccc")); }
    byte[] all = Files.readAllBytes(file);
    all[12 + 8 + 1] ^= 0x40;
    Files.write(file, all);
    Path kept;
    try (Journal j = Journal.open(file, r -> { })) {
      kept = j.setAside();
      assertTrue(kept.getFileName().toString().startsWith("journal.log.damaged-"), kept.toString());
      j.append(b("dddd"));
    }
    // The third record was never damaged; it is still there to be read by hand, byte for byte.
    assertEquals(java.util.HexFormat.of().formatHex(all, 12, 36), java.util.HexFormat.of().formatHex(Files.readAllBytes(kept)));
    assertEquals(List.of("aaaa", "dddd"), readAll(file, null));

    // A write that a crash cut short is only that: there is nothing behind it worth keeping, and no file is made.
    Path torn = dir.resolve("torn").resolve("journal.log");
    try (Journal j = Journal.open(torn, r -> { })) { j.append(b("first")); j.append(b("second record")); }
    byte[] whole = Files.readAllBytes(torn);
    Files.write(torn, java.util.Arrays.copyOf(whole, whole.length - 5));
    try (Journal j = Journal.open(torn, r -> { })) {
      assertEquals(16, j.droppedBytes());
      assertEquals(null, j.setAside());
    }
    try (var files = Files.list(torn.getParent())) { assertEquals(1, files.count()); }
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

  @Test void aRewriteAfterAWriteThatLeftHalfARecordKeepsEveryRecord() throws IOException {
    Path file = dir.resolve("journal.log");
    java.io.RandomAccessFile[] replaced = new java.io.RandomAccessFile[1];
    try (Journal j = Journal.open(file, r -> { })) {
      j.append(b("one"));
      FullDisk disk = FullDisk.under(j, file, replaced);
      disk.full = disk.stuck = true;
      assertThrows(java.io.UncheckedIOException.class, () -> j.append(b("a record that only half fits")));
      disk.full = disk.stuck = false;
      replaced[0].close();   // the rewrite takes the lock afresh
      j.rewrite(List.of(b("kept 1"), b("kept 2")));
      j.append(b("after"));
    }
    assertEquals(List.of("kept 1", "kept 2", "after"), readAll(file, null));
  }

  @Test void aRewriteThatFailsLeavesTheJournalWorking() throws IOException {
    Path file = dir.resolve("journal.log");
    Files.createDirectories(dir.resolve("journal.log.tmp").resolve("in the way"));
    try (Journal j = Journal.open(file, r -> { })) {
      j.append(b("one"));
      assertThrows(java.io.UncheckedIOException.class, () -> j.rewrite(List.of(b("kept"))));
      j.append(b("two"));
    }
    assertEquals(List.of("one", "two"), readAll(file, null));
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

  @Test void whatIsOnDiskIsReadBackInPieces() throws Exception {
    Path file = dir.resolve("journal.log"), copy = dir.resolve("copy");
    try (Journal j = Journal.open(file, b -> { })) {
      List<String> put = new ArrayList<>();
      for (int i = 0; i < 300; i++) { String r = i + "x".repeat(i % 7 * 50); put.add(r); j.append(r.getBytes(StandardCharsets.UTF_8)); }
      assertEquals(0, j.frames(j.generation(), 0, 1000).length, "a record that a power cut could still take is not handed out");
      j.sync();
      j.append("late".getBytes(StandardCharsets.UTF_8));
      for (int most : new int[] {1, 100, 1000, 1 << 20}) {
        List<String> got = new ArrayList<>();
        for (byte[] b; (b = j.frames(j.generation(), got.size(), most)).length > 0; )
          for (java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(b); in.hasRemaining(); ) { byte[] one = new byte[in.getInt()]; in.getInt(); in.get(one); got.add(new String(one, StandardCharsets.UTF_8)); }
        assertEquals(put, got, "in pieces of " + most);
      }
      Files.write(copy, j.part(j.generation(), 0, 1 << 20));
      assertTrue(Journal.sound(copy));
      Files.write(copy, j.part(j.generation(), 0, 1000));
      assertFalse(Journal.sound(copy), "cut in the middle of a record");
      long before = j.generation();
      j.rewrite(List.of("a".getBytes(StandardCharsets.UTF_8), "b".getBytes(StandardCharsets.UTF_8)));
      assertEquals(0, j.frames(before, 0, 1000).length, "places in the file before a rewrite mean nothing after it");
      assertEquals(null, j.part(before, 0, 1000));
      j.append("c".getBytes(StandardCharsets.UTF_8));   // still goes to the end, wherever was read last
      j.sync();
      assertEquals(j.lastCrc(), j.checksumOf(3));
      assertEquals(3, j.count());
    }
    List<String> all = new ArrayList<>();
    Journal.open(file, b -> all.add(new String(b, StandardCharsets.UTF_8))).close();
    assertEquals(List.of("a", "b", "c"), all);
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

  @Test void aRewriteKeepsWhoMayReadTheFile() throws IOException {
    org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) {
      j.append(b("one"));
      for (String mode : new String[] {"rw-------", "rw-r-----"}) {
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString(mode));
        j.rewrite(List.of(b("kept")));
        assertEquals(mode, java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
      }
    }
  }

  @Test void aNewJournalIsForItsOwnersEyesOnly() throws IOException {
    org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
    Path file = dir.resolve("new").resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("one")); }
    assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertEquals(List.of("one"), readAll(file, null));
  }

  @Test void recordsBehindOneWithADamagedLengthAreSetAsideNotDestroyed() throws IOException {
    Path file = dir.resolve("journal.log");
    try (Journal j = Journal.open(file, r -> { })) { j.append(b("aaaa")); j.append(b("bbbb")); j.append(b("cccc")); }
    byte[] all = Files.readAllBytes(file);
    all[12 + 2] ^= 0x01;   // the second record now claims to be 64 KB long, which reaches past the end of the file
    Files.write(file, all);
    try (Journal j = Journal.open(file, r -> { })) {
      assertEquals(24, j.droppedBytes());
      assertEquals(java.util.HexFormat.of().formatHex(all, 12, 36), java.util.HexFormat.of().formatHex(Files.readAllBytes(j.setAside())));
    }
    assertEquals(List.of("aaaa"), readAll(file, null));
  }
}
