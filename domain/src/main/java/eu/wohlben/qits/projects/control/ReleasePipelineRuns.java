package eu.wohlben.qits.projects.control;

import eu.wohlben.qits.projects.entity.ReleasePipelineRun;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.persistence.ReleasePipelineRunRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestRepository;
import eu.wohlben.qits.projects.persistence.ReleasedTagPendingMergeRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The live position of a release pipeline's phase runs: what qits-ci has said about each run of each
 * phase, recorded from the bus and answered to the release-request API.
 *
 * <p><b>Nothing here decides anything.</b> A release request's gates are settled where they always
 * were, and a row this class writes is read only to say which phase is moving and how far it has
 * got. That is the property that lets this consumption be added without touching the state machine:
 * the whole of it is a mirror, and a mirror that fell behind would cost a surface rather than a
 * release.
 *
 * <p><b>One read here does feed a decision since qits-1731, and only as a HOLD</b>: {@link
 * #buildingAgain} is what {@code ReleaseRequests} asks before a red verdict rejects a fold, and
 * before a run's start reopens a CI rejection. It can delay a rejection while a newer run of the
 * request's own builds the same fold, and it can never pass a gate: a mirror that fell behind holds
 * for exactly as long as it lags, and a terminal frame — or no row at all — lifts the hold.
 *
 * <p><b>{@code record} opens its own transaction</b>, for {@link BuildStatusLedger}'s measured
 * reason exactly: its caller is a durable bus listener running under the claim transaction, which
 * lives on the <em>eventstream</em> datasource, and one JTA transaction does not take two non-XA
 * datasources. The direction that can go wrong is a claim that commits after this write rolled back
 * — impossible, since a throw here propagates and rolls the claim back too — and a write that
 * commits under a claim that then rolls back, which the run-id upsert makes convergent: the
 * redelivered frame writes the same row again.
 *
 * <h2>Correlating a run to its release request</h2>
 *
 * <p><b>{@code BuildStatusChanged} need not carry a release request id, so this class derives one
 * where it does not</b> — and the derivation is not a guess, because each phase's run is anchored at a ref this service
 * itself chose:
 *
 * <ul>
 *   <li><b>QA</b> runs build the request's <em>backing branch</em>, which is stored on the row
 *       ({@link ReleaseRequest#backingBranch}: {@code release/<qualified id>} since qits-1158, {@code
 *       release/<id>} before), so the branch the event carries is looked up per repository.
 *   <li><b>Publish</b> runs build the released <em>tag</em>, whose name is the version, and {@code
 *       released_tag_pending_merge} is the row that already joins {@code (repoId, tagName)} to the
 *       request that released it. That is the identical correlation {@code
 *       ReleaseFinalization.onPublishVerdict} makes for the publish gate, reused rather than
 *       re-derived, so the phase row and the gate can never disagree about which request a publish
 *       run belongs to.
 * </ul>
 *
 * <p><b>A {@code releaseRequestId} on the payload wins, always.</b> The field is bound leniently;
 * qits-ci now carries it on a {@code RELEASE_REQUEST} run's frames, and the publisher's own answer is
 * better than any inference here, so this class stops inferring for those frames. A frame without it
 * (older frames, and anything the consumer pact does not promise) falls back to the derivation —
 * which is why it is a fallback rather than the rule. {@link #requestOf} reads the answer back for
 * {@code ReleaseRequests.onOwnRunStarted} (qits-1731), so the reopen never correlates a second time.
 *
 * <p><b>A run that correlates to nothing is dropped, quietly.</b> A QA-phase run on a branch that is
 * not a backing branch, and a publish-phase run for a tag no row names, are both ordinary: the first
 * is a phase word on a run this service did not cause, the second is a release made before this
 * table existed. Neither is an error and neither may hold the watermark.
 *
 * <h2>Convergence</h2>
 *
 * <p><b>A frame is applied only when it is strictly newer than the row.</b> The bus is at-least-once
 * and catch-up pages the log, so the frames of one run can be offered out of order; {@link
 * ReleasePipelineRun#updatedAt} is the frame's own {@code occurredAt} and the comparison against it
 * is the whole of the guarantee that a terminal row is never walked backwards into {@code RUNNING}
 * by a late delivery. A frame carrying the same instant as the row is also refused — a redelivery of
 * the frame already applied, which has nothing to add.
 */
@ApplicationScoped
public class ReleasePipelineRuns {

  private static final Logger LOG = Logger.getLogger(ReleasePipelineRuns.class);

  /** qits-ci's word for the QA phase of a release — the run a {@code ReleaseRequestChanged} caused. */
  public static final String PHASE_RELEASE_REQUEST = "RELEASE_REQUEST";

  /** qits-ci's word for the publish phase — the run an {@code SCMRelease} caused at the tag. */
  public static final String PHASE_RELEASE = "RELEASE";

  /**
   * The statuses that settle a run. Used for one thing only — deciding whether a transition's
   * instant is this run's {@code finishedAt} — and deliberately not a closed judgement about
   * qits-ci's vocabulary: a word not in here simply does not stamp the column, which is the right
   * answer for a status this service has never heard of.
   */
  private static final Set<String> TERMINAL =
      Set.of("SUCCESS", "FAILED", "CANCELLED", "CONFIG_ERROR", "TIMED_OUT");

  /** The word a run reaches when a worker claims it — the one that stamps {@code startedAt}. */
  private static final String RUNNING = "RUNNING";

  /**
   * qits-ci's words for a run that has not finished — {@code UpstreamRequests.BUILDING}'s set, and
   * deliberately the closed one where {@link #TERMINAL} is open: a word nobody has heard of is not
   * evidence that anything is still building, so it holds nothing (qits-1731).
   */
  public static final Set<String> BUILDING = Set.of("QUEUED", RUNNING);

  @Inject ReleasePipelineRunRepository runs;

  @Inject ReleasedTagPendingMergeRepository pendingTags;

  @Inject ReleaseRequestRepository requests;

  /** Gate 3's trigger (epic qits-897): a QA run's status is what its downstream requests read. */
  @Inject DownstreamReevaluation downstreamReevaluation;

  /**
   * One transition of one run, as the listener hands it over — plain values, no wire types.
   *
   * @param releaseRequestId what the publisher said, or null where it said nothing; see the class
   *     javadoc's "Correlating a run to its release request"
   * @param branch the ref the run built, which is what the correlation falls back to
   * @param commitSha the commit the run built, or null where the frame names none
   * @param occurredAt the frame's own instant: the run row's timestamp for the state it just
   *     reached, which is where {@code startedAt}, {@code finishedAt} and the ordering all come from
   */
  public record Transition(
      String runId,
      String repoId,
      String releaseRequestId,
      String phase,
      String status,
      String branch,
      String commitSha,
      Instant occurredAt,
      UUID causationId) {}

  /**
   * Record one transition, in a transaction of this datasource's own. Idempotent per run id, and a
   * no-op for a frame that is not newer than the row or that correlates to no request.
   */
  public void record(Transition transition) {
    // The request whose QA run's status this frame changed, carried out of the transaction: its
    // downstream requests are evaluated again after the commit (gate 3, epic qits-897).
    java.util.concurrent.atomic.AtomicReference<String> moved =
        new java.util.concurrent.atomic.AtomicReference<>();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              String requestId = correlate(transition);
              if (requestId == null) {
                // Ordinary rather than exceptional: see the class javadoc. DEBUG, because a WARN
                // here would be a line per transition of every run this service did not cause.
                LOG.debugf(
                    "Run %s (%s at %s) names no release request this service knows; not mirrored",
                    transition.runId(), transition.phase(), transition.branch());
                return;
              }
              ReleasePipelineRun row = runs.findById(transition.runId());
              if (row == null) {
                row = new ReleasePipelineRun();
                row.runId = transition.runId();
                row.causationId = transition.causationId();
              }
              if (transition.commitSha() != null && !transition.commitSha().isBlank()) {
                // A run builds one commit, so any frame may fill it — also a stale one, which is
                // how a row written before the column existed learns its commit.
                row.commitSha = transition.commitSha();
              }
              if (row.updatedAt != null && !transition.occurredAt().isAfter(row.updatedAt)) {
                // A frame older than, or equal to, what the row already holds. Applying it would let
                // a catch-up sweep walk a settled run back into RUNNING; a redelivery of the newest
                // frame has nothing to add either. Both are silent no-ops — beyond the commit above,
                // which a managed row keeps.
                return;
              }
              row.releaseRequestId = requestId;
              row.repoId = transition.repoId();
              row.phase = transition.phase();
              row.status = transition.status();
              row.updatedAt = transition.occurredAt();
              if (RUNNING.equals(transition.status())) {
                row.startedAt = transition.occurredAt();
              }
              if (TERMINAL.contains(transition.status())) {
                row.finishedAt = transition.occurredAt();
              }
              runs.persist(row);
              if (PHASE_RELEASE_REQUEST.equals(transition.phase())) {
                moved.set(requestId);
              }
            });
    if (moved.get() != null) {
      downstreamReevaluation.upstreamMoved(moved.get());
    }
  }

  /**
   * The request this run is a phase of, or null where none can be named.
   *
   * <p>The publisher's own answer first; then the per-phase inverse of the ref this service chose
   * when it asked for the run. Read inside the caller's already-open transaction, because the
   * publish arm is one indexed query on this same datasource.
   */
  private String correlate(Transition transition) {
    if (transition.releaseRequestId() != null && !transition.releaseRequestId().isBlank()) {
      return transition.releaseRequestId();
    }
    String branch = transition.branch();
    if (branch == null || branch.isBlank()) {
      return null;
    }
    if (PHASE_RELEASE_REQUEST.equals(transition.phase())) {
      // The stored backing branch (qits-1158). A branch that does not carry the prefix is not a
      // fold of ours, whatever phase word rode with it.
      if (!branch.startsWith(ReleaseRequest.BACKING_BRANCH_PREFIX)) {
        return null;
      }
      return requests
          .findByBackingBranch(transition.repoId(), branch)
          .map(row -> row.id)
          .orElse(null);
    }
    if (PHASE_RELEASE.equals(transition.phase())) {
      // The publish gate's own correlation, reused: a release run's branch IS the version, which is
      // the tag name released_tag_pending_merge is keyed on beside the repository.
      return pendingTags
          .find(transition.repoId(), branch)
          .map(tag -> tag.releaseRequestId)
          .orElse(null);
    }
    return null;
  }

  /**
   * A QA run of this request that is building {@code sha} again after a red verdict, or empty
   * (qits-1731) — the evidence that a {@code qits ci retry} (or a phase rerun) is in flight at the
   * fold the red judged, so the red is not the gate's last word yet.
   *
   * <p>Qualifies: phase {@link #PHASE_RELEASE_REQUEST}, the mirror's {@code commitSha} equal to
   * {@code sha}, status in {@link #BUILDING}, a run id other than {@code redRunId}, and — where the
   * red's {@code finishedAt} is known — a newest transition strictly after it. That last clause is
   * what keeps a <em>parallel</em> pipeline queued before the red finished from holding a rejection
   * it was never an answer to; both instants are qits-ci's own (a verdict's {@code finishedAt} and a
   * transition's {@code updatedAt} are the frames' {@code occurredAt}), so they are one clock.
   *
   * <p>Read in the caller's transaction: it is one indexed query on this datasource.
   *
   * @param redRunId the run whose red verdict is held; never itself the run that holds it
   * @param redFinishedAt that verdict's instant, or null where none is known (no ordering clause)
   */
  public Optional<ReleasePipelineRun> buildingAgain(
      String releaseRequestId, String sha, String redRunId, Instant redFinishedAt) {
    if (releaseRequestId == null || sha == null) {
      return Optional.empty();
    }
    return runs.findByRequest(releaseRequestId).stream()
        .filter(run -> PHASE_RELEASE_REQUEST.equals(run.phase))
        .filter(run -> sha.equals(run.commitSha))
        .filter(run -> BUILDING.contains(run.status))
        .filter(run -> !run.runId.equals(redRunId))
        .filter(run -> redFinishedAt == null || run.updatedAt.isAfter(redFinishedAt))
        .findFirst();
  }

  /**
   * A publish run of this request newer than a red publish verdict, or empty (qits-2164) — the
   * evidence that the red is not the version's last word, because a later run of the same tag
   * (a {@code qits ci retry}, a phase rerun) has been asked for since and will answer for it.
   *
   * <p>Qualifies: phase {@link #PHASE_RELEASE}, a run id other than {@code redRunId}, a status
   * other than {@code CANCELLED} (a cancelled run publishes no verdict, so it answers for nothing
   * and must not swallow the red that would otherwise be the gate's word), and a first known
   * instant — {@code startedAt}, else the newest transition, which for a run never started is its
   * QUEUED — strictly after {@code redFinishedAt}. The start rather than the newest transition is
   * what keeps a <em>parallel</em> run, started before the red finished, from counting as newer
   * merely because it finished later. Both instants are qits-ci's own frames' {@code occurredAt},
   * so they are one clock — {@link #buildingAgain}'s argument, one phase later.
   *
   * <p>A mirror with no row for the request answers empty, which leaves the caller with exactly
   * what it did before this read existed. Read in the caller's transaction.
   */
  public Optional<ReleasePipelineRun> newerPublishRun(
      String releaseRequestId, String redRunId, Instant redFinishedAt) {
    if (releaseRequestId == null || redFinishedAt == null) {
      return Optional.empty();
    }
    return runs.findByRequest(releaseRequestId).stream()
        .filter(run -> PHASE_RELEASE.equals(run.phase))
        .filter(run -> !run.runId.equals(redRunId))
        .filter(run -> !"CANCELLED".equals(run.status))
        .filter(
            run -> (run.startedAt != null ? run.startedAt : run.updatedAt).isAfter(redFinishedAt))
        .findFirst();
  }

  /**
   * This request's QA runs at {@code sha} that the mirror holds as finished with a verdict, newest
   * first (qits-3609): phase {@link #PHASE_RELEASE_REQUEST}, the mirror's {@code commitSha} equal to
   * {@code sha}, a status in {@link #TERMINAL} other than {@code CANCELLED} — a cancelled run
   * publishes no verdict, so there is none to have lost. Read in the caller's transaction.
   */
  public List<ReleasePipelineRun> settledQaRuns(String releaseRequestId, String sha) {
    if (releaseRequestId == null || sha == null) {
      return List.of();
    }
    return runs.findByRequest(releaseRequestId).stream()
        .filter(run -> PHASE_RELEASE_REQUEST.equals(run.phase))
        .filter(run -> sha.equals(run.commitSha))
        .filter(run -> TERMINAL.contains(run.status) && !"CANCELLED".equals(run.status))
        .toList();
  }

  /** The request a mirrored run was correlated to, or empty where the mirror holds no row for it. */
  public Optional<String> requestOf(String runId) {
    return runId == null
        ? Optional.empty()
        : runs.findByIdOptional(runId).map(row -> row.releaseRequestId);
  }

  /** Every phase run of one request, newest transition first. Empty means "no phase has run". */
  public List<ReleasePipelineRun> runsOf(String releaseRequestId) {
    return runs.findByRequest(releaseRequestId);
  }

  /**
   * The same for many requests in one query, keyed by request id — the listing's read, where asking
   * per row would be a query per row on the busiest read this service has. A request with no phase
   * run is absent from the map rather than present with an empty list, which is the same distinction
   * the block itself rests on: absent is "nothing has run", never "nothing to run".
   */
  public Map<String, List<ReleasePipelineRun>> runsForEach(Set<String> releaseRequestIds) {
    if (releaseRequestIds.isEmpty()) {
      return Map.of();
    }
    Map<String, List<ReleasePipelineRun>> out = new LinkedHashMap<>();
    for (ReleasePipelineRun row : runs.findByRequests(List.copyOf(releaseRequestIds))) {
      out.computeIfAbsent(row.releaseRequestId, key -> new ArrayList<>()).add(row);
    }
    return out;
  }
}
