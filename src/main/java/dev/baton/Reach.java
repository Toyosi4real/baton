package dev.baton;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where http steps may call. Any public address is open to them. Addresses inside a private network, on this
 * machine or on its own link are closed, except for what whoever runs the server has listed.
 *
 * What counts is the address a name leads to, not the name: a public name may point at 127.0.0.1.
 */
public final class Reach {
  /** A call to somewhere http steps may not go. Trying again does not help. */
  public static final class Refused extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    Refused(String m) { super(m); }
  }

  /** Finds the addresses of a name. */
  interface Lookup { InetAddress[] of(String name) throws UnknownHostException; }

  private record Range(byte[] net, int bits, String kind) {
    static Range of(String cidr, String kind) {
      int slash = cidr.indexOf('/');
      return new Range(literal(cidr.substring(0, slash)).getAddress(), Integer.parseInt(cidr.substring(slash + 1)), kind);
    }

    boolean holds(byte[] a) {
      if (a.length != net.length) return false;
      for (int i = 0; i < bits; i++) if (((a[i >> 3] ^ net[i >> 3]) >> (7 - (i & 7)) & 1) != 0) return false;
      return true;
    }
  }

  // Above the ranges, which are read with it.
  private static final Pattern IPV4 = Pattern.compile("(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?!$)|$)){4}");

  private static final List<Range> CLOSED = List.of(
      Range.of("127.0.0.0/8", "on this machine"), Range.of("0.0.0.0/8", "on this machine"),
      Range.of("10.0.0.0/8", "in a private network"), Range.of("172.16.0.0/12", "in a private network"), Range.of("192.168.0.0/16", "in a private network"),
      Range.of("100.64.0.0/10", "in a private network"), Range.of("192.0.0.0/24", "in a private network"), Range.of("198.18.0.0/15", "in a private network"),
      Range.of("169.254.0.0/16", "link-local"), Range.of("224.0.0.0/4", "a multicast address"), Range.of("240.0.0.0/4", "a reserved address"),
      Range.of("::1/128", "on this machine"), Range.of("::/128", "on this machine"),
      Range.of("fc00::/7", "in a private network"), Range.of("fec0::/10", "in a private network"), Range.of("64:ff9b:1::/48", "in a private network"),
      Range.of("fe80::/10", "link-local"), Range.of("ff00::/8", "a multicast address"));

  /** IPv6 addresses that stand for an IPv4 one, and where in them it is: what matters is where the call ends up. */
  private static final Range COMPATIBLE = Range.of("::/96", ""), NAT64 = Range.of("64:ff9b::/96", ""), SIX_TO_FOUR = Range.of("2002::/16", "");

  /** One thing on the list: a name, "*.name" for every name under it, or a range of addresses; port 0 is any port. */
  private record Entry(String text, String name, Range range, int port) {}

  private static final Pattern WITH_PORT = Pattern.compile("(\\[[^\\]]*\\]|[^:\\[\\]]*)(?::(\\d{1,5}))?");
  private static final Pattern NAME = Pattern.compile("(?:\\*\\.)?[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*");
  private static final long LOOKUP_MS = 10_000, LOOKUP_WHEN_SAVING_MS = 3_000;

  private final List<Entry> allowed = new CopyOnWriteArrayList<>();
  private final Lookup lookup;

  /** Public addresses only. */
  public Reach() { this(InetAddress::getAllByName); }

  Reach(Lookup lookup) { this.lookup = lookup; }

  /** Public addresses, and the internal ones listed here; see {@link #allow}. */
  public static Reach allowing(String... entries) {
    Reach r = new Reach();
    for (String e : entries) r.allow(e);
    return r;
  }

  /**
   * Opens one more place.
   *
   * @param entry a host name ("orders.internal"), every name under one ("*.internal"), an address ("10.0.0.5", "[::1]"),
   *              any of these with a port ("10.0.0.5:8080"), or a range of addresses ("10.0.0.0/8")
   */
  public Reach allow(String entry) {
    String e = entry.strip().toLowerCase(Locale.ROOT);
    String bad = "'" + entry + "' is not a place http steps can be allowed to call: it must be a host name, *.name, an address, one of these with :port, or a range such as 10.0.0.0/8";
    int slash = e.indexOf('/');
    if (slash >= 0) {
      InetAddress net = literal(e.substring(0, slash));
      String bits = e.substring(slash + 1);
      if (net == null || !bits.matches("\\d{1,3}") || Integer.parseInt(bits) > net.getAddress().length * 8) throw new IllegalArgumentException(bad);
      allowed.add(new Entry(e, null, new Range(net.getAddress(), Integer.parseInt(bits), ""), 0));
      return this;
    }
    String host = e;
    int port = 0;
    if (literal(e) == null) {   // an IPv6 address without brackets is all colons, none of them before a port
      Matcher m = WITH_PORT.matcher(e);
      if (!m.matches()) throw new IllegalArgumentException(bad);
      host = m.group(1);
      if (m.group(2) != null) {
        port = Integer.parseInt(m.group(2));
        if (port < 1 || port > 65535) throw new IllegalArgumentException(bad);
      }
    }
    InetAddress at = literal(host);
    if (at != null) allowed.add(new Entry(e, null, new Range(at.getAddress(), at.getAddress().length * 8, ""), port));
    // "300.1.1.1" and "10.0.0" look like names to the pattern, and no name ends in a number.
    else if (NAME.matcher(host).matches() && !host.matches("(?:.*\\.)?\\d+")) allowed.add(new Entry(e, host, null, port));
    else throw new IllegalArgumentException(bad);
    return this;
  }

  /** What has been opened, as it was written. */
  List<String> allowed() { return allowed.stream().map(Entry::text).toList(); }

  /**
   * Checks a call that is about to be made, and returns the address it may be made to. Every address of the name
   * has to be open, or which one is called would be down to chance.
   */
  InetAddress check(String host, int port) throws UnknownHostException, InterruptedException {
    InetAddress[] found = find(host, LOOKUP_MS);
    for (InetAddress a : found) judge(host, a, port);
    return found[0];
  }

  /**
   * Checks a host when a workflow is saved. A name that leads nowhere at the moment is let through, since the
   * service may not exist yet or be known only where the workflow will run: the call itself is checked again.
   *
   * @param port the port, or 0 if it is only known when the step runs
   */
  void checkSaved(String host, int port) {
    InetAddress[] found;
    try { found = find(host, LOOKUP_WHEN_SAVING_MS); } catch (UnknownHostException e) { return; } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    for (InetAddress a : found) judge(host, a, port);
  }

  private InetAddress[] find(String host, long waitMs) throws UnknownHostException, InterruptedException {
    InetAddress at = literal(host);
    if (at != null) return new InetAddress[] {at};
    // The system's own lookup cannot be given a time limit or interrupted, so it is left to finish by itself.
    CompletableFuture<InetAddress[]> answer = new CompletableFuture<>();
    Thread.ofVirtual().start(() -> {
      try { answer.complete(lookup.of(host)); } catch (Throwable t) { answer.completeExceptionally(t); }
    });
    try {
      InetAddress[] found = answer.get(waitMs, TimeUnit.MILLISECONDS);
      if (found.length == 0) throw new UnknownHostException(host);
      return found;
    } catch (ExecutionException | TimeoutException e) {
      throw new UnknownHostException(host);
    }
  }

  private void judge(String host, InetAddress a, int port) {
    String kind = closed(a.getAddress());
    if (kind == null) return;
    String name = host.toLowerCase(Locale.ROOT);
    if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
    for (Entry e : allowed) {
      if (e.port() != 0 && port != 0 && e.port() != port) continue;
      if (e.range() != null ? e.range().holds(a.getAddress()) : e.name().startsWith("*.") ? name.endsWith(e.name().substring(1)) : name.equals(e.name())) return;
    }
    // The address behind a name is left out: whoever saves workflows need not learn how the network is laid out.
    throw new Refused("an http step may not call '" + host + "', which is " + (literal(host) == null ? "a name for an address " + (kind.startsWith("a ") ? "that is " : "") : "") + kind
        + "; to allow it, start the server with --allow-http " + host);
  }

  /** What kind of closed address this is, or null for one that is open. */
  private static String closed(byte[] a) {
    for (Range r : CLOSED) if (r.holds(a)) return r.kind();
    int inner = COMPATIBLE.holds(a) || NAT64.holds(a) ? 12 : SIX_TO_FOUR.holds(a) ? 2 : -1;
    return inner < 0 ? null : closed(java.util.Arrays.copyOfRange(a, inner, inner + 4));
  }

  /** The address written here, with or without the brackets of a URL, or null if it is a name. Nothing is looked up. */
  static InetAddress literal(String host) {
    String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    boolean v6 = h.contains(":");
    if (!v6 && !IPV4.matcher(h).matches()) return null;
    // In brackets, what is not an address after all is an error; without them it would be looked up as a name.
    try { return InetAddress.getByName(v6 ? "[" + h + "]" : h); } catch (UnknownHostException e) { return null; }
  }
}
