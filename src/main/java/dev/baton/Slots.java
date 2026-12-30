package dev.baton;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Limits how many steps run at the same moment: overall, and for each workflow.
 *
 * A limit can be changed while steps are running. Raising it lets waiting steps in
 * at once. Lowering it interrupts nothing: the steps already running finish, and no
 * new one is let in until the number running has dropped below the new limit.
 */
final class Slots {
  /** A workflow with no limit of its own still has a gate; it is just never full. */
  static final int UNLIMITED = 1 << 28;

  private static final class Gate extends Semaphore {
    private static final long serialVersionUID = 1L;
    final AtomicInteger running = new AtomicInteger(), queued = new AtomicInteger();
    private int max;

    Gate(int max) { super(max); this.max = max; }

    synchronized void resize(int to) {
      if (to > max) release(to - max);
      else if (to < max) reducePermits(max - to);   // may leave fewer than none: the steps over the limit are still running
      max = to;
    }

    synchronized int max() { return max; }
  }

  private final Gate all;
  private final ConcurrentHashMap<String, Gate> lanes = new ConcurrentHashMap<>();

  private final Object door = new Object();
  private volatile boolean held;

  Slots(int max) { all = new Gate(max); }

  /** While held, nobody is let in, not even those already waiting for a place. Those who are in stay until they leave. */
  void hold(boolean on) {
    synchronized (door) { held = on; door.notifyAll(); }
  }

  private Gate lane(String workflow) { return lanes.computeIfAbsent(workflow, k -> new Gate(UNLIMITED)); }

  /** Waits for a place under the workflow's limit and then under the overall one, and for as long as nobody is let in. */
  void enter(String workflow) throws InterruptedException {
    Gate lane = lane(workflow);
    all.queued.incrementAndGet();
    lane.queued.incrementAndGet();
    try {
      while (true) {
        synchronized (door) { while (held) door.wait(); }
        lane.acquire();
        try { all.acquire(); } catch (InterruptedException e) { lane.release(); throw e; }
        if (!held) break;
        // Held while this one was waiting for its place, which it gives back.
        all.release();
        lane.release();
      }
    } finally {
      all.queued.decrementAndGet();
      lane.queued.decrementAndGet();
    }
    all.running.incrementAndGet();
    lane.running.incrementAndGet();
  }

  void leave(String workflow) {
    Gate lane = lane(workflow);
    lane.running.decrementAndGet();
    all.running.decrementAndGet();
    all.release();
    lane.release();
  }

  void limit(int max) { all.resize(max); }

  /** @param max the most steps of this workflow that may run at once, or {@link #UNLIMITED} */
  void limit(String workflow, int max) { lane(workflow).resize(max); }

  int max() { return all.max(); }
  int running() { return all.running.get(); }
  int queued() { return all.queued.get(); }
  int running(String workflow) { Gate g = lanes.get(workflow); return g == null ? 0 : g.running.get(); }
  int queued(String workflow) { Gate g = lanes.get(workflow); return g == null ? 0 : g.queued.get(); }
}
