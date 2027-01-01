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
      good += 8 + len;
    }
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
  private void syncFolder() {
    try (FileChannel folder = FileChannel.open(path.toAbsolutePath().getParent(), READ)) { folder.force(true); }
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
      raf.write(frame(payload).array());
      dirty = true;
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
    try { raf.getFD().sync(); dirty = false; return true; } catch (IOException e) { throw new UncheckedIOException(e); }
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
        dirty = false;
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

  synchronized long size() {
    try { return ch == null ? 0 : raf.length(); } catch (IOException e) { return 0; }
  }

  @Override public synchronized void close() {
    if (ch == null) return;
    try { if (dirty) raf.getFD().sync(); raf.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
    ch = null;
  }
}
