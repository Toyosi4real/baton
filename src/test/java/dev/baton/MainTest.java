package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {
  private static String refused(String... args) {
    return assertThrows(RuntimeException.class, () -> Main.run(args)).getMessage();
  }

  @Test void anUnknownCommandOrOptionIsNamed() {
    assertTrue(refused("launch").contains("unknown command 'launch'"));
    assertTrue(refused("serve", "--prot", "80").contains("unknown option '--prot'"));
    assertTrue(refused("bench", "--fast").contains("unknown option '--fast'"));
    assertEquals(0, Main.run(new String[] {"--version"}));
  }

  /** Runs a command and returns what it printed, on the stream given, after checking how it ended. */
  private static String printed(boolean toErr, int expectedExit, String... args) {
    PrintStream before = toErr ? System.err : System.out;
    ByteArrayOutputStream shown = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(shown, true, StandardCharsets.UTF_8);
    if (toErr) System.setErr(capture); else System.setOut(capture);
    try {
      assertEquals(expectedExit, Main.run(args));
    } finally {
      if (toErr) System.setErr(before); else System.setOut(before);
    }
    return shown.toString(StandardCharsets.UTF_8).strip();
  }

  @Test void listeningBeyondThisMachineWithNoKeyIsWarnedAbout() {
    for (String host : new String[] {"127.0.0.1", "localhost", "::1", "127.8.9.1"}) assertEquals(null, Main.exposure(host, false), host);
    for (String host : new String[] {"0.0.0.0", "::", "192.168.1.20", "10.0.0.5"}) {
      String warning = Main.exposure(host, false);
      assertTrue(warning != null && warning.contains("listening on " + host + " with no key") && warning.contains("--key <secret>"), host + ": " + warning);
      assertEquals(null, Main.exposure(host, true), "a key is asked for, so there is nothing to warn about");
    }
  }

  @Test void theStartUpKeyCanComeFromTheEnvironment() {
    assertEquals("from-env", Main.startUpKey(null, "from-env"));
    assertEquals("from-option", Main.startUpKey("from-option", "from-env"));
    assertEquals(null, Main.startUpKey(null, null));
    // A secret that did not arrive must not start the server open.
    assertTrue(assertThrows(RuntimeException.class, () -> Main.startUpKey(null, "")).getMessage().startsWith("BATON_KEY is set but empty"));
  }

  @Test void helpCanBeAskedForAfterACommand() {
    assertTrue(printed(false, 0, "serve", "--help").contains("serve options:"));
    assertTrue(printed(false, 0, "validate", "-h").contains("serve options:"));
  }

  @Test void serveRefusesADataPathThatIsAFile(@TempDir Path dir) throws Exception {
    Path file = Files.writeString(dir.resolve("notes.txt"), "not a journal");
    String said = printed(true, 1, "serve", "--port", "0", "--data", file.toString());
    assertTrue(said.startsWith("baton: --data must be a folder") && said.endsWith("notes.txt is a file"), said);
    assertEquals("not a journal", Files.readString(file));
  }

  @Test void validateSaysWhatIsWrongWithTheFile(@TempDir Path dir) throws Exception {
    Path good = Files.writeString(dir.resolve("good.json"), "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}");
    assertEquals("ok: 'w' with 1 step", printed(false, 0, "validate", good.toString()));
    Path refused = Files.writeString(dir.resolve("refused.json"), "{\"name\":\"w\",\"steps\":[]}");
    assertTrue(printed(true, 1, "validate", refused.toString()).endsWith("is not a valid workflow: 'steps' must be a list with at least one step"));
    assertTrue(printed(true, 1, "validate", dir.resolve("missing.json").toString()).startsWith("baton: there is no file "));
    assertTrue(printed(true, 1, "validate", dir.toString()).endsWith("is a folder, not a file"));
    assertTrue(printed(true, 1, "validate", Files.writeString(dir.resolve("empty.json"), " \n").toString()).endsWith("empty.json is empty"));
    assertTrue(printed(true, 1, "validate", Files.write(dir.resolve("latin1.json"), new byte[] {'{', '"', (byte) 0xe9, '"', '}'}).toString()).endsWith("is not UTF-8 text"));
  }

  @Test void anOptionWithoutItsValueOrWithABadOneSaysSo() {
    assertEquals("--port needs a value", refused("serve", "--port"));
    assertEquals("--runs needs a value", refused("bench", "--runs"));
    assertTrue(refused("bench", "--runs", "many").contains("--runs must be a whole number from 100 to 5000000"));
    assertTrue(refused("serve", "--port", "70000").contains("--port must be a whole number from 0 to 65535"));
    assertTrue(refused("serve", "--drain", "-1").contains("--drain must be a whole number from 0 to 3600"));
    assertEquals("--key must not be empty", refused("serve", "--key", " "));
  }

  @Test void aStandbyIsToldWhomToFollow(@TempDir Path dir) {
    assertEquals("http://10.0.0.5:7800", Main.toFollow("http://10.0.0.5:7800/").toString());
    assertEquals("https://baton.example/one", Main.toFollow("https://baton.example/one").toString());
    assertTrue(refused("serve", "--follow", "10.0.0.5:7800").contains("--follow"));
    assertTrue(refused("serve", "--follow", "ftp://10.0.0.5").contains("must be an address such as http://10.0.0.5:7800"));
    String secret = refused("serve", "--follow", "http://ada:s3cret@10.0.0.5");
    assertTrue(secret.contains("--follow-key") && !secret.contains("s3cret"), secret);
    assertTrue(refused("serve", "--follow-key", "k").contains("goes with --follow"));
    assertTrue(refused("serve", "--follow", "http://10.0.0.5", "--memory").contains("does not go with --memory"));
    assertTrue(refused("serve", "--follow", "http://10.0.0.5", "--demo").contains("--demo does not go with --follow"));
  }

  @Test void whatHttpStepsMayCallIsReadFromTheCommandLine(@TempDir Path dir) throws Exception {
    String file = Files.writeString(dir.resolve("w.json"), "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"http://10.0.0.5:8080/\"}}]}").toString();
    assertTrue(printed(true, 1, "validate", file).endsWith("is not a valid workflow: step 'a': an http step may not call '10.0.0.5', which is in a private network; to allow it, start the server with --allow-http 10.0.0.5"));
    assertEquals("ok: 'w' with 1 step", printed(false, 0, "validate", "--allow-http", "orders.internal, 10.0.0.0/8", file));
    assertEquals("ok: 'w' with 1 step", printed(false, 0, "validate", file, "--allow-http=10.0.0.5:8080"));
    assertEquals("--allow-http needs a value", refused("validate", file, "--allow-http"));
    assertTrue(refused("serve", "--allow-http", "http://10.0.0.5/").startsWith("--allow-http: 'http://10.0.0.5/' is not a place http steps can be allowed to call"));
    assertTrue(refused("serve", "--allow-http", "a.example,").startsWith("--allow-http: '' is not a place"));
  }

  @Test void aFileWithAByteOrderMarkIsReadLikeAnyOther(@TempDir Path dir) throws Exception {
    Path file = Files.writeString(dir.resolve("bom.json"), "\uFEFF{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}");
    assertEquals("ok: 'w' with 1 step", printed(false, 0, "validate", file.toString()));
  }

  @Test void anIpv6AddressIsPrintedAsOneThatCanBeOpened() {
    assertEquals("http://[::1]:7800", Main.address("::1", 7800));
    assertEquals("http://[::1]:7800", Main.address("[::1]", 7800));
    assertEquals("http://127.0.0.1:80", Main.address("127.0.0.1", 80));
  }

  @Test void sayingWhereToListenWrongIsExplained() throws Exception {
    assertEquals("baton: cannot listen on no-such-host.invalid:0: there is no address called 'no-such-host.invalid'",
        printed(true, 1, "serve", "--memory", "--port", "0", "--host", "no-such-host.invalid"));
    assertTrue(printed(true, 1, "serve", "--memory", "--port", "0", "--host", "192.0.2.1").endsWith("that is not an address of this machine"));   // set aside for documentation
    try (java.net.ServerSocket taken = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
      assertTrue(printed(true, 1, "serve", "--memory", "--port", "" + taken.getLocalPort()).endsWith("something else is using that port"));
    }
  }

  @Test void anOptionAndItsValueMayBeJoinedByAnEqualsSign() {
    assertTrue(refused("serve", "--port=70000").contains("--port must be a whole number from 0 to 65535, got '70000'"));
    assertTrue(refused("bench", "--runs=many").contains("got 'many'"));
    assertTrue(refused("serve", "--prot=80").contains("unknown option '--prot'"));
    assertEquals("--memory takes no value", refused("serve", "--memory=yes"));
    assertEquals("--key must not be empty", refused("serve", "--key="));
  }

  @Test void anOptionDoesNotTakeTheNextOneForItsValue() {
    assertEquals("--key needs a value, and '--demo' comes after it; if that is the value, write --key=--demo", refused("serve", "--key", "--demo"));
    assertTrue(refused("serve", "--data", "--memory").startsWith("--data needs a value"));
    assertTrue(refused("serve", "--key", "a=b", "--port", "x").contains("--port must be"));   // a value with '=' in it is left whole
    assertTrue(refused("serve", "--key=--demo", "--port", "x").contains("--port must be"));
  }

  @Test void validateTakesSeveralFilesAndAPipe(@TempDir Path dir) throws Exception {
    String def = "{\"name\":\"%s\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\"}]}";
    String one = Files.writeString(dir.resolve("one.json"), def.formatted("one")).toString(), two = Files.writeString(dir.resolve("two.json"), def.formatted("two")).toString();
    String bad = Files.writeString(dir.resolve("bad.json"), def.formatted("Not This")).toString();
    assertEquals(one + ": ok: 'one' with 1 step" + System.lineSeparator() + two + ": ok: 'two' with 1 step", printed(false, 0, "validate", one, two));
    // One that is refused does not keep the rest from being looked at.
    assertEquals(two + ": ok: 'two' with 1 step", printed(false, 1, "validate", bad, two));
    java.io.InputStream before = System.in;
    try {
      System.setIn(new java.io.ByteArrayInputStream(def.formatted("piped").getBytes(StandardCharsets.UTF_8)));
      assertEquals("ok: 'piped' with 1 step", printed(false, 0, "validate", "-"));
      System.setIn(new java.io.ByteArrayInputStream(new byte[0]));
      assertEquals("baton: the input is empty", printed(true, 1, "validate", "-"));
    } finally {
      System.setIn(before);
    }
    assertTrue(refused("validate", "--strict", one).contains("unknown option '--strict'"));
  }
}
