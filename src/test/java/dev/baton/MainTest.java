package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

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

  @Test void anOptionWithoutItsValueOrWithABadOneSaysSo() {
    assertEquals("--port needs a value", refused("serve", "--port"));
    assertEquals("--runs needs a value", refused("bench", "--runs"));
    assertTrue(refused("bench", "--runs", "many").contains("--runs must be a whole number from 100 to 5000000"));
    assertTrue(refused("serve", "--port", "70000").contains("--port must be a whole number from 0 to 65535"));
    assertEquals("--key must not be empty", refused("serve", "--key", " "));
  }
}
