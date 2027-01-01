package dev.baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

class DefsTest {
  /** Names lead nowhere here, so that no test asks a real name server. */
  private static final Reach NO_NAMES = new Reach(name -> { throw new java.net.UnknownHostException(name); }).allow("::1");

  private static Defs.Workflow parse(String json) { return Defs.parse(Json.parse(json), 1, Steps.builtins(NO_NAMES)); }

  private static String reason(String json) {
    return assertThrows(Defs.Invalid.class, () -> parse(json)).getMessage();
  }

  @Test void readsAWorkflow() {
    Defs.Workflow w = parse("""
        {"name":"w","steps":[
          {"id":"a","type":"simulate"},
          {"id":"b","type":"simulate","needs":["a"],"retry":{"max_attempts":4,"backoff_ms":100},"timeout_ms":500,
           "when":"steps.a.output.ok == true","params":{"output":"{{steps.a.output}}"}}]}""");
    assertEquals(2, w.steps().size());
    assertEquals(4, w.step("b").retry().maxAttempts());
    assertEquals(500, w.step("b").timeoutMs());
    assertEquals(1, w.step("a").retry().maxAttempts());
  }

  @Test void backoffGrowsAndIsCapped() {
    Defs.Retry r = new Defs.Retry(5, 100, 2, 350);
    assertEquals(100, r.delayAfter(1));
    assertEquals(200, r.delayAfter(2));
    assertEquals(350, r.delayAfter(3));
  }

  @Test void refusesWorkflowsThatCouldNotRun() {
    assertTrue(reason("{\"name\":\"Bad Name\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}").contains("'name'"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[]}").contains("at least one step"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"teleport\"}]}").contains("unknown type 'teleport'"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\"}]}").contains("needs a 'type'"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"},{\"id\":\"a\",\"type\":\"simulate\"}]}").contains("both called 'a'"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"needs\":[\"zz\"]}]}").contains("not a step"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"needs\":[\"a\"]}]}").contains("needs itself"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"sleep\"}]}").contains("duration_ms"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\"}]}").contains("params.signal"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\"}]}").contains("params.url"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"ftp://files.internal/a\"}}]}").contains("must start with http:// or https://"));
    parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"{{input.base}}/orders\"}}]}");
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"retry\":{\"max_attempts\":0}}]}").contains("max_attempts"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"when\":\"input.x >\"}]}").contains("'when' is not valid"));
  }

  @Test void aTimeLimitOnAWaitOrSleepStepMustBeWhereTheEngineLooksForIt() {
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"timeout_ms\":5000,\"params\":{\"signal\":\"go\"}}]}")
        .contains("goes in params.timeout_ms"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"sleep\",\"timeout_ms\":5000,\"params\":{\"duration_ms\":10}}]}")
        .contains("cannot have a timeout_ms"));
    parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\",\"timeout_ms\":5000}}]}");
    // One saved before this rule existed still loads from the journal.
    Defs.parse(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"timeout_ms\":5000,\"params\":{\"signal\":\"go\"}}]}"),
        1, Steps.builtins(NO_NAMES), false);
  }

  @Test void aRetryOnAWaitOrSleepStepIsRefusedBecauseItWouldNeverBeUsed() {
    String wait = reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"retry\":{\"max_attempts\":3},\"params\":{\"signal\":\"go\",\"timeout_ms\":50}}]}");
    assertTrue(wait.contains("a wait step is never tried again") && wait.contains("longer params.timeout_ms"), wait);
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"sleep\",\"retry\":{\"max_attempts\":3},\"params\":{\"duration_ms\":10}}]}")
        .contains("a sleep step is never tried again"));
    parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"retry\":null,\"params\":{\"signal\":\"go\"}}]}");
    // One saved before this rule existed still loads from the journal.
    Defs.parse(Json.parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"sleep\",\"retry\":{\"max_attempts\":3},\"params\":{\"duration_ms\":10}}]}"),
        1, Steps.builtins(NO_NAMES), false);
  }

  @Test void aFieldTheEngineWouldIgnoreIsRefusedWithTheOneThatWasProbablyMeant() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"},{\"id\":\"b\",\"type\":\"simulate\",%s}]}";
    String why = reason(one.formatted("\"need\":[\"a\"]"));
    assertTrue(why.contains("step 'b' has a field 'need'") && why.contains("did you mean 'needs'?") && why.contains("timeout_ms, when, undo, repeat and each"), why);
    assertTrue(reason(one.formatted("\"retries\":{\"max_attempts\":3}")).contains("did you mean 'retry'?"));
    assertTrue(reason(one.formatted("\"timeout\":500")).contains("did you mean 'timeout_ms'?"));
    assertTrue(reason(one.formatted("\"Params\":{}")).contains("did you mean 'params'?"));
    String far = reason(one.formatted("\"owner\":\"billing\""));
    assertTrue(far.contains("has a field 'owner'") && !far.contains("did you mean"), far);
    assertTrue(reason(one.formatted("\"retry\":{\"attempts\":3}")).contains("the 'retry' of step 'b' has a field 'attempts'"));
    assertTrue(reason(one.formatted("\"retry\":{\"max_attempt\":3}")).contains("did you mean 'max_attempts'?"));
    assertTrue(reason(one.formatted("\"undo\":{\"type\":\"transform\",\"param\":{}}")).contains("the undo of step 'b' has a field 'param', which is not one the engine knows; did you mean 'params'?"));
    // One saved while such fields were ignored still loads from the journal.
    assertEquals(2, Defs.parse(Json.parse(one.formatted("\"need\":[\"a\"],\"retry\":{\"attempts\":3}")), 1, Steps.builtins(NO_NAMES), false).steps().size());
  }

  @Test void aWorkflowMayLimitHowLongARunTakes() {
    String one = "{\"name\":\"w\",\"timeout_ms\":%s,\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}";
    assertEquals(60_000, parse(one.formatted("60000")).timeoutMs());
    assertEquals(0, parse(one.formatted("null")).timeoutMs());
    for (String bad : new String[] {"0", "-1", "1.5", "\"60000\"", "99999999999999"})
      assertTrue(reason(one.formatted(bad)).startsWith("the workflow's 'timeout_ms' must be a whole number of milliseconds from 1 to"), bad);
    assertEquals(0, Defs.parse(Json.parse(one.formatted("\"soon\"")), 1, Steps.builtins(NO_NAMES), false).timeoutMs());
  }

  @Test void refusesAnHttpHeaderThatCouldNotBeSent() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"http://x.test/\",\"headers\":{%s}}}]}";
    assertTrue(reason(one.formatted("\"Host\":\"y.test\"")).contains("the header 'Host' cannot be set on an http step: it is worked out from the call itself"));
    assertTrue(reason(one.formatted("\"X Key\":\"{{input.key}}\"")).contains("the header 'X Key' cannot be set on an http step: that is not a header name"));
    assertTrue(reason(one.formatted("\"X-Key\":[1]")).contains("the header 'X-Key' has an object or a list for a value"));
    String why = reason(one.formatted("\"Authorization\":\"Bearer s3cret\\n\""));
    assertTrue(why.contains("the value of the header 'Authorization' cannot be sent") && !why.contains("s3cret"), why);
    parse(one.formatted("\"Authorization\":\"Bearer {{input.token}}\",\"X-Count\":3"));
  }

  @Test void refusesAParameterItsStepTypeWouldNotRead() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"%s\",\"params\":%s}]}";
    // Ignored, this wait would never give up and this call would go out without what it was meant to carry.
    String why = reason(one.formatted("wait", "{\"signal\":\"go\",\"timeout\":60000}"));
    assertTrue(why.contains("the params of step 'a' has a field 'timeout'") && why.contains("did you mean 'timeout_ms'?") && why.contains("A wait step can have signal and timeout_ms"), why);
    why = reason(one.formatted("http", "{\"url\":\"http://x.test/\",\"header\":{\"X-A\":\"1\"}}"));
    assertTrue(why.contains("did you mean 'headers'?") && why.contains("An http step can have url, method, headers and body"), why);
    assertTrue(reason(one.formatted("transform", "{\"value\":1}")).contains("A transform step can have only output"));
    assertTrue(reason(one.formatted("sleep", "{\"duration_ms\":5,\"until\":9}")).contains("A sleep step can have only duration_ms"));
    why = reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",\"undo\":{\"type\":\"http\",\"params\":{\"url\":\"http://x.test/\",\"payload\":{}}}}]}");
    assertTrue(why.contains("the undo params of step 'a' has a field 'payload'"), why);
  }

  @Test void aFieldOfTheWorkflowItselfThatTheEngineWouldIgnoreIsRefused() {
    String one = "{\"name\":\"w\",%s,\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":{\"type\":\"transform\"}}]}";
    // Saved and ignored, this workflow would have undone its runs by itself when its author asked for it not to.
    String why = reason(one.formatted("\"compensate\":\"manual\""));
    assertTrue(why.contains("the workflow has a field 'compensate'") && why.contains("did you mean 'compensation'?") && why.contains("compensation and example_input"), why);
    assertTrue(reason(one.formatted("\"desc\":\"x\"")).contains("did you mean 'description'?"));
    assertTrue(reason(one.formatted("\"step\":[]")).contains("did you mean 'steps'?"));
    assertFalse(parse(one.formatted("\"compensation\":\"manual\",\"description\":\"d\",\"example_input\":{}")).autoCompensate());
    assertEquals(1, Defs.parse(Json.parse(one.formatted("\"compensate\":\"manual\"")), 1, Steps.builtins(NO_NAMES), false).steps().size());
  }

  @Test void refusesACircle() {
    String why = reason("""
        {"name":"w","steps":[{"id":"a","type":"simulate","needs":["c"]},{"id":"b","type":"simulate","needs":["a"]},
                             {"id":"c","type":"simulate","needs":["b"]},{"id":"d","type":"simulate"}]}""");
    assertTrue(why.contains("circle") && why.endsWith(": a, b, c"), why);
  }

  @Test void aPathThatCouldNeverHoldAnythingIsRefused() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",%s}]}";
    // Its own output: the old answer was to add the step to its own 'needs', which is refused too.
    String own = reason(one.formatted("\"params\":{\"output\":\"{{steps.a.output.n}}\"}"));
    assertTrue(own.contains("step 'a' reads 'steps.a.output.n', which is its own output") && !own.contains("add it to 'needs'"), own);
    assertTrue(reason(one.formatted("\"when\":\"steps.a.status == 'COMPLETED'\"")).contains("which is its own status"));
    // The run has an id and a workflow name; a misspelling of either would be filled in as nothing.
    assertTrue(reason(one.formatted("\"params\":{\"output\":\"{{run.idd}}\"}")).contains("step 'a' reads 'run.idd'; the run has only run.id and run.workflow"));
    assertTrue(reason(one.formatted("\"when\":\"run.status == 'RUNNING'\"")).contains("the run has only run.id and run.workflow"));
    assertTrue(reason(one.formatted("\"undo\":{\"type\":\"transform\",\"params\":{\"output\":\"{{run.key}}\"}}")).contains("the undo of step 'a' reads 'run.key'"));
    parse(one.formatted("\"params\":{\"output\":\"{{run.id}} of {{run.workflow}}\"},\"undo\":{\"type\":\"transform\",\"params\":{\"output\":\"{{steps.a.output}} {{run.id}}\"}}"));
    // One saved before these rules existed still loads from the journal.
    Defs.parse(Json.parse(one.formatted("\"params\":{\"output\":\"{{run.idd}}\"}")), 1, Steps.builtins(NO_NAMES), false);
  }

  @Test void aStepMayOnlyReadStepsThatFinishBeforeIt() {
    String why = reason("""
        {"name":"w","steps":[{"id":"a","type":"simulate"},
                             {"id":"b","type":"simulate","params":{"output":"{{steps.a.output}}"}}]}""");
    assertTrue(why.contains("not certain to finish first"), why);
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"when\":\"steps.ghost.output.x == 1\"}]}").contains("no step 'ghost'"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"params\":{\"output\":\"{{secrets.token}}\"}}]}").contains("starts with input, steps, run or secret"));
    // Reading a step two links upstream is fine.
    parse("""
        {"name":"w","steps":[{"id":"a","type":"simulate"},{"id":"b","type":"simulate","needs":["a"]},
                             {"id":"c","type":"simulate","needs":["b"],"params":{"output":"{{steps.a.output}}"}}]}""");
  }

  private static boolean holds(String expr, String ctx) { return Expr.truthy(Expr.eval(Expr.parse(expr), Json.parse(ctx))); }

  @Test void conditions() {
    String ctx = "{\"input\":{\"total\":450.5,\"tier\":\"gold\",\"tags\":[\"a\",\"b\"],\"ok\":true,\"n\":0},"
        + "\"steps\":{\"pay-now\":{\"status\":\"COMPLETED\",\"output\":{\"approved\":false}}}}";
    assertTrue(holds("input.total > 400", ctx));
    assertFalse(holds("input.total > 450.5", ctx));
    assertTrue(holds("input.total >= 450.5 && input.tier == 'gold'", ctx));
    assertTrue(holds("input.tier != \"silver\"", ctx));
    assertTrue(holds("input.missing == null", ctx));
    assertFalse(holds("input.missing > 1", ctx));
    assertTrue(holds("input.tags.1 == 'b'", ctx));
    assertTrue(holds("steps.pay-now.status == 'COMPLETED' && steps.pay-now.output.approved != true", ctx));
    assertTrue(holds("!input.n && input.ok", ctx));
    assertTrue(holds("input.n || (input.total < 500 && !steps.pay-now.output.approved)", ctx));
    assertFalse(holds("input.n", ctx));
    assertTrue(holds("input.total > -1", ctx));
    assertThrows(IllegalArgumentException.class, () -> Expr.parse("input.total >"));
    assertThrows(IllegalArgumentException.class, () -> Expr.parse("(input.a == 1"));
    assertThrows(IllegalArgumentException.class, () -> Expr.parse("input.a == 'open"));
    assertThrows(IllegalArgumentException.class, () -> Expr.parse("input.a = 1"));
  }

  @Test void wholeNumbersTooLargeForADoubleAreComparedExactly() {
    JsonNode ctx = Json.parse("{\"input\":{\"id\":9007199254740993,\"small\":3}}");
    assertFalse(Expr.truthy(Expr.eval(Expr.parse("input.id == 9007199254740992"), ctx)));
    assertTrue(Expr.truthy(Expr.eval(Expr.parse("input.id == 9007199254740993"), ctx)));
    assertTrue(Expr.truthy(Expr.eval(Expr.parse("input.id > 9007199254740992"), ctx)));
    assertTrue(Expr.truthy(Expr.eval(Expr.parse("input.small == 3.0 && input.small < 3.5"), ctx)));
  }

  @Test void aConditionTooLongOrTooDeepIsRefusedRatherThanOverflowingTheStack() {
    assertTrue(holds("!!(((input.ok)))", "{\"input\":{\"ok\":true}}"));
    String deep = assertThrows(IllegalArgumentException.class, () -> Expr.parse("(".repeat(500) + "true" + ")".repeat(500))).getMessage();
    assertTrue(deep.contains("nested more than 32 deep"), deep);
    assertTrue(assertThrows(IllegalArgumentException.class, () -> Expr.parse("!".repeat(500) + "true")).getMessage().contains("nested more than 32 deep"));
    String chain = String.join(" || ", java.util.Collections.nCopies(60_000, "input.ok"));
    String why = reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"when\":\"" + chain + "\"}]}");
    assertTrue(why.contains("'when' is not valid") && why.contains("the limit is 2000"), why);
  }

  @Test void aLongConditionSavedBeforeTheLimitStillLoadsFromTheJournal() {
    String when = "input.n > 0" + " && input.n > 0".repeat(200);
    String json = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",\"when\":\"" + when + "\",\"params\":{\"output\":1}}]}";
    assertThrows(Defs.Invalid.class, () -> parse(json));
    assertEquals(1, Defs.parse(Json.parse(json), 1, Steps.builtins(NO_NAMES), false).steps().size());
  }

  @Test void refusesSomethingWrittenLikeAPlaceholderThatIsNotOne() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",%s}]}";
    // Each of these was saved before, and sent to the service with its braces.
    for (String bad : new String[] {"{{input.items[0]}}", "{{ input.first name }}", "{{input.total | round}}", "{{}}", "{{.input}}", "{{input..id}}", "{{input.id.}}", "{{ input. }}", "{{input.id}", "{{steps.a.output", "{{ run.id }"}) {
      String why = reason(one.formatted("\"params\":{\"output\":{\"deep\":[\"order " + bad + "\"]}}"));
      assertTrue(why.contains("step 'a' has '" + bad + "' in its params") && why.contains("{{input.items.0.sku}}"), why);
      String undo = reason(one.formatted("\"undo\":{\"type\":\"transform\",\"params\":{\"output\":\"" + bad + "\"}}"));
      assertTrue(undo.contains("the undo of step 'a' has '" + bad + "'"), undo);
    }
    // Braces that are not a pair around something are ordinary text, and a saved workflow still loads.
    parse(one.formatted("\"params\":{\"output\":\"{\\\"a\\\":{\\\"b\\\":1}} and {{ and {{input.items.0}}\"}"));
    Defs.parse(Json.parse(one.formatted("\"params\":{\"output\":\"{{input.items[0]}}\"}")), 1, Steps.builtins(NO_NAMES), false);
  }

  @Test void placeholders() {
    JsonNode ctx = Json.parse("{\"input\":{\"id\":\"A7\",\"total\":12.5,\"items\":[1,2]},\"steps\":{\"a\":{\"output\":{\"n\":3}}}}");
    JsonNode out = Template.resolve(Json.parse(
        "{\"whole\":\"{{input.total}}\",\"list\":\"{{ input.items }}\",\"text\":\"order {{input.id}} has {{steps.a.output.n}} items\","
            + "\"nested\":[{\"x\":\"{{steps.a.output}}\"}],\"gone\":\"{{input.nope}}\",\"plain\":7}"), ctx);
    assertTrue(out.get("whole").isNumber());
    assertEquals(12.5, out.get("whole").asDouble());
    assertEquals(2, out.get("list").size());
    assertEquals("order A7 has 3 items", out.get("text").asText());
    assertEquals(3, out.get("nested").get(0).get("x").get("n").asInt());
    assertTrue(out.get("gone").isNull());
    assertEquals(7, out.get("plain").asInt());
    // In longer text nothing sensible can be written for a value that is not there, whether absent or null.
    for (String path : new String[] {"input.nope", "input.empty", "steps.a.output.n.deeper"}) {
      Template.Missing e = assertThrows(Template.Missing.class,
          () -> Template.resolve(Json.parse("{\"url\":\"/orders/{{" + path + "}}/lines\"}"), Json.parse("{\"input\":{\"empty\":null},\"steps\":{\"a\":{\"output\":{\"n\":3}}}}")));
      assertTrue(e.getMessage().contains("{{" + path + "}} has no value"), e.getMessage());
    }
    assertEquals("n=0, ok=false, s=", Template.resolve(Json.parse("\"n={{input.n}}, ok={{input.ok}}, s={{input.s}}\""), Json.parse("{\"input\":{\"n\":0,\"ok\":false,\"s\":\"\"}}")).asText());
  }

  @Test void readsAnUndo() {
    Defs.Workflow w = parse("""
        {"name":"w","steps":[
          {"id":"a","type":"simulate"},
          {"id":"b","type":"simulate","needs":["a"],
           "undo":{"type":"http","retry":{"max_attempts":5,"backoff_ms":100},"timeout_ms":900,
                   "params":{"method":"POST","url":"https://pay.example/refunds",
                             "body":{"charge":"{{steps.b.output.id}}","order":"{{steps.a.output.order}}","who":"{{input.who}}","run":"{{run.id}}"}}}}]}""");
    assertTrue(w.hasUndo());
    assertTrue(w.autoCompensate());
    assertEquals(null, w.step("a").undo());
    assertEquals("http", w.step("b").undo().type());
    assertEquals(5, w.step("b").undo().retry().maxAttempts());
    assertEquals(900, w.step("b").undo().timeoutMs());
    assertEquals(1, parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":{\"type\":\"transform\"}}]}").step("a").undo().retry().maxAttempts());
    assertFalse(parse("{\"name\":\"w\",\"compensation\":\"manual\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":{\"type\":\"transform\"}}]}").autoCompensate());
    assertFalse(parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}").hasUndo());
  }

  @Test void aDefinitionSavedBeforeUndoExistedStillLoads() {
    // Unknown fields were accepted and ignored, so a journal may hold workflows with anything under these names.
    String old = "{\"name\":\"w\",\"compensation\":7,\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":\"call support\"},"
        + "{\"id\":\"b\",\"type\":\"sleep\",\"params\":{\"duration_ms\":5},\"undo\":{\"type\":\"transform\"}}]}";
    assertTrue(reason(old).contains("'undo' must be an object"));
    Defs.Workflow w = Defs.parse(Json.parse(old), 1, Steps.builtins(NO_NAMES), false);
    assertEquals(null, w.step("a").undo());
    assertEquals(null, w.step("b").undo());
    assertFalse(w.hasUndo());
  }

  @Test void refusesAnUndoThatCouldNotWork() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":%s}]}";
    assertTrue(reason(one.formatted("\"refund\"")).contains("'undo' must be an object"));
    assertTrue(reason(one.formatted("{}")).contains("the undo needs a 'type'"));
    assertTrue(reason(one.formatted("{\"type\":\"teleport\"}")).contains("the undo has unknown type 'teleport'"));
    assertTrue(reason(one.formatted("{\"type\":\"sleep\",\"params\":{\"duration_ms\":5}}")).contains("an undo cannot be a sleep"));
    assertTrue(reason(one.formatted("{\"type\":\"wait\",\"params\":{\"signal\":\"x\"}}")).contains("an undo cannot be a wait"));
    assertTrue(reason(one.formatted("{\"type\":\"http\"}")).contains("undo: an http step needs params.url"));
    assertTrue(reason(one.formatted("{\"type\":\"transform\",\"params\":[]}")).contains("the undo's 'params' must be an object"));
    assertTrue(reason(one.formatted("{\"type\":\"transform\",\"needs\":[\"a\"]}")).contains("an undo cannot have 'needs'"));
    assertTrue(reason(one.formatted("{\"type\":\"transform\",\"when\":\"input.x == 1\"}")).contains("an undo cannot have 'when'"));
    assertTrue(reason(one.formatted("{\"type\":\"transform\",\"undo\":{\"type\":\"transform\"}}")).contains("an undo cannot have 'undo'"));
    assertTrue(reason(one.formatted("{\"type\":\"transform\",\"retry\":{\"max_attempts\":0}}")).contains("max_attempts"));
    assertTrue(reason(one.formatted("{\"type\":\"transform\",\"timeout_ms\":-1}")).contains("timeout_ms"));

    // Steps that change nothing have nothing to undo.
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"sleep\",\"params\":{\"duration_ms\":5},\"undo\":{\"type\":\"transform\"}}]}")
        .contains("a sleep step changes nothing"));
    assertTrue(reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"wait\",\"params\":{\"signal\":\"go\"},\"undo\":{\"type\":\"transform\"}}]}")
        .contains("a wait step changes nothing"));

    // An undo can read its own step and the steps certain to have finished before it, and nothing else.
    String two = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":{\"type\":\"transform\",\"params\":{\"output\":\"{{%s}}\"}}},"
        + "{\"id\":\"b\",\"type\":\"simulate\",\"needs\":[\"a\"]},{\"id\":\"side\",\"type\":\"simulate\"}]}";
    parse(two.formatted("steps.a.output.id"));
    parse(two.formatted("steps.a.status"));
    parse(two.formatted("input.order"));
    assertTrue(reason(two.formatted("steps.b.output.id")).contains("the undo of step 'a' reads 'steps.b.output.id', but 'b' is not certain to have finished before 'a'"));
    assertTrue(reason(two.formatted("steps.side.output")).contains("'side' is not certain to have finished before 'a'"));
    assertTrue(reason(two.formatted("steps.ghost.output")).contains("there is no step 'ghost'"));
    assertTrue(reason(two.formatted("steps.a.result")).contains("use steps.ID.output or steps.ID.status"));
    assertTrue(reason(two.formatted("secrets.key")).contains("a path starts with input, steps, run or secret"));

    assertTrue(reason("{\"name\":\"w\",\"compensation\":\"sometimes\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"undo\":{\"type\":\"transform\"}}]}")
        .contains("\"automatic\" or \"manual\""));
    assertTrue(reason("{\"name\":\"w\",\"compensation\":\"manual\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}").contains("no step has an 'undo'"));
  }

  @Test void aFieldGivenTwiceIsRefusedRatherThanDropped() {
    // A step pasted twice into one object: the first of each pair used to vanish, here the retry that was asked for.
    String error = assertThrows(IllegalArgumentException.class, () -> Json.parse("""
        {"name":"w","steps":[{"id":"a","type":"simulate","retry":{"max_attempts":5},
          "retry":{"max_attempts":1}}]}""")).getMessage();
    assertTrue(error.startsWith("not valid JSON: the field 'retry' is given twice in the same object (line 2"), error);
    Json.parse("[{\"id\":1},{\"id\":2}]");
  }

  @Test void aUrlThatCouldNeverBeCalledIsRefusedWithWhatIsWrongWithIt() {
    String[][] cases = {
        {"http://orders.internal/a b", "illegal character in path at position 25; a space"},
        {"https://", "is not an http or https URL: expected authority"},
        {"http:///orders", "it names no host"},
        {"http://order_service:8080/x", "the host 'order_service:8080' may have only letters, digits, '-' and '.'"}};
    for (String[] c : cases) {
      String why = reason("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"" + c[0] + "\"}}]}");
      assertTrue(why.startsWith("step 'a': '" + c[0] + "' is not") && why.contains(c[1]), why);
    }
    parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"http://[::1]:80/a%20b?q={{input.q}}\"}}]}");
    parse("{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"http\",\"params\":{\"url\":\"http://[::1]:80/a%20b\"}}]}");
  }

  @Test void aBackoffLongerThanAMinuteIsNotCutShortByTheUsualCap() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\",\"retry\":{%s}}]}";
    Defs.Retry five = parse(one.formatted("\"backoff_ms\":300000")).step("a").retry();
    assertEquals(300_000, five.delayAfter(1));
    assertEquals(300_000, five.delayAfter(2));
    Defs.Retry usual = parse(one.formatted("")).step("a").retry();
    assertEquals(java.util.List.of(3L, 1000L, 2000L, 60_000L), java.util.List.of((long) usual.maxAttempts(), usual.delayAfter(1), usual.delayAfter(2), usual.delayAfter(20)));
    assertTrue(reason(one.formatted("\"backoff_ms\":5000,\"max_backoff_ms\":2000")).contains("max_backoff_ms (2000) is less than backoff_ms (5000)"));
    Defs.parse(Json.parse(one.formatted("\"backoff_ms\":5000,\"max_backoff_ms\":2000")), 1, Steps.builtins(NO_NAMES), false);
  }

  @Test void aNameTheConsoleOrTheApiUsesItselfIsRefused() {
    for (String name : new String[] {"new", "validate"}) {
      String one = "{\"name\":\"" + name + "\",\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}";
      assertTrue(reason(one).startsWith("a workflow cannot be called '" + name + "'"));
      Defs.parse(Json.parse(one), 1, Steps.builtins(NO_NAMES), false);
    }
    parse("{\"name\":\"new-order\",\"steps\":[{\"id\":\"validate\",\"type\":\"simulate\"}]}");
  }

  @Test void aPlaceholderInTheNameOfAFieldIsRefused() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":\"transform\",%s}]}";
    String params = "\"params\":{\"output\":[{\"by_team\":{\"{{input.team}}\":1}}]}";
    String why = reason(one.formatted(params));
    assertTrue(why.contains("step 'a' has a placeholder in the name of the field '{{input.team}}'"), why);
    assertTrue(reason(one.formatted("\"undo\":{\"type\":\"transform\"," + params + "}")).contains("the undo of step 'a' has a placeholder in the name"));
    Defs.parse(Json.parse(one.formatted(params)), 1, Steps.builtins(NO_NAMES), false);
  }

  @Test void aDescriptionThatIsNotTextIsRefused() {
    String one = "{\"name\":\"w\",\"description\":%s,\"steps\":[{\"id\":\"a\",\"type\":\"simulate\"}]}";
    assertEquals("'description' must be text", reason(one.formatted("[\"line one\",\"line two\"]")));
    assertEquals("", parse(one.formatted("null")).description());
  }

  /** What the README says about conditions. */
  @Test void conditionsTreatMissingAndMismatchedValuesAsDocumented() {
    JsonNode ctx = Json.parse("{\"input\":{\"n\":5,\"zero\":0,\"text\":\"b\",\"none\":[],\"items\":[{\"sku\":\"X\"}]}}");
    for (String yes : new String[] {"5 != '4'", "input.gone == null", "!input.gone", "!input.zero", "!input.none", "!input.empty", "input.items.0.sku == 'X'", "input.text > 'a'",
        "false && false || true", "true || true && false", "\"it's\" == \"it's\"", "input.n >= 5 && input.n <= 5.0"})
      assertTrue(Expr.truthy(Expr.eval(Expr.parse(yes), ctx)), yes);
    for (String no : new String[] {"5 > '4'", "5 < '4'", "5 == '5'", "input.gone > 1", "input.gone < 1"})
      assertFalse(Expr.truthy(Expr.eval(Expr.parse(no), ctx)), no);
  }

  @Test void aSecretMayOnlyGoWhereItIsNotKept() {
    String one = "{\"name\":\"w\",\"steps\":[{\"id\":\"a\",\"type\":%s}]}";
    parse(one.formatted("\"http\",\"params\":{\"url\":\"https://pay.example\",\"headers\":{\"Authorization\":\"Bearer {{secret.PAY}}\"}}"));
    assertTrue(reason(one.formatted("\"transform\",\"params\":{\"output\":\"{{secret.PAY}}\"}")).contains("which a transform step would write to the journal"));
    assertTrue(reason(one.formatted("\"wait\",\"params\":{\"signal\":\"{{secret.PAY}}\"}")).contains("a wait step would write to the journal"));
    assertTrue(reason(one.formatted("\"http\",\"when\":\"secret.PAY == 'x'\",\"params\":{\"url\":\"https://pay.example\"}")).contains("reads a secret in its 'when'"));
    assertTrue(reason(one.formatted("\"http\",\"params\":{\"url\":\"https://pay.example/{{secret}}\"}")).contains("a secret is read as secret.NAME"));
    assertTrue(reason(one.formatted("\"transform\",\"undo\":{\"type\":\"simulate\",\"params\":{\"output\":\"{{secret.PAY}}\"}}")).contains("the undo of step 'a' reads 'secret.PAY'"));
  }
}
