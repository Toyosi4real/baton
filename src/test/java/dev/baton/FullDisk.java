package dev.baton;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;

/**
 * Stands in for a journal file on a disk that fills up: while {@link #full} is set, a write puts down half of
 * what it was given and then fails, as a real one does.
 */
final class FullDisk extends RandomAccessFile {
  volatile boolean full;
  volatile boolean stuck;   // refuses to be cut shorter as well, so half a record stays where it is
  volatile int fullAfter;   // fills up by itself once this many more records are written; 0 for never

  private FullDisk(Path file) throws IOException { super(file.toFile(), "rw"); }

  /** Puts one in place of the journal's own file. The caller closes what this returns, the file it replaced, at the end. */
  static FullDisk under(Journal journal, Path file, RandomAccessFile[] replaced) throws IOException {
    FullDisk disk = new FullDisk(file);
    disk.seek(disk.length());
    synchronized (journal) {
      replaced[0] = journal.raf;
      journal.raf = disk;
    }
    return disk;
  }

  @Override public void setLength(long length) throws IOException {
    if (stuck) throw new IOException("Input/output error");
    super.setLength(length);
  }

  @Override public void write(byte[] b) throws IOException {
    if (!full) {
      super.write(b);
      if (fullAfter > 0 && --fullAfter == 0) full = true;
      return;
    }
    super.write(b, 0, b.length / 2);
    throw new IOException("No space left on device");
  }
}
