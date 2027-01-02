package dev.baton;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/**
 * Append-only log of records, each stored as [length:int][crc32:int][payload].
 * A record cut short or damaged by a crash fails its length or checksum test
 * when the file is next opened; it and everything after it are dropped.
 *
 * Writes go through RandomAccessFile rather than the channel: a channel closes
 * itself for good if the writing thread is interrupted, and step threads are
 * interrupted whenever a run is cancelled or the engine stops.
 */
final class Journal implements AutoCloseable {
  static final int MAX_RECORD = 16 << 20;

  private final Path path;
  RandomAccessFile raf;   // not private, so a test can put a file that fails in its place
  private FileChannel ch;
  private FileLock fileLock;
  private boolean dirty;
  private long droppedBytes;
  private Path setAside;
  private long tornAt = -1;   // where a record that was only partly written begins, if it could not be removed

  // What a standby is sent is read back from the file, and only what is known to be on disk: a record the primary
  // could still lose in a power cut must not already be part of another server's history.
  private static final int STRIDE = 64;
  private long[] marks = new long[64];   // where every 64th record begins, so that any one is found in a few short reads
  private long count, synced, syncedBytes;
  private int lastCrc;
  private long generation = java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 52);   // another number whenever the file is replaced, which moves every record

  private Journal(Path path) { this.path = path; }

  /** A journal that stores nothing, for --memory and tests. */
  static Journal memory() { return new Journal(null); }

  static Journal open(Path path, Consumer<byte[]> each) throws IOException {
    Journal j = new Journal(path);
    Files.createDirectories(path.toAbsolutePath().getParent());
    boolean made = !Files.exists(path);
    if (made && Files.getFileStore(path.toAbsolutePath().getParent()).supportsFileAttributeView(PosixFileAttributeView.class))
      Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    j.openFile();
    if (made) j.syncFolder();
    try {
      j.replay(each);
    } catch (IOException | RuntimeException e) {
      // Whoever could not read it must not also keep it locked: the folder would stay unusable until the process ended.
      j.raf.close();
      throw e;
    }
    return j;
  }

  private void replay(Consumer<byte[]> each) throws IOException {
    long good = 0, size = ch.size();
    boolean damaged = false;
    ByteBuffer head = ByteBuffer.allocate(8);
    count = synced = syncedBytes = 0;
    while (good + 8 <= size) {
      head.clear();
      readFully(ch, head, good);
      head.flip();
      int len = head.getInt(), crc = head.getInt();
      if (len <= 0 || len > MAX_RECORD) { damaged = true; break; }
      // The write of this record never finished, unless good records follow: then it is the length itself that is wrong.
      if (good + 8 + len > size) { damaged = recordWithin(good + 8, size); break; }
      ByteBuffer body = ByteBuffer.allocate(len);
      readFully(ch, body, good + 8);
      if (crcOf(body.array()) != crc) { damaged = true; break; }
      each.accept(body.array());
      counted(good, crc);
      good += 8 + len;
    }
    dirty = count > 0;   // a process that died may have left them with the operating system only
    droppedBytes = size - good;
    if (droppedBytes > 0) {
      // A record that is all there but wrong is damage, not a crash in mid-write, and good records may follow it.
      // What is cut off is kept beside the journal, so it can still be examined, rather than destroyed.
      if (damaged) {
        setAside = path.resolveSibling(path.getFileName() + ".damaged-" + System.currentTimeMillis());
        try (FileChannel out = createLikeJournal(setAside)) {
          long at = good;
          while (at < size) at += ch.transferTo(at, size - at, out);
          out.force(true);
        }
      }
      raf.setLength(good);
      raf.getFD().sync();
    }
    raf.seek(good);
  }

  /** Whether a whole record lies anywhere in this stretch, which is at most as long as the longest record. */
  private boolean recordWithin(long from, long to) throws IOException {
    ByteBuffer rest = ByteBuffer.allocate((int) (to - from));
    readFully(ch, rest, from);
    for (int at = 0; at + 8 < rest.capacity(); at++) {
      int len = rest.getInt(at);
      if (len <= 0 || len > rest.capacity() - at - 8) continue;   // true of any four bytes of text, so this costs one pass
      CRC32 c = new CRC32();
      c.update(rest.array(), at + 8, len);
      if ((int) c.getValue() == rest.getInt(at + 4)) return true;
    }
    return false;
  }

  /** Opens an empty file that whoever may read the journal, and nobody else, may read: it is about to hold the same things. */
  private FileChannel createLikeJournal(Path file) throws IOException {
    FileChannel out = FileChannel.open(file, CREATE, WRITE, TRUNCATE_EXISTING);
    try {
      if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) Files.setPosixFilePermissions(file, Files.getPosixFilePermissions(path));
    } catch (IOException e) {
      out.close();
      throw e;
    }
    return out;
  }

  /**
   * A new file, or a new name for one, is an entry in its folder, and syncing the file does not put that on disk.
   * Lost in a power cut, it would take every record written since with it.
   */
  private void syncFolder() { syncFolder(path.toAbsolutePath().getParent()); }

  static void syncFolder(Path dir) {
    try (FileChannel folder = FileChannel.open(dir, READ)) { folder.force(true); }
    catch (IOException e) { /* Windows cannot open a folder, and keeps such entries safe itself */ }
  }

  private void openFile() throws IOException {
    raf = new RandomAccessFile(path.toFile(), "rw");
    ch = raf.getChannel();
    lockFile();
  }

  private void lockFile() throws IOException {
    // A lock held by another process comes back as null; one held elsewhere in this process is an exception.
    try { fileLock = ch.tryLock(); } catch (OverlappingFileLockException e) { fileLock = null; }
    if (fileLock == null) {
      raf.close();
      throw new IOException("another Baton process is using " + path.toAbsolutePath().getParent());
    }
  }

  private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
    while (buf.hasRemaining()) {
      int n = ch.read(buf, pos + buf.position());
      if (n < 0) throw new IOException("unexpected end of journal");
    }
  }

  private static int crcOf(byte[] b) {
    CRC32 c = new CRC32();
    c.update(b);
    return (int) c.getValue();
  }

  private static ByteBuffer frame(byte[] payload) {
    ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
    buf.putInt(payload.length).putInt(crcOf(payload)).put(payload).flip();
    return buf;
  }

  /** Whether there is a file at all. */
  boolean onDisk() { return path != null; }

  Path path() { return path; }

  String location() { return path == null ? null : path.toAbsolutePath().normalize().toString(); }

  /** Bytes thrown away when the file was opened because a write had not finished. */
  long droppedBytes() { return droppedBytes; }

  /** Where those bytes were kept, if they were dropped because a record was damaged; null if nothing was, or only an unfinished write. */
  Path setAside() { return setAside; }

  /** Hands the record to the operating system. It is on disk only after {@link #sync()}. */
  synchronized void append(byte[] payload) {
    if (ch == null) return;
    long start = -1;
    try {
      if (tornAt >= 0) { cutBackTo(tornAt); tornAt = -1; }
      start = raf.getFilePointer();
      ByteBuffer frame = frame(payload);
      raf.write(frame.array());
      dirty = true;
      counted(start, frame.getInt(4));
    } catch (IOException e) {
      // A full disk takes part of a record and then refuses the rest. Left there, the part would sit in front of
      // every record written once there was room again, and the next start would stop reading at it.
      if (start >= 0) {
        try { cutBackTo(start); } catch (IOException again) { tornAt = start; }
      }
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Whether there is room for a record again: writes a few kilobytes and takes them back. Should the process die in
   * between, they begin like a record that was never finished, which the next start drops.
   */
  synchronized boolean accepts() {
    if (ch == null) return true;
    try {
      if (tornAt >= 0) { cutBackTo(tornAt); tornAt = -1; }
      long start = raf.getFilePointer();
      try {
        raf.write(ByteBuffer.allocate(4096).putInt(MAX_RECORD).array());
      } finally {
        try { cutBackTo(start); } catch (IOException e) { tornAt = start; }
      }
      return tornAt < 0;
    } catch (IOException e) {
      return false;
    }
  }

  private void cutBackTo(long length) throws IOException {
    raf.setLength(length);
    raf.seek(length);
  }

  /** @return whether there was anything to put on disk */
  synchronized boolean sync() {
    if (ch == null || !dirty) return false;
    try { raf.getFD().sync(); reached(tornAt >= 0 ? tornAt : raf.getFilePointer()); return true; } catch (IOException e) { throw new UncheckedIOException(e); }
  }

  /**
   * Replaces the whole file with these records. The new file is complete on disk before it takes the old one's name.
   * If it cannot be written or cannot take the name, the journal goes on in the old one as if this had not been asked.
   */
  synchronized void rewrite(List<byte[]> records) {
    if (ch == null) return;
    Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
    try {
      try (FileChannel out = createLikeJournal(tmp)) {
        for (byte[] r : records) { ByteBuffer buf = frame(r); while (buf.hasRemaining()) out.write(buf); }
        out.force(true);
      }
      // A part record at the end of the old file has to go before it is closed; it could not be found again afterwards.
      if (tornAt >= 0) { cutBackTo(tornAt); tornAt = -1; }
      raf.close();
      try {
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        syncFolder();
        generation++;
        count = 0;
        long at = 0;
        for (byte[] r : records) { counted(at, crcOf(r)); at += 8 + r.length; }
        reached(at);
      } finally {
        openFile();
        raf.seek(raf.length());
      }
    } catch (IOException e) {
      // What was written of the new file is no use, and on a full disk it is taking the room the journal needs.
      try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* the next rewrite starts it afresh */ }
      throw new UncheckedIOException(e);
    }
  }

  /** One more record is in the file, and begins here. */
  private void counted(long at, int crc) {
    if (count % STRIDE == 0) {
      int i = (int) (count / STRIDE);
      if (i == marks.length) marks = java.util.Arrays.copyOf(marks, i * 2);
      marks[i] = at;
    }
    count++;
    lastCrc = crc;
  }

  /** Everything counted so far is on disk, and the file is this long. */
  private void reached(long bytes) {
    dirty = false;
    synced = count;
    syncedBytes = bytes;
    notifyAll();
  }

  /** How many records the file holds. */
  synchronized long count() { return count; }

  /** How many of them are known to be on disk. */
  synchronized long synced() { return synced; }

  /** The checksum of the last record; 0 if there is none. */
  synchronized int lastCrc() { return count == 0 ? 0 : lastCrc; }

  synchronized long generation() { return generation; }

  /** Waits until more than this many records are on disk, the time is up, or there is no more reason to; {@link #wake} has that looked at. */
  synchronized void awaitSynced(long more, long maxWaitMs, java.util.function.BooleanSupplier still) throws InterruptedException {
    long deadline = System.nanoTime() + maxWaitMs * 1_000_000;
    while (ch != null && synced <= more && still.getAsBoolean()) {
      long left = (deadline - System.nanoTime()) / 1_000_000;
      if (left <= 0) return;
      wait(left);
    }
  }

  synchronized void wake() { notifyAll(); }

  /** Something to read from the file, with its place for writing put back afterwards. */
  private interface Reading<T> { T from(RandomAccessFile file) throws IOException; }

  private <T> T reading(Reading<T> what) {
    try {
      long place = raf.getFilePointer();
      try { return what.from(raf); } finally { raf.seek(place); }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Where the record after this many others begins. There has to be one. */
  private long begins(RandomAccessFile file, long after) throws IOException {
    long at = marks[(int) (after / STRIDE)];
    for (long n = after % STRIDE; n > 0; n--) { file.seek(at); at += 8 + file.readInt(); }
    return at;
  }

  /** The checksum of a record, counted from 1. */
  synchronized int checksumOf(long record) {
    return reading(file -> { file.seek(begins(file, record - 1) + 4); return file.readInt(); });
  }

  /**
   * The records after this many others that are on disk, as they stand in the file: as many as fit in that many
   * bytes, and at least one if there is one. None if the file has been replaced since the caller counted.
   */
  synchronized byte[] frames(long generation, long after, int most) {
    if (ch == null || generation != this.generation || after >= synced) return new byte[0];
    return reading(file -> {
      long from = begins(file, after);
      byte[] some = new byte[(int) Math.min(most, syncedBytes - from)];
      file.seek(from);
      file.readFully(some);
      ByteBuffer in = ByteBuffer.wrap(some);
      int whole = 0;
      while (whole + 8 <= some.length && whole + 8 + in.getInt(whole) <= some.length) whole += 8 + in.getInt(whole);
      if (whole > 0) return whole == some.length ? some : java.util.Arrays.copyOf(some, whole);
      file.seek(from);
      byte[] one = new byte[8 + file.readInt()];   // a single record that is longer than that
      file.seek(from);
      file.readFully(one);
      return one;
    });
  }

  /** How much of the file is on disk. */
  synchronized long syncedBytes() { return syncedBytes; }

  /** Part of the file as it is, up to what is on disk; null if the file has been replaced since the copying began. */
  synchronized byte[] part(long generation, long from, int most) {
    if (ch == null || generation != this.generation) return null;
    return reading(file -> {
      byte[] b = new byte[(int) Math.max(0, Math.min(most, syncedBytes - from))];
      file.seek(from);
      file.readFully(b);
      return b;
    });
  }

  /** Whether a file is made of whole, undamaged records and nothing else. */
  static boolean sound(Path file) throws IOException {
    try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
      for (long left = Files.size(file); left > 0; ) {
        if (left < 8) return false;
        int len = in.readInt(), crc = in.readInt();
        if (len <= 0 || len > MAX_RECORD || len > left - 8) return false;
        if (crcOf(in.readNBytes(len)) != crc) return false;
        left -= 8 + len;
      }
      return true;
    }
  }

  /**
   * Puts another journal in the place of this one and reads it.
   *
   * @param keepAs what to call the old file from now on, or null to let it go
   * @param begin  called once the new file has the name and before the first of its records is handed over
   */
  synchronized void replace(Path with, Path keepAs, Runnable begin, Consumer<byte[]> each) throws IOException {
    try (FileChannel f = FileChannel.open(with, WRITE)) { f.force(true); }
    raf.close();
    try {
      if (keepAs != null) Files.move(path, keepAs);
      Files.move(with, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      syncFolder();
      generation++;
      tornAt = -1;
    } finally {
      openFile();
      raf.seek(raf.length());
    }
    begin.run();
    replay(each);
  }

  synchronized long size() {
    try { return ch == null ? 0 : raf.length(); } catch (IOException e) { return 0; }
  }

  @Override public synchronized void close() {
    if (ch == null) return;
    try { if (dirty) raf.getFD().sync(); raf.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
    ch = null;
    notifyAll();
  }
}
