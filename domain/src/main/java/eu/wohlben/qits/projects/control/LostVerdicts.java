package eu.wohlben.qits.projects.control;

import eu.wohlben.qits.projects.control.gate.CiVerdicts;
import eu.wohlben.qits.projects.entity.ReleasePipelineRun;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.persistence.ReleaseRequestRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jboss.logging.Logger;

/**
 * <b>A QA verdict the ledger never heard, recovered from the run mirror</b> (qits-3609).
 *
 * <p>qits-ci says what became of a QA run twice, on two events this service consumes with two
 * durable listeners: {@code BuildStatusChanged} feeds the phase-run mirror ({@link
 * ReleasePipelineRuns}), {@code BuildSuccessful} / {@code BuildFailed} feed the verdict ledger
 * ({@link BuildStatusLedger}) the CI gate decides on. When the second frame is lost and the first is
 * not, the request knows its QA run finished and still reads PENDING "Waiting for a CI verdict" for
 * good: nothing will publish that verdict again, the re-announcement of qits-3184 asks qits-ci for a
 * build it refuses (the run at that fold already succeeded), and qits-ci's QA rerun door refuses too,
 * telling the caller the verdict "was spent on cutting the tag" — a tag nobody ever cut.
 *
 * <p>Measured on {@code qits-ci-daemon-rr-41}, 2026-12-09: QA run {@code 01a259c5-8552} finished
 * SUCCESS at 08:03:36Z at fold {@code 7b06714}, the mirror recorded it ({@code preRun} DONE was
 * re-published at 08:03:36.9Z), and the ledger held no row for the commit. Four {@code
 * BuildSuccessful} frames of the minute 08:03:03Z–08:04:03Z, across four repositories, never reached
 * the ledger at all, while every neighbouring one did. It stayed stuck until a person pushed an
 * empty commit at 09:36Z to re-fold it.
 *
 * <p>So before a request is evaluated, a QA run of its own that the mirror holds as finished at its
 * current fold, but whose verdict the ledger holds no row for, is recorded into the ledger from the
 * mirror: the same run, status, commit and instant qits-ci published, on the request's backing branch
 * — the branch every QA run builds and the one {@link CiVerdicts} correlates by. The gate then
 * decides on it the way it decides on any verdict, green or red.
 *
 * <p>What it leaves alone:
 *
 * <ul>
 *   <li><b>A request with a verdict of its own</b> at the fold: nothing was lost that the gate needs.
 *   <li><b>A run a retry answered</b> ({@link BuildStatusLedger#answeredByRetry}): its row was
 *       removed on purpose, and the ledger refuses to resurrect it anyway.
 *   <li><b>A CANCELLED run</b>, which publishes no verdict, and a run at another fold.
 *   <li><b>A run that finished less than {@link #GRACE} ago.</b> Its verdict frame is published a few
 *       seconds after its status frame, and is very likely on its way; recording it from the mirror
 *       first would be harmless (the ledger upserts by run id) but would decide on the mirror's word
 *       where the ledger's own is moments away.
 * </ul>
 *
 * <p>Never throws: a recovery that fails leaves the request exactly where it was, and the next sweep
 * asks again.
 */
@ApplicationScoped
public class LostVerdicts {

  private static final Logger LOG = Logger.getLogger(LostVerdicts.class);

  /** How long a finished run's own verdict frame is given to arrive before the mirror answers. */
  static final Duration GRACE = Duration.ofMinutes(2);

  @Inject ReleaseRequestRepository requests;

  @Inject ReleasePipelineRuns pipelineRuns;

  @Inject BuildStatusLedger ledger;

  /**
   * Record into the ledger every verdict of request {@code id}'s own QA runs at its current fold that
   * the mirror holds and the ledger lacks, and answer how many were recorded — zero on nearly every
   * call, which costs two indexed reads.
   */
  public int recover(String id) {
    return recover(id, Instant.now());
  }

  int recover(String id, Instant now) {
    try {
      List<BuildStatusLedger.Verdict> lost =
          QuarkusTransaction.requiringNew().call(() -> lostOf(id, now));
      for (BuildStatusLedger.Verdict verdict : lost) {
        LOG.warnf(
            "Release request %s: QA run %s finished %s at %s, and its verdict never reached the"
                + " ledger; recorded from the run mirror (qits-3609)",
            id, verdict.runId(), verdict.status(), verdict.commitSha());
        ledger.record(verdict);
      }
      return lost.size();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not recover lost QA verdicts of release request %s", id);
      return 0;
    }
  }

  private List<BuildStatusLedger.Verdict> lostOf(String id, Instant now) {
    ReleaseRequest row = requests.findById(id);
    if (row == null
        || row.state != ReleaseRequest.State.PENDING
        || row.mergedSha == null
        || row.backingBranch() == null) {
      return List.of();
    }
    if (CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null).isPresent()) {
      return List.of();
    }
    return pipelineRuns.settledQaRuns(row.id, row.mergedSha).stream()
        .filter(run -> finishedAt(run) != null && !finishedAt(run).isAfter(now.minus(GRACE)))
        .filter(run -> !ledger.stands(run.runId))
        .filter(run -> !ledger.answeredByRetry(run.runId))
        .map(
            run ->
                new BuildStatusLedger.Verdict(
                    run.runId,
                    row.repoId,
                    row.projectId,
                    row.repoName,
                    row.backingBranch(),
                    row.mergedSha,
                    run.status,
                    finishedAt(run),
                    null,
                    null))
        .toList();
  }

  private static Instant finishedAt(ReleasePipelineRun run) {
    return run.finishedAt != null ? run.finishedAt : run.updatedAt;
  }
}
