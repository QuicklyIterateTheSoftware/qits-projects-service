package eu.wohlben.qits.projects.control;

import java.time.Duration;
import java.time.Instant;

/**
 * <b>Whether the finalization sweep asks qits-ci for a publish run a release never got</b>
 * (qits-3655). The pure half of {@link ReleaseFinalization}'s missing-publish-run ask, kept out of
 * that class for {@link PublishGatePatience}'s reason: the decision is a handful of facts, a clock
 * and a duration, and is testable without a database, a qits-ci or a scheduler.
 *
 * <p><b>The stall it answers.</b> qits-deployments-service-rr-311 released as 2026.1209.155340 and
 * qits-ci never saw its {@code SCMRelease} (an eventstream catch-up hole), so no publish run was ever
 * created. The publish gate stood PENDING for ninety minutes and the only signal was the patience
 * window's log line; a person's {@code qits release-request rerun --phase PUBLISH} — qits-ci
 * replaying the recorded release under its original event id — is what finished it. That replay is
 * idempotent, so an automatic caller may ask for it; what an automatic caller must never do is
 * <em>retry</em> a publish run that exists and failed, which is why the ask carries {@code
 * onlyIfMissing} and qits-ci refuses it (409) the moment the release has any publish run at all.
 *
 * <p><b>It asks only where every fact says the run is missing:</b>
 *
 * <ul>
 *   <li>the publish gate is PENDING on a row still owed {@code main} (not merged, abandoned or
 *       declined) — a red gate already has its run, a passed one is done;
 *   <li>the release IS publish-gated — the same answer that put the gate PENDING: qits-ci's {@code
 *       PublishRuns} said it runs a release for the tag;
 *   <li>the row names the release request that released it — the rerun door is keyed on it;
 *   <li>the run mirror ({@link ReleasePipelineRuns}) holds <b>no</b> publish-phase run for that
 *       request, in any status — a QUEUED, RUNNING, red or even CANCELLED run is a run, and what to
 *       do about one is a person's call;
 *   <li>the release is older than the grace ({@code
 *       qits.projects.release-requests.publish-run-grace}) — a run for a release made seconds ago is
 *       very likely on its way, and its first frame has simply not reached the mirror yet.
 * </ul>
 *
 * <p><b>Once per grace window, not once per sweep.</b> The time since the release is quantized down
 * to a multiple of the grace ({@link PublishGatePatience}'s idiom) and the caller remembers the
 * window it last asked in; a window not after that one asks nothing. The memory is the caller's and
 * in-process, so a restart may ask once more — safe, because qits-ci's replay is idempotent.
 *
 * <p><b>It decides an ask, never a gate.</b> Nothing here, and nothing the ask's answer causes on
 * this side, moves the gate or any row: a run the ask starts reports on the bus like any other.
 */
public final class MissingPublishRun {

  private MissingPublishRun() {}

  /**
   * What was decided: the window to ask in, or why not.
   *
   * @param window the elapsed time divided by the grace (at least 1) where it asks, else 0
   * @param whyNot the reason no ask is due, as a clause a log line can carry; null where it asks
   */
  public record Decision(long window, String whyNot) {

    /** Whether the caller should ask qits-ci now. */
    public boolean asks() {
      return whyNot == null;
    }

    static Decision ask(long window) {
      return new Decision(window, null);
    }

    static Decision not(String why) {
      return new Decision(0, why);
    }
  }

  /**
   * Whether to ask, and in which window.
   *
   * @param publishPending the row is owed {@code main} and its publish gate reads PENDING
   * @param publishGated qits-ci said it runs a release for the tag
   * @param releaseRequestId the request that released the tag, or null where the row names none
   * @param mirroredPublishRun a publish-phase run the mirror holds for that request, described
   *     ({@code "<runId> (<status>)"}), or null where it holds none
   * @param releasedAt the row's release instant — the only clock it has
   * @param grace how long a release is given before its run counts as missing; a non-positive value
   *     switches asking off
   * @param lastAskedWindow the window the caller last asked in for this row, or null if never
   */
  public static Decision decide(
      boolean publishPending,
      boolean publishGated,
      String releaseRequestId,
      String mirroredPublishRun,
      Instant releasedAt,
      Instant now,
      Duration grace,
      Long lastAskedWindow) {
    if (grace == null || grace.isZero() || grace.isNegative()) {
      return Decision.not("asking is switched off (publish-run-grace " + grace + ")");
    }
    if (!publishPending) {
      return Decision.not("the publish gate is not pending");
    }
    if (!publishGated) {
      return Decision.not("qits-ci runs no release for this tag");
    }
    if (releaseRequestId == null || releaseRequestId.isBlank()) {
      return Decision.not("the released tag names no release request to ask about");
    }
    if (mirroredPublishRun != null) {
      return Decision.not("a publish run " + mirroredPublishRun + " exists");
    }
    if (releasedAt == null || now == null) {
      return Decision.not("the release has no instant to measure the grace from");
    }
    Duration elapsed = Duration.between(releasedAt, now);
    if (elapsed.compareTo(grace) < 0) {
      return Decision.not(
          "released less than " + PublishGatePatience.humanize(grace) + " ago");
    }
    long window = elapsed.dividedBy(grace);
    if (lastAskedWindow != null && window <= lastAskedWindow) {
      return Decision.not("already asked in this window");
    }
    return Decision.ask(window);
  }
}
