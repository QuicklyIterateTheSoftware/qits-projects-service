package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * {@link MissingPublishRun} (qits-3655) — a plain unit test, {@link PublishGatePatienceTest}'s
 * shape: the decision is a handful of facts, a clock and a duration. What it pins is that the sweep
 * asks qits-ci for a publish run only where every fact says the run is missing, and at most once per
 * grace window.
 */
class MissingPublishRunTest {

  private static final Instant RELEASED = Instant.parse("2026-12-09T15:53:40Z");
  private static final Duration GRACE = Duration.ofMinutes(5);

  private static MissingPublishRun.Decision at(String instant, Long lastAsked) {
    return MissingPublishRun.decide(
        true, true, "req-1", null, RELEASED, Instant.parse(instant), GRACE, lastAsked);
  }

  @Test
  void nothingIsAskedInsideTheGrace() {
    MissingPublishRun.Decision decision = at("2026-12-09T15:58:39Z", null);
    assertFalse(decision.asks());
    assertTrue(decision.whyNot().contains("5m"), decision.whyNot());
  }

  @Test
  void theGraceElapsingAsksInTheFirstWindow() {
    MissingPublishRun.Decision decision = at("2026-12-09T15:58:40Z", null);
    assertTrue(decision.asks());
    assertEquals(1, decision.window());
  }

  /** The cadence: one ask per window, however many sweeps fall inside it. */
  @Test
  void itAsksOncePerWindowAndNotOncePerSweep() {
    long first = at("2026-12-09T15:59:00Z", null).window();
    assertFalse(at("2026-12-09T15:59:30Z", first).asks(), "a later sweep in the same window");
    assertFalse(at("2026-12-09T16:03:39Z", first).asks(), "still the same window");
    assertEquals("already asked in this window", at("2026-12-09T16:03:39Z", first).whyNot());

    MissingPublishRun.Decision next = at("2026-12-09T16:03:40Z", first);
    assertTrue(next.asks(), "the next window asks again");
    assertEquals(2, next.window());
  }

  /** Any mirrored publish run is a run — a red one above all, which only a person may retry. */
  @Test
  void aMirroredPublishRunInAnyStatusAsksNothing() {
    for (String run : new String[] {"r-1 (QUEUED)", "r-1 (RUNNING)", "r-1 (FAILED)", "r-1 (CANCELLED)"}) {
      MissingPublishRun.Decision decision =
          MissingPublishRun.decide(
              true, true, "req-1", run, RELEASED, RELEASED.plus(Duration.ofHours(2)), GRACE, null);
      assertFalse(decision.asks(), run);
      assertEquals("a publish run " + run + " exists", decision.whyNot());
    }
  }

  /** A release qits-ci composes no release run for has no publish run to be missing. */
  @Test
  void aReleaseThatIsNotPublishGatedAsksNothing() {
    MissingPublishRun.Decision decision =
        MissingPublishRun.decide(
            true, false, "req-1", null, RELEASED, RELEASED.plus(Duration.ofHours(2)), GRACE, null);
    assertFalse(decision.asks());
  }

  @Test
  void aGateThatIsNotPendingAsksNothing() {
    MissingPublishRun.Decision decision =
        MissingPublishRun.decide(
            false, true, "req-1", null, RELEASED, RELEASED.plus(Duration.ofHours(2)), GRACE, null);
    assertFalse(decision.asks());
  }

  /** The door is keyed on the request; a row that names none has nothing to ask about. */
  @Test
  void aRowNamingNoRequestAsksNothing() {
    assertFalse(
        MissingPublishRun.decide(
                true, true, null, null, RELEASED, RELEASED.plus(Duration.ofHours(2)), GRACE, null)
            .asks());
  }

  @Test
  void aZeroOrNegativeGraceSwitchesAskingOff() {
    Instant late = RELEASED.plus(Duration.ofDays(1));
    assertFalse(
        MissingPublishRun.decide(true, true, "req-1", null, RELEASED, late, Duration.ZERO, null)
            .asks());
    assertFalse(
        MissingPublishRun.decide(
                true, true, "req-1", null, RELEASED, late, Duration.ofMinutes(-1), null)
            .asks());
  }

  @Test
  void aRowWithNoReleaseInstantAsksNothing() {
    assertFalse(
        MissingPublishRun.decide(true, true, "req-1", null, null, Instant.now(), GRACE, null)
            .asks());
  }
}
