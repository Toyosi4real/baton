package dev.baton;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class Main {
  private Main() {}

  static final String VERSION = "0.1.0";

  private static final String HELP = """
      baton %s - durable workflow engine

      Usage:
        baton serve [options]        start the engine, API and console
        baton validate [--allow-http <where>] <file.json>...
                                     check workflow definitions; - reads one
                                     from a pipe
        baton bench [--runs <n>]     measure runs per second on this machine
        baton --version

      serve options:
        --port <n>       port to listen on (default 7800)
        --host <addr>    address to bind (default 127.0.0.1)
        --data <dir>     where the journal is kept (default ./baton-data)
        --memory         keep everything in memory, write nothing
        --key <secret>   require 'Authorization: Bearer <secret>' on the API;
                         access keys made on the Admin page work as well
                         (or set BATON_KEY, which other users of this machine
                         cannot read from the list of processes)
        --workers <n>    steps that may run at the same moment (default 64)
        --retain <n>     finished runs to keep (default 2000)
        --drain <s>      when stopped, how long to let the steps that are
                         running finish, in seconds (default 5)
        --allow-http <where>
                         let http steps call this internal address as well:
                         a host name, *.name, an address, one of these with
                         :port, or a range such as 10.0.0.0/8; several are
                         separated by commas. Without it they can call public
                         addresses only
        --follow <url>   be the standby of the server at this address: copy its
                         journal, and do no work until promoted
        --follow-key <secret>
                         a key of that server with the role admin
                         (or set BATON_FOLLOW_KEY)
        --demo           add sample workflows and a stream of sample runs
      """.formatted(VERSION);

  private static final class Usage extends RuntimeException {
    private static final long serialVersionUID = 1L;
    Usage(String m) { super(m); }
  }

  public static void main(String[] args) {
    try {
      System.exit(run(args));
    } catch (Usage e) {
      System.err.println("baton: " + e.getMessage());
      System.exit(2);
    }
  }

  static int run(String[] args) {
    if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h") || args[0].equals("help")) { System.out.print(HELP); return 0; }
    // "baton serve --help" is asking the same question, not naming an option or a file.
    if (args.length > 1 && (args[1].equals("--help") || args[1].equals("-h"))) { System.out.print(HELP); return 0; }
    switch (args[0]) {
      case "--version", "version" -> { System.out.println("baton " + VERSION); return 0; }
      case "validate" -> { return validate(args); }
      case "serve" -> { return serve(args); }
      case "bench" -> { return bench(args); }
      default -> throw new Usage("unknown command '" + args[0] + "' (see baton --help)");
    }
  }

  private static int validate(String[] args) {
    Reach reach = new Reach();
    List<String> files = new ArrayList<>();
    args = apart(args);
    for (int i = 1; i < args.length; i++) {
      if (args[i].equals("--allow-http")) {
        if (i + 1 >= args.length) throw new Usage("--allow-http needs a value");
        allow(reach, args[++i]);
      } else if (args[i].startsWith("--")) throw new Usage("unknown option '" + args[i] + "' (see baton --help)");
      else files.add(args[i]);
    }
    if (files.isEmpty()) throw new Usage("usage: baton validate [--allow-http <where>] <file.json>...");
    int exit = 0;
    for (String f : files) exit = Math.max(exit, validate(f, files.size() > 1, reach));
    return exit;
  }

  /** Opens what --allow-http lists. */
  private static void allow(Reach reach, String list) {
    for (String where : list.split(",", -1)) {
      try { reach.allow(where); } catch (IllegalArgumentException e) { throw new Usage("--allow-http: " + e.getMessage()); }
    }
  }

  /** Checks one file, or what is piped in for "-". */
  private static int validate(String name, boolean oneOfSeveral, Reach reach) {
    String shown = name.equals("-") ? "the input" : name;
    try (Engine engine = new Engine(null, 1, 1, null, reach)) {
      String text;
      if (name.equals("-")) {
        text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(System.in.readAllBytes())).toString();
      } else {
        Path file = Path.of(name);
        if (Files.isDirectory(file)) { System.err.println("baton: " + name + " is a folder, not a file"); return 1; }
        text = Files.readString(file, StandardCharsets.UTF_8);
      }
      if (text.isBlank()) { System.err.println("baton: " + shown + " is empty"); return 1; }
      var w = engine.validate(Json.parse(text));
      System.out.println((oneOfSeveral ? shown + ": " : "") + "ok: '" + w.get("name").asText() + "' with " + w.get("steps").size() + (w.get("steps").size() == 1 ? " step" : " steps"));
      return 0;
    } catch (IllegalArgumentException e) {
      System.err.println("baton: " + shown + " is not a valid workflow: " + e.getMessage());
      return 1;
    } catch (NoSuchFileException e) {
      System.err.println("baton: there is no file " + name);
      return 1;
    } catch (CharacterCodingException e) {
      System.err.println("baton: " + shown + " is not UTF-8 text");
      return 1;
    } catch (IOException e) {
      System.err.println("baton: cannot read " + shown);
      return 1;
    }
  }

  /** Starts many runs of a three-step workflow and times them, in memory and then with the journal on disk. */
  private static int bench(String[] args) {
    int runs = 20_000;
    args = apart(args);
    for (int i = 1; i < args.length; i++) {
      if (args[i].equals("--runs")) {
        if (i + 1 >= args.length) throw new Usage("--runs needs a value");
        runs = number("--runs", args[++i], 100, 5_000_000);
      } else throw new Usage("unknown option '" + args[i] + "' (see baton --help)");
    }
    String def = "{\"name\":\"bench\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",\"params\":{\"output\":{\"n\":\"{{input.n}}\"}}},"
        + "{\"id\":\"b\",\"type\":\"transform\",\"needs\":[\"a\"],\"params\":{\"output\":\"{{steps.a.output.n}}\"}},"
        + "{\"id\":\"c\",\"type\":\"transform\",\"needs\":[\"b\"],\"params\":{\"output\":\"{{steps.b.output}}\"}}]}";
    System.out.println(runs + " runs of a three-step workflow, 8 events each");
    try {
      Path dir = Files.createTempDirectory("baton-bench");
      for (boolean disk : new boolean[] {false, true}) {
        try (Engine engine = new Engine(disk ? dir : null, 64, runs + 1, null)) {
          engine.saveWorkflow(Json.parse(def));
          long t0 = System.nanoTime();
          int n = runs;
          Thread[] starters = new Thread[8];
          for (int s = 0; s < starters.length; s++) {
            int from = s;
            starters[s] = Thread.ofVirtual().start(() -> {
              for (int i = from; i < n; i += starters.length) engine.startUnsynced("bench", Json.obj().put("n", i), null);
            });
          }
          for (Thread th : starters) th.join();
          while (engine.stats().get("totals").get("completed").asInt() < runs) Thread.sleep(5);
          engine.sync();
          double secs = (System.nanoTime() - t0) / 1e9;
          System.out.printf("  %-22s %,8.0f runs/s  %,9.0f events/s%n", disk ? "journal on disk" : "in memory", runs / secs, runs * 8 / secs);
          if (disk) System.out.printf("  journal size           %,d bytes (%d per run)%n", Files.size(dir.resolve("journal.log")), Files.size(dir.resolve("journal.log")) / runs);
        }
      }
      Files.deleteIfExists(dir.resolve("journal.log"));
      Files.deleteIfExists(dir);
      return 0;
    } catch (IOException | InterruptedException e) {
      System.err.println("baton: bench failed: " + e.getMessage());
      return 1;
    }
  }

  private static final List<String> VALUED = List.of("--port", "--host", "--data", "--key", "--workers", "--retain", "--drain", "--runs", "--allow-http", "--follow", "--follow-key");

  /** "--port=8080" as the two arguments it stands for. */
  private static String[] apart(String[] args) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      int eq = a.startsWith("--") ? a.indexOf('=') : -1;
      if (eq < 0) {
        out.add(a);
        // "--key --demo" would start a server whose key is "--demo", and "--data --memory" make a folder of that name.
        if (VALUED.contains(a) && i + 1 < args.length) {
          if (args[i + 1].startsWith("--")) throw new Usage(a + " needs a value, and '" + args[i + 1] + "' comes after it; if that is the value, write " + a + "=" + args[i + 1]);
          out.add(args[++i]);
        }
        continue;
      }
      String name = a.substring(0, eq);
      if (name.equals("--memory") || name.equals("--demo")) throw new Usage(name + " takes no value");
      out.add(name);
      out.add(a.substring(eq + 1));
    }
    return out.toArray(new String[0]);
  }

  private static int number(String flag, String value, int min, int max) {
    try {
      int n = Integer.parseInt(value);
      if (n >= min && n <= max) return n;
    } catch (NumberFormatException ignored) { /* reported below */ }
    throw new Usage(flag + " must be a whole number from " + min + " to " + max + ", got '" + value + "'");
  }

  private static String whyNot(SocketException e, String host) {
    if (new InetSocketAddress(host, 0).isUnresolved()) return "there is no address called '" + host + "'";
    String m = String.valueOf(e.getMessage()), low = m.toLowerCase(Locale.ROOT);
    if (low.contains("in use")) return "something else is using that port";
    if (low.contains("assign")) return "that is not an address of this machine";
    if (low.contains("permission") || low.contains("denied")) return "this user may not listen on that port; use one from 1024 up";
    return m;
  }

  /** The server's address as a URL. An IPv6 one goes in brackets, or its last part would read as the port. */
  static String address(String host, int port) { return "http://" + (host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port; }

  /**
   * What to warn about when the server can be reached from other machines and asks for no key, or null when
   * there is nothing to say: it is then open to anyone on the network, Admin page and http steps included.
   */
  static String exposure(String host, boolean keyNeeded) {
    if (keyNeeded) return null;
    try {
      if (java.net.InetAddress.getByName(host).isLoopbackAddress()) return null;
    } catch (java.net.UnknownHostException e) {
      return null;   // the server could not have started on it either
    }
    return "listening on " + host + " with no key, so anyone who can reach this machine can start runs, save workflows that make "
        + "calls from it, and use the Admin page; start with --key <secret>, or create an access key on the Admin page now";
  }

  /** The address given with --follow. */
  static URI toFollow(String url) {
    String why = null;
    URI u = null;
    try { u = new URI(url.strip().replaceFirst("/+$", "")); } catch (java.net.URISyntaxException e) { why = "is not an address"; }
    if (u != null) {
      if (u.getScheme() == null || !u.getScheme().matches("(?i)https?") || u.getHost() == null) why = "must be an address such as http://10.0.0.5:7800";
      else if (u.getRawUserInfo() != null) why = "must not have a password in it, since it is shown and written down; give the key with --follow-key";
      else if (u.getRawQuery() != null || u.getRawFragment() != null) why = "must be only the server's address";
    }
    if (why != null) throw new Usage("--follow " + why + ", got '" + (why.startsWith("must not") ? "..." : url) + "'");
    return u;
  }

  /** The start-up key: the one given with --key, or else the BATON_KEY environment variable, or null for neither. */
  static String startUpKey(String option, String variable) {
    if (option != null || variable == null) return option;
    // Set and empty is a secret that failed to arrive; starting without a key would leave the server open.
    if (variable.isBlank()) throw new Usage("BATON_KEY is set but empty; give it a value, or unset it to start without a key");
    return variable;
  }

  private static int serve(String[] args) {
    int port = 7800, workers = 64, retain = 2000, drain = 5;
    String host = "127.0.0.1", key = null, followKey = null;
    URI follow = null;
    Path data = Path.of("baton-data");
    boolean memory = false, demo = false;
    Reach reach = new Reach();
    args = apart(args);
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--memory" -> memory = true;
        case "--demo" -> demo = true;
        case "--port", "--host", "--data", "--key", "--workers", "--retain", "--drain", "--allow-http", "--follow", "--follow-key" -> {
          if (i + 1 >= args.length) throw new Usage(a + " needs a value");
          String v = args[++i];
          switch (a) {
            case "--port" -> port = number(a, v, 0, 65535);
            case "--workers" -> workers = number(a, v, 1, 10_000);
            case "--retain" -> retain = number(a, v, 1, 1_000_000);
            case "--drain" -> drain = number(a, v, 0, 3600);
            case "--host" -> host = v;
            case "--allow-http" -> allow(reach, v);
            case "--data" -> data = Path.of(v);
            case "--follow" -> follow = toFollow(v);
            case "--follow-key" -> { if (v.isBlank()) throw new Usage("--follow-key must not be empty"); followKey = v; }
            default -> { if (v.isBlank()) throw new Usage("--key must not be empty"); key = v; }
          }
        }
        default -> throw new Usage("unknown option '" + a + "' (see baton --help)");
      }
    }

    if (follow == null && followKey != null) throw new Usage("--follow-key goes with --follow, which says which server to follow");
    if (follow != null && memory) throw new Usage("--follow keeps a copy of the other server's journal on disk, so it does not go with --memory");
    if (follow != null && demo) throw new Usage("--demo does not go with --follow: a standby has the workflows and runs of the server it follows");
    if (follow != null && followKey == null) {
      followKey = System.getenv("BATON_FOLLOW_KEY");
      if (followKey != null && followKey.isBlank()) throw new Usage("BATON_FOLLOW_KEY is set but empty; give it a value, or unset it if the server to follow asks for no key");
    }
    boolean fromVariable = key == null;
    key = startUpKey(key, System.getenv("BATON_KEY"));

    if (!memory && Files.exists(data) && !Files.isDirectory(data)) {
      System.err.println("baton: --data must be a folder, and " + data.toAbsolutePath() + " is a file");
      return 1;
    }
    List<String> listed = reach.allowed();
    // The uptime-probe sample calls this server, and a run of it may be carried on as soon as the engine opens.
    if (demo && port != 0) reach.allow("127.0.0.1:" + port);
    Engine engine;
    try {
      engine = new Engine(memory ? null : data, workers, retain, null, name -> System.getenv(Template.ENV + name), reach, follow == null ? null : new Engine.Following(follow, followKey));
    } catch (IOException | RuntimeException e) {
      System.err.println("baton: cannot open " + data.toAbsolutePath() + ": " + e.getMessage());
      return 1;
    }
    Api api = null;
    try {
      api = new Api(engine, host, port, key, demo, VERSION);
      // After the port is known: one sample calls this server, and its example has to name the port it is really on.
      if (demo && port == 0) reach.allow("127.0.0.1:" + api.port());
      if (demo && engine.standingNow() == Engine.Standing.PRIMARY) Demo.install(engine, api.port());
    } catch (SocketException e) {
      engine.close();
      System.err.println("baton: cannot listen on " + host + ":" + port + ": " + whyNot(e, host));
      return 1;
    } catch (IOException | RuntimeException e) {
      if (api != null) api.close();
      engine.close();
      System.err.println("baton: cannot start: " + e.getMessage());
      return 1;
    }
    System.out.println("loaded " + engine.openingReport());
    System.out.println("baton " + VERSION + " listening on " + address(host, api.port()) + "  ("
        + (memory ? "in memory" : "data in " + data.toAbsolutePath()) + ")");
    if (key != null) System.out.println("the API requires the key given " + (fromVariable ? "in BATON_KEY" : "with --key") + (engine.hasKeys() ? ", or an access key" : ""));
    else if (engine.hasKeys()) System.out.println("the API requires an access key; start with --key <secret> if every one has been lost");
    if (engine.standingNow() == Engine.Standing.STANDBY) System.out.println("this is the standby of " + follow + ": it copies that server's journal and does no work until it is promoted");
    else if (engine.standingNow() != Engine.Standing.PRIMARY) System.out.println("not working: " + engine.trouble());
    else if (engine.keptPrimary()) System.out.println("this server was promoted in place of " + follow + ", so it does not follow it: it is the primary");
    if (!listed.isEmpty()) System.out.println("http steps may also call " + String.join(", ", listed));
    String exposed = exposure(host, key != null || engine.hasKeys());
    if (exposed != null) System.err.println("baton: warning: " + exposed);
    Api serving = api;
    Thread demoThread = demo && engine.standingNow() == Engine.Standing.PRIMARY ? Demo.start(engine, api.port()) : null;

    int patience = drain;
    Thread main = Thread.currentThread();
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      if (demoThread != null) demoThread.interrupt();
      serving.leave();
      try {
        int n = engine.working();
        if (n > 0 && patience > 0) System.out.println("letting " + n + (n == 1 ? " running step" : " running steps") + " finish, for up to " + patience + " s");
        if (!engine.drain(patience * 1000L)) System.out.println("stopping " + engine.working() + " unfinished; what was cut off runs again at the next start");
        if (!engine.awaitStandby(2000)) System.out.println("the standby does not have everything yet; what it lacks is in this server's journal only");
      } catch (InterruptedException e) {
        // no longer waiting
      }
      serving.close();
      engine.close();
      System.out.println("stopped cleanly");
      main.interrupt();
    }));
    try {
      Thread.sleep(Long.MAX_VALUE);
    } catch (InterruptedException e) {
      // shutting down
    }
    return 0;
  }
}
