package eu.wohlben.qits.projects.control;

import eu.wohlben.qits.projects.entity.ReleasePipelineRun;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.persistence.ReleaseRequestRepository;
import eu.wohlben.qits.projects.persistence.ReleasedTagPendingMergeRepository;
import eu.wohlben.qits.projects.persistence.RepositoryNameRepository;
import eu.wohlben.qits.projects.persistence.RepositoryRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>The publish phase: a released tag reaches {@code main} once what it released is live.</b> The
 * far end of the flow {@code ReleaseRequests} opens — a release is a tag, {@code main} is finalized
 * afterwards — and the only thing on this platform that advances {@code main} at all.
 *
 * <h2>The gates, and there are two of them</h2>
 *
 * <p><b>A release is finalized when every post-release gate the RELEASED TREE declares has passed</b>
 * (ticket b27384a3). The released tag's own tree is read once — {@link #releasedTree} — and what it
 * carries says which gates apply to this release:
 *
 * <ul>
 *   <li><b>The publish gate</b>, where the tree declares a {@code .config/qits/release.yml} for
 *       which <b>qits-ci says it runs a release</b> ({@link PublishRuns}; that question is not
 *       answerable here and is not guessed at). The tag's own release run has to finish green, which
 *       arrives here as a {@code BuildSuccessful} whose <em>branch is the version</em> — see {@link
 *       #onPublishVerdict}. A red one is a <b>failed gate on an open request</b>, retried with
 *       {@code qits ci retry}; it never moves the request out of RELEASED, because the tag is cut
 *       and cannot be taken back. One that never reports at all holds {@code main} for as long as it
 *       takes — there is deliberately no timeout that passes a gate — and is said out loud once a
 *       window instead ({@link PublishGatePatience}). One that was never even <em>started</em> is
 *       asked for, once per grace window, by the sweep ({@link MissingPublishRun}, qits-3655).
 *   <li><b>The deployment gate</b>, where the tree declares {@code .config/qits/deployments.yml}.
 *       qits-deployments announces {@code DeploymentActive} for an application and a version, and
 *       that version is a released tag of some repository — see {@link #onDeploymentActive}. The
 *       event is not always announced, so the {@link #reconcileDeployments reconcile} also passes
 *       the gate on qits-deployments' own word that the newest deployment is {@code ACTIVE}
 *       (qits-2217). A release that declares variants (qits-1976) passes it only once every
 *       declared variant is {@code ACTIVE} too, and a failed variant fails it (qits-2296, {@link
 *       ReleaseDeploymentVerdict}).
 * </ul>
 *
 * <p><b>They pass in either order and each keeps its own fact on the row</b> ({@code publish_state},
 * {@code deployment_active_at}, V23), which is why the deployment's stamp is no longer {@code
 * merge_requested_at} itself. That column now means what its name always said: every configured
 * gate passed and the merge is owed. A merge that could not be applied stays owed and the sweep
 * keeps asking, so a git host that was unreachable for an hour costs a delay rather than a release
 * that never lands on {@code main}.
 *
 * <h2>The repositories nothing else will ever finalize</h2>
 *
 * <p>A library publishes nothing and deploys nothing, and neither does a docs repository: no
 * pipeline will report and no deployment will come, so its {@code main} would never move again.
 * {@link #onReleased} is the arm for exactly that — a release whose tree declares <b>neither</b> of
 * the two gates is finalized at the tag, there and then.
 *
 * <p><b>That is a narrower claim than the arm used to make, and the narrowing is the ticket's.</b>
 * It read one file ({@code deployments.yml}) and finalized every repository that did not declare it
 * — which finalized an SPA whose publish run had not run yet, and swallowed the failure when it went
 * red. The question is not "does this deploy" any more, it is "will anything at all finish this",
 * and the answer is read from the same single tree listing.
 *
 * <p>It is still <b>temporary</b>, in the sense that its replacement is already named: when
 * qits-maintenance becomes the lifecycle for libraries the way qits-deployments is for services, a
 * consumer taking the new version <em>is</em> the deployment, and this arm goes.
 *
 * <p><b>It hangs off this service's own release and not off qits-ci's {@code SoftwareRelease}</b>,
 * which is where it used to hang and why the arm quietly did nothing for half the platform: that
 * event was emitted by a repository's own {@code ci-event-release.yml} recipe — the release pipeline
 * files the estate has since retired — so a repository without
 * one published no artifact event, was never forked on, and left its released tag stranded off
 * {@code main} for ever. A release, by contrast, is something this service performs itself and
 * therefore always knows about.
 *
 * <p>No two paths can double-gate one tag: {@link #advance} is the only writer of {@code
 * merge_requested_at}, it stamps once, and every arrival — the release, a verdict, a deployment, the
 * sweep — reaches it by the same route.
 *
 * <h2>Correlating a deployment back to a release</h2>
 *
 * <p><b>The version is the key, and it is the only key there is.</b> {@code DeploymentActive} names
 * an <em>application</em> and never a repository, and the two are not the same string — the platform
 * builds the application {@code qits-ci} out of the repository {@code qits-ci-service} — so a lookup
 * by repository identity has nothing to look up. A lookup by tag name alone is sound instead,
 * because the calver is unique platform-wide by construction: it is stamped to the second and a
 * collision comes back from the git host as {@code tag-exists}, which restarts the release with a
 * fresh stamp rather than reusing the name. Where two repositories nonetheless hold the same pending
 * tag, the application name is the tie-break and an unbreakable tie merges <b>nothing</b>: a wrong
 * repository's {@code main} is not a thing a later event can take back.
 *
 * <h2>Idempotence</h2>
 *
 * <p>Three layers, and each is load-bearing on its own: a stamped {@code merged_at} short-circuits
 * before any call is made; a repeated gate stamps {@code merge_requested_at} once; and the merge
 * itself is content-idempotent — a tag already contained in {@code main} answers {@code unchanged},
 * which moves no ref and creates no commit. So a replayed {@code DeploymentActive}, a re-deployment
 * of the same version and a sweep racing an event are all free.
 *
 * <h2>Failure</h2>
 *
 * <p>Every failed attempt writes its words onto the row and leaves it owed. A {@code 409
 * merge-conflict} is the loud one and is logged {@code ERROR} on every attempt: {@code main} only
 * ever advances through this class, and every release request folds the repository's pending tags
 * in, so a released tag that will not merge into {@code main} is an anomaly and not traffic. It is
 * still retried, because the thing that resolves it — a push to {@code main}, a sibling release
 * landing — is a change this class cannot see and must not have to be told about.
 */
@ApplicationScoped
public class ReleaseFinalization {

  private static final Logger LOG = Logger.getLogger(ReleaseFinalization.class);

  /** The fallback default branch, for a repository row that names none — {@code ReleaseRequests}'. */
  private static final String DEFAULT_MAIN = "main";

  @Inject ReleasedTagPendingMergeRepository pendingTags;

  /**
   * The rows whose unreadable tree has been warned about in this outage (qits-2790), cleared per
   * row by the next read that succeeds. In memory on purpose: a restart says it once more.
   */
  private final java.util.Set<String> unreadWarned =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  @Inject RepositoryRepository repositories;

  @Inject RepositoryNameRepository names;

  @Inject ReleaseRequests releaseRequests;

  /** Gate 3's trigger (epic qits-897): a publish state is what downstream requests read. */
  @Inject DownstreamReevaluation downstreamReevaluation;

  @Inject Instance<BackingBranchMerger> mergers;

  @Inject Instance<ReleaseGitHost> gitHosts;

  /** Told when a finalization merge moves a repository's main — see {@link #merge}. */
  @Inject ReleaseGates gates;

  /**
   * Asks qits-ci the one fact the publish gate needs of a {@link #RELEASE_SLOT_CONFIG} repository:
   * does a release run exist for this tag at all. An {@code Instance} like the two ports above it,
   * and absent is the supported configuration they all share — here it means "could not ask", which
   * holds the tag rather than merging it.
   */
  @Inject Instance<PublishRuns> publishRuns;

  /** qits-deployments' listing, asked by {@link #reconcileDeployments} — absent is supported. */
  @Inject Instance<DeploymentRequests> deploymentRequests;

  @Inject ReleaseRequestRepository requests;

  /** The branch-delivery ledger: a failed gate after the tag fails its branches (qits-1796). */
  @Inject BranchDeliveries deliveries;

  /**
   * The per-commit verdicts (qits-2164): whether a retry already answered a red publish run, and
   * the green verdict for a released sha that heals a publish gate a late red overwrote.
   */
  @Inject BuildStatusLedger ledger;

  /** The publish runs' mirror (qits-2164): whether a newer run of the tag answers for a red one. */
  @Inject ReleasePipelineRuns pipelineRuns;

  /**
   * How long a PENDING publish gate is ordinary before it is worth saying out loud — see {@link
   * PublishGatePatience}. It changes who is told and never whether a gate passes.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.publish-gate-patience",
      defaultValue = "PT1H")
  Duration publishGatePatience;

  /**
   * How long a publish-gated release may go without any publish run in the mirror before the sweep
   * asks qits-ci for the missing one (qits-3655) — see {@link MissingPublishRun}. A non-positive
   * value turns asking off. It changes nothing about any gate.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.publish-run-grace",
      defaultValue = "PT5M")
  Duration publishRunGrace;

  /**
   * The rerun door, for the sweep's missing-publish ask only (qits-3655): asked with {@code
   * onlyIfMissing}, so it can start a run the release never got and can never retry one. Absent is
   * supported and asks nothing.
   */
  @Inject Instance<PipelinePhaseReruns> phaseReruns;

  /**
   * The grace window each pending row (by row id) was last asked about in (qits-3655). In memory on
   * purpose: a restart may ask once more, which qits-ci's idempotent replay makes harmless. Pruned
   * by {@link #sweep()} to the rows still ungated.
   */
  private final Map<String, Long> publishRunAskedWindow = new ConcurrentHashMap<>();

  /** The last missing-publish ask per row and what qits-ci answered, for the overdue line to quote. */
  private final Map<String, PublishRunAsk> lastPublishRunAsk = new ConcurrentHashMap<>();

  /** One missing-publish ask: when it was made and qits-ci's answer (the run id or the refusal). */
  record PublishRunAsk(Instant at, String answer) {}

  /**
   * The platform's declaration that a repository is deployed, at the path every service and every
   * frontend of it carries. Its presence is the deployment gate.
   */
  static final String DEPLOYMENTS_MANIFEST = ".config/qits/deployments.yml";

  /**
   * A repository's release declaration: qits-ci composes its pipelines from the archetype it names.
   * <b>Its presence at the tag is the question, never the answer</b> — whether the
   * composition has a {@code release:} slot, and therefore whether this release is publish-gated at
   * all, is qits-ci's to say ({@link PublishRuns}). {@link ReleaseGates} reads the same file for the
   * CI gate and reads it differently on purpose; that gate's slot is {@code release-request:} and is
   * declared by every archetype, so there the presence of a key really is the answer.
   */
  static final String RELEASE_SLOT_CONFIG = ReleaseArtifacts.SLOT_CONFIG;

  /**
   * A deployment of {@code version} is live, so the tag it deployed is owed {@code main}.
   *
   * <p><b>Any environment counts, and the first one wins.</b> A version reaching {@code dev} is the
   * same commit that will reach every other tier — the deployment pulls one immutable coordinate —
   * so waiting for a particular environment would leave {@code main} behind whatever is actually
   * shipping, and every later deployment of the same version is a no-op through {@code merged_at}.
   *
   * @param applicationName the deployed application, used only to break a tie between two
   *     repositories holding the same pending tag; null is tolerated
   * @param version the released coordinate, which is the tag's own name
   * @param environmentName where it went live — for the log line and the merge message
   */
  public void onDeploymentActive(String applicationName, String version, String environmentName) {
    onDeploymentActive(applicationName, version, environmentName, null);
  }

  /**
   * A deployment of {@code version} is live — the release's main application, or one of its
   * variants (qits-2296) — so the release is live <b>once every deployment it declares is</b>.
   *
   * <p><b>The main going live is no longer the whole answer.</b> A release may deploy variants
   * beside its main application (qits-1976: {@code qits-edge-private} from qits-edge's release),
   * and qits-edge-service-rr-165 finalized while its private edge ended FAILED — {@code main}
   * moved and every {@code --until live} wait fired on a version part of the release never ran.
   * So before {@link #wentLive} stamps the row and advances, qits-deployments' listing <em>with</em>
   * variants is read and {@link ReleaseDeploymentVerdict} decides:
   *
   * <ul>
   *   <li><b>The main's event</b> ({@code variant} blank): the event says the main is live, so only
   *       the declared variants are asked about. All live — and a release declaring none — goes
   *       live exactly as before. A variant still pending (its row is written 10–75 s after the
   *       main went ACTIVE) stamps nothing: the variant's own event, or the reconcile, finishes it.
   *       A variant already failed is recorded, once.
   *   <li><b>A variant's event</b>: the whole verdict — main and every declared variant ACTIVE goes
   *       live; a failed variant is recorded; anything else waits.
   * </ul>
   *
   * <p><b>A listing that could not be read finalizes nothing</b>: the reconcile asks again on its
   * next pass. Only an absent port — no qits-deployments in this topology at all — goes live on the
   * main's event alone, as every release did before.
   *
   * @param variant the variant the event names ({@code "private"}), or null/blank for the main
   *     application's own deployment
   */
  public void onDeploymentActive(
      String applicationName, String version, String environmentName, String variant) {
    Owed owed = correlate(applicationName, version, variant);
    if (owed == null) {
      return;
    }
    String how =
        (applicationName == null ? "the application" : applicationName)
            + " "
            + version
            + " is active"
            + (environmentName == null ? "" : " in " + environmentName);
    Optional<ReleaseDeploymentVerdict> read = variantsOf(owed);
    if (read.isEmpty()) {
      LOG.infof(
          "%s, but qits-deployments could not be asked whether %s's declared variants are live too;"
              + " the deployment reconcile decides %s of %s",
          how, version, owed.tagName(), owed.repoId());
      return;
    }
    ReleaseDeploymentVerdict verdict = read.get();
    boolean isVariant = !isBlank(variant);
    ReleaseDeploymentVerdict.State state =
        isVariant ? verdict.state() : verdict.variantsState();
    switch (state) {
      case LIVE ->
          wentLive(
              owed,
              how
                  + (verdict.declaresVariants()
                      ? ", and so is every variant it declares ("
                          + verdict.variants().stream()
                              .map(ReleaseDeploymentVerdict.Variant::applicationName)
                              .collect(Collectors.joining(", "))
                          + ")"
                      : ""));
      case FAILED ->
          verdict
              .failedVariant()
              .filter(failed -> !recordedFailed(owed))
              .ifPresent(failed -> recordVariantFailure(owed, failed, null));
      case PENDING -> {
        if (isVariant) {
          LOG.debugf(
              "%s; %s of %s is not live as a whole yet", how, owed.tagName(), owed.repoId());
        } else {
          LOG.infof(
              "%s, but its declared variants are not live yet (%s); %s of %s waits for them",
              how,
              String.join(", ", verdict.pendingVariants()),
              owed.tagName(),
              owed.repoId());
        }
      }
    }
  }

  /**
   * qits-deployments' release listing with variants, as a verdict (qits-2296): empty where it
   * could not be asked — the caller then decides nothing — and a verdict over no rows (no main, no
   * declared variants, {@link ReleaseDeploymentVerdict#variantsState} LIVE) where no port is
   * configured at all, which is how every release was decided before variants counted.
   */
  private Optional<ReleaseDeploymentVerdict> variantsOf(Owed owed) {
    if (!deploymentRequests.isResolvable()) {
      return Optional.of(ReleaseDeploymentVerdict.of(List.of()));
    }
    Optional<List<DeploymentRequests.DeploymentRequestView>> answered;
    try {
      answered = deploymentRequests.get().forReleaseWithVariants(owed.repoId(), owed.tagName());
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is "could not ask", never an answer.
      LOG.debugf(
          e, "qits-deployments threw listing %s %s with variants", owed.repoId(), owed.tagName());
      return Optional.empty();
    }
    if (answered == null || answered.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(ReleaseDeploymentVerdict.of(answered.get()));
  }

  /**
   * Records a declared variant's failure on {@code owed}'s row (qits-2296) as a deployment failure
   * whose word names the variant's application — {@code qits-edge-private FAILED: <first line>} —
   * so the gate, the DEPLOY phase and the branches all say which deployment of the release failed.
   */
  private boolean recordVariantFailure(
      Owed owed, ReleaseDeploymentVerdict.Variant failed, String detail) {
    return recordDeploymentFailure(
        owed,
        ReleaseDeploymentVerdict.variantFailureWord(failed.applicationName(), failed.status()),
        detail);
  }

  /** Whether {@code owed}'s row already carries a recorded deployment failure. */
  private boolean recordedFailed(Owed owed) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                pendingTags
                    .findByIdOptional(owed.id())
                    .map(row -> row.deploymentFailedAt != null)
                    .orElse(false));
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  /**
   * <b>{@code owed}'s deployment went live</b> — the one went-live path, shared by the {@code
   * DeploymentActive} event ({@link #onDeploymentActive}) and the {@link #reconcileDeployments
   * reconcile} finding qits-deployments' newest deployment of the version {@code ACTIVE} with no
   * event on the log (qits-2217). The row is already in hand on both paths, so nothing here
   * correlates again.
   *
   * <p>{@code deployment_active_at} is stamped once, while the tag is neither merged nor live, and
   * a recorded failure (qits-1690) is cleared in the same transaction: the redeploy went live, so
   * the failure is history, and the request's FAILED branches go back to RELEASED (qits-1796)
   * unless the publish gate is still recorded failed. Then the finalization advances, loudly,
   * because a deployment is news: a tag whose tree cannot be read here says so once per deployment
   * rather than once per sweep.
   *
   * @param how the sentence the INFO line ends with, saying how the gate was found passed
   * @return whether this call stamped the row live (false when it already was, or is merged)
   */
  private boolean wentLive(Owed owed, String how) {
    boolean first =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(owed.id())
                        .filter(row -> row.mergedAt == null && row.deploymentActiveAt == null)
                        .map(
                            row -> {
                              row.deploymentActiveAt = Instant.now();
                              // A redeploy that went live after a recorded failure (qits-1690):
                              // the failure is history, and the gate reads the stamp above now.
                              if (row.deploymentFailedAt != null) {
                                LOG.infof(
                                    "%s of %s went live after its deployment had failed (%s);"
                                        + " the failure is cleared",
                                    row.tagName, row.repoId, row.deploymentFailedDetail);
                                row.deploymentFailedAt = null;
                                row.deploymentFailedDetail = null;
                                // A redeploy no rerun of ours asked for still puts the
                                // branches back to RELEASED, for the finalization to make LIVE
                                // (qits-1796).
                                if (row.publishState
                                    != ReleasedTagPendingMerge.PublishState.FAILED) {
                                  retried(row);
                                }
                              }
                              return true;
                            })
                        .orElse(false));
    if (first) {
      LOG.infof(
          "The deployment gate passed for %s of %s: %s", owed.tagName(), owed.repoId(), how);
    }
    advance(owed);
    return first;
  }

  /**
   * <b>A deployment of {@code version} ended without going live</b> (qits-1690): qits-deployments'
   * {@code DeploymentFailed} — a rollback, a failure, an image it could not pull — or the {@link
   * #reconcileDeployments reconcile} finding the same answer on the deployment's own row.
   *
   * <p>Correlated exactly as {@link #onDeploymentActive} correlates, and recorded on the released
   * tag's row ({@code deployment_failed_at}/{@code deployment_failed_detail}) only while that
   * version has never gone live: a failure of a later redeploy says nothing about a version that
   * already shipped. The record is what makes the deployment gate FAILED on every read and the
   * release red for the qits-1471 hold; a later {@code DeploymentActive}, or the reconcile finding
   * the newest deployment {@code ACTIVE} (qits-2217), clears it. <b>Nothing is
   * redeployed here</b> — the tag is cut and the remedy is a person's (or an agent's) rerun of the
   * DEPLOY phase. It never throws past a database failure, which the caller retries.
   *
   * @param status the deployer's terminal word, e.g. {@code ROLLED_BACK} or {@code FAILED}
   * @param detail the deployer's own diagnosis, nullable; only its first line is kept
   * @return whether a failure was recorded (or re-worded) on a row
   */
  public boolean onDeploymentFailed(
      String applicationName, String version, String status, String detail) {
    return onDeploymentFailed(applicationName, version, status, detail, null);
  }

  /**
   * The same, for the release's main application or one of its variants (qits-2296). A variant's
   * failure is the release's: it is recorded exactly as the main's would be — the request stays
   * RELEASED, the branches fail with {@code DEPLOYMENT}, the remedy is a DEPLOY rerun — under a
   * word naming the variant's application, {@code qits-edge-private FAILED: <first line>}. The
   * guard is the main's own: a version that already went live is never failed afterwards.
   *
   * @param variant the variant the event names, or null/blank for the main application
   */
  public boolean onDeploymentFailed(
      String applicationName, String version, String status, String detail, String variant) {
    Owed owed = correlate(applicationName, version, variant);
    if (owed == null) {
      return false;
    }
    if (isBlank(variant)) {
      return recordDeploymentFailure(owed, status, detail);
    }
    return recordDeploymentFailure(
        owed,
        ReleaseDeploymentVerdict.variantFailureWord(
            isBlank(applicationName) ? variant : applicationName, status),
        detail);
  }

  /**
   * Writes the failure onto {@code owed}'s row, if it is still waiting to go live — and, in the
   * same transaction, FAILED with failure {@code DEPLOYMENT} onto the branches its request released
   * (qits-1796). The ledger step is taken even when the sentence is the one already recorded: a
   * DEPLOY rerun put the branches back to RELEASED ({@link #onDeploymentRerun}) without clearing
   * the record, so the same rollback again is a new position for them and no news for the row.
   */
  private boolean recordDeploymentFailure(Owed owed, String status, String detail) {
    String sentence = ReleasedTagPendingMerge.deploymentFailure(status, detail);
    boolean recorded =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(owed.id())
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.abandonedAt == null && row.declinedAt == null
                                    && row.deploymentActiveAt == null)
                        .map(
                            row -> {
                              releasedRequestOf(row)
                                  .ifPresent(
                                      request ->
                                          deliveries.gateFailed(
                                              request, BranchDeliveries.Failure.DEPLOYMENT, null));
                              if (sentence.equals(row.deploymentFailedDetail)) {
                                return false;
                              }
                              row.deploymentFailedAt = Instant.now();
                              row.deploymentFailedDetail = sentence;
                              return true;
                            })
                        .orElse(false));
    if (recorded) {
      LOG.warnf(
          "The deployment gate FAILED for %s of %s and the release request stays open until it is"
              + " redeployed: %s",
          owed.tagName(), owed.repoId(), sentence);
    }
    return recorded;
  }

  /**
   * <b>The belt under {@code DeploymentFailed} and {@code DeploymentActive}</b> (qits-1690,
   * qits-2217): neither event is always there to be read — the rollback of
   * qits-containers-service 2026.1026.210534 never reached the events log, and qits-deployments
   * flips a FAILED deployment to ACTIVE when it later observes it running ("recovered by
   * observation") and announces nothing at all — so every released tag still waiting on its
   * deployment is asked about directly. Selected are rows of a {@code RELEASED} request, released
   * more than {@code settle} ago and not live — recorded as failed or not — whose repository's gate
   * set (at {@code main}) requires {@link ReleaseGates.Kind#DEPLOYMENT}; for each,
   * qits-deployments' newest deployment of the version is read, and its word decides one of three
   * arms:
   *
   * <ul>
   *   <li><b>Declined</b> ({@code declinedAt} set, qits-2271): the request ends WITHDRAWN through
   *       {@link #onDeployDeclined}, exactly as the {@code DeploymentRequestDeclined} event ends it.
   *   <li><b>{@code ACTIVE}, and that word alone</b>, is live: the gate passes exactly as a {@code
   *       DeploymentActive} would pass it — the row stamped live, a recorded failure cleared, its
   *       branches back to RELEASED, the finalization advanced — on the row already in hand. A
   *       release that failed and then recovered, or whose {@code DeploymentActive} was lost,
   *       finalizes here. {@code DECOMMISSIONED}, {@code SUPERSEDED}, {@code GONE}, {@code
   *       SCALED_TO_ZERO}, a deployment still queued or starting, and no word at all change
   *       nothing. <b>Where that main row declares variants</b> (qits-2296) the listing with
   *       variants is read too and {@link ReleaseDeploymentVerdict} decides instead: live only
   *       with every declared variant {@code ACTIVE}, a failed variant recorded as the event would
   *       record it ({@code qits-edge-private FAILED}) on a row not already recorded failed, and a
   *       pending one — or a listing that could not be read — left for the next pass. So a missed
   *       variant event still settles.
   *   <li><b>{@code ROLLED_BACK} or failed</b> is recorded as {@link #onDeploymentFailed} would
   *       record it — but only on a row not already recorded failed. The reconcile carries no
   *       detail, so its sentence is not the event's, and re-recording would re-word the row and
   *       fail its branches again on every pass.
   * </ul>
   *
   * <p>A deployments port that is absent, cannot answer, or throws costs this pass and nothing else:
   * the row stays as it was and the next pass asks again. Nothing is redeployed.
   *
   * @return how many rows this pass changed — recorded as failed, or found live
   */
  public int reconcileDeployments(Duration settle) {
    if (!deploymentRequests.isResolvable()) {
      LOG.debug("No qits-deployments is configured, so no released deployment is reconciled");
      return 0;
    }
    Instant before = Instant.now().minus(settle == null ? Duration.ZERO : settle);
    // Whether a row is already recorded failed is copied out with it: the selection's transaction
    // is over by the time the arms decide.
    record Waiting(Owed owed, String requestId, boolean failed) {}
    List<Waiting> waiting =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags.listAwaitingDeployment(before).stream()
                        .filter(
                            row ->
                                requests
                                    .findByIdOptional(row.releaseRequestId)
                                    .map(request -> request.state == ReleaseRequest.State.RELEASED)
                                    .orElse(false))
                        .map(
                            row ->
                                new Waiting(
                                    owedOf(row),
                                    row.releaseRequestId,
                                    row.deploymentFailedAt != null))
                        .toList());
    int changed = 0;
    java.util.Map<String, ReleaseGates.GateSet> sets = new java.util.HashMap<>();
    for (Waiting row : waiting) {
      Owed owed = row.owed();
      try {
        ReleaseGates.GateSet set =
            sets.computeIfAbsent(
                owed.repoId(),
                repoId -> QuarkusTransaction.requiringNew().call(() -> gates.resolve(repoId)));
        if (!set.known() || !set.requires(ReleaseGates.Kind.DEPLOYMENT)) {
          continue;
        }
        Optional<List<DeploymentRequests.DeploymentRequestView>> answered =
            deploymentRequests.get().forRelease(owed.repoId(), owed.tagName());
        if (answered == null || answered.isEmpty() || answered.get().isEmpty()) {
          continue;
        }
        DeploymentRequests.DeploymentRequestView newest = answered.get().get(0);
        String status = newest.status();
        if (newest.declined()) {
          // Declined at qits-deployments and no DeploymentRequestDeclined consumed (qits-2271):
          // the same end the event makes, so a lost event costs one reconcile pass.
          if (onDeployDeclined(
              row.requestId(),
              owed.tagName(),
              newest.declinedBy(),
              newest.declineNote(),
              newest.id())) {
            changed++;
          }
        } else if (LIVE_DEPLOYMENT.equals(status)) {
          // qits-2296: a main row declaring variants is live only with them. A release declaring
          // none — or an older qits-deployments answering no variants — costs no second read.
          ReleaseDeploymentVerdict verdict = null;
          if (!newest.variants().isEmpty()) {
            Optional<ReleaseDeploymentVerdict> read = variantsOf(owed);
            if (read.isEmpty()) {
              continue;
            }
            verdict = read.get();
            if (verdict.state() == ReleaseDeploymentVerdict.State.FAILED) {
              Optional<ReleaseDeploymentVerdict.Variant> failed = verdict.failedVariant();
              if (!row.failed()
                  && failed.isPresent()
                  && recordVariantFailure(owed, failed.get(), null)) {
                changed++;
              }
              continue;
            }
            if (verdict.state() != ReleaseDeploymentVerdict.State.LIVE) {
              LOG.debugf(
                  "%s of %s is active but its variants are not live yet (%s)",
                  owed.tagName(), owed.repoId(), String.join(", ", verdict.pendingVariants()));
              continue;
            }
          }
          if (wentLive(
              owed,
              "the reconcile found qits-deployments' newest deployment of it "
                  + LIVE_DEPLOYMENT
                  + (verdict == null ? "" : ", and every variant it declares too,")
                  + " with no DeploymentActive on the log"
                  + (row.failed() ? ", after its deployment had been recorded failed" : "")
                  + " (qits-2217)")) {
            changed++;
          }
        } else if (!row.failed()
            && failedDeployment(status)
            && recordDeploymentFailure(owed, status, null)) {
          changed++;
        }
      } catch (RuntimeException e) {
        LOG.warnf(
            "Could not reconcile the deployment of %s %s; it is asked again next pass: %s",
            owed.repoId(), owed.tagName(), e.toString());
      }
    }
    return changed;
  }

  /**
   * <b>The deploy of a released version was declined at qits-deployments</b> (qits-2271): the
   * release request ends WITHDRAWN, its tag leaves every fold and stays on the git host. Called by
   * the {@code DeploymentRequestDeclined} consumption and by the {@link #reconcileDeployments
   * reconcile} when qits-deployments' newest request for a waiting release reads declined — one
   * method for both, so a lost event and a delivered one end the request the same way. The whole
   * end is {@link ReleaseRequests#endDeclined}'s; see it for what is written and in which order.
   *
   * <p><b>Idempotent</b>, and a no-op that logs for everything but a RELEASED request whose tag has
   * not reached {@code main}: a second event (one per declined deployment request, and the sibling
   * rows of one release each emit their own), the reconcile after the event, a FINALIZED request
   * and an unknown one. Outside every transaction; it throws only on a database failure, which the
   * caller retries.
   *
   * @param releaseRequest the release request, by its qualified id as the event names it, or by its
   *     uuid
   * @param version the declined version, checked against the request's tag; null skips the check
   * @param declinedBy who declined it
   * @param note what they said, or null
   * @param deploymentRequestId qits-deployments' declined request, for the detail
   * @return whether this call ended the request
   */
  public boolean onDeployDeclined(
      String releaseRequest,
      String version,
      String declinedBy,
      String note,
      String deploymentRequestId) {
    if (releaseRequest == null || releaseRequest.isBlank()) {
      return false;
    }
    String requestId =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests
                        .findByReference(null, releaseRequest.trim())
                        .map(row -> row.id)
                        .orElse(null));
    if (requestId == null) {
      LOG.infof(
          "The deploy of %s was declined for release request %s, which is not known here",
          version, releaseRequest);
      return false;
    }
    return releaseRequests.endDeclined(requestId, version, declinedBy, note, deploymentRequestId);
  }

  /**
   * qits-deployments' one word for a deployment that is live, and the only one the {@link
   * #reconcileDeployments reconcile} passes the gate on (qits-2217). Every other word — {@code
   * DECOMMISSIONED}, {@code SUPERSEDED}, {@code GONE}, {@code SCALED_TO_ZERO}, a deployment still
   * queued or starting — says nothing about whether this version went live.
   */
  static final String LIVE_DEPLOYMENT = "ACTIVE";

  /**
   * Whether qits-deployments' word says the deployment ended without going live: {@code
   * ROLLED_BACK}, or anything {@link ReleasePipelineAssembler#deploymentStateOf} folds to {@code
   * FAILED}. {@code SUPERSEDED}, {@code GONE} and the rest are not a statement about this version.
   */
  static boolean failedDeployment(String status) {
    return "ROLLED_BACK".equals(status)
        || "FAILED".equals(ReleasePipelineAssembler.deploymentStateOf(status));
  }

  /**
   * <b>The publish gate's verdict: qits-ci finished the release run of a tag.</b> Called from the
   * build-status consumption for every terminal verdict whose branch names a version this service
   * released — for a publish run the branch <em>is</em> the tag, which is what makes this
   * correlation possible without qits-ci knowing anything about release requests.
   *
   * <p><b>A red verdict does not move the request out of RELEASED</b>, and that is the whole point
   * of the ticket this method belongs to. The tag is cut; it cannot be un-cut. What a failure means
   * is that a gate on an <em>open</em> request went red — the request keeps saying so, the run id is
   * on the row for {@code qits ci retry} to address, and the retry's green verdict arrives here and
   * finalizes. Nothing is rolled back and nothing is rejected. The branches the tag released do
   * move (qits-1796): FAILED with failure {@code PUBLISH} and this run, in the verdict's
   * transaction, and back to RELEASED when the retry is queued ({@link #onPublishRunStarted}).
   *
   * <p><b>What selects this arm is the branch</b>, naming a released version of the same repository
   * with a finalization still owed. A run for anything else — a QA run on {@code release/<id>}, a
   * build of {@code main} — names no such version and settles nothing here.
   *
   * <p><b>A red verdict is applied only while it is the version's last word (qits-2164).</b> The
   * consumption is durable, and its catch-up delivers late and out of order: a release run that
   * failed while this service's database was down stayed owed, its retry went green live, and 88
   * minutes later the replay of the old red overwrote PASSED with FAILED and failed the branches —
   * and nothing ever finalized the release. So a red is ignored, with a line saying why, when the
   * row's gate already PASSED (a green run is final for the version), when a retry has already
   * answered the run ({@link BuildStatusLedger#answeredByRetry}), or when the publish runs' mirror
   * holds a newer run of the tag than the red ({@link ReleasePipelineRuns#newerPublishRun}, which
   * is why the verdict's own instant is passed in). Ignored means nothing at all is written: no
   * state, no run id, no FAILED step. Where neither the ledger nor the mirror knows anything, a red
   * on a gate that has not passed is applied as before. {@link ReleasePipelineRuns#record}'s
   * newer-than-the-row rule is the precedent; this is the gate's own copy of it.
   *
   * <p>It never throws: the caller is a durable consumption whose watermark must not be held behind
   * one repository's publish run.
   *
   * @param branch the verdict's branch, which for a publish run is the released version's own name
   * @param green whether the run finished {@code SUCCESS}
   * @param occurredAt the verdict frame's own instant, the run's finish; null where none is known,
   *     which only skips the mirror's newer-run test
   */
  public void onPublishVerdict(
      String repoId, String branch, String runId, boolean green, Instant occurredAt) {
    if (repoId == null || repoId.isBlank() || branch == null || branch.isBlank()) {
      return;
    }
    String version = branch.trim();
    String said =
        green
            ? "The release run " + runId + " of " + version + " finished green"
            : "The release run "
                + runId
                + " of "
                + version
                + " FAILED; the release stays open until it is retried and passes";
    java.util.concurrent.atomic.AtomicReference<String> published =
        new java.util.concurrent.atomic.AtomicReference<>();
    // Why a red verdict was not applied (qits-2164), carried out of the transaction to be said once.
    java.util.concurrent.atomic.AtomicReference<String> ignored =
        new java.util.concurrent.atomic.AtomicReference<>();
    Owed owed =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .find(repoId, version)
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.abandonedAt == null
                                    && row.declinedAt == null)
                        .filter(
                            row -> {
                              if (green) {
                                return true;
                              }
                              ignored.set(staleRed(row, runId, occurredAt));
                              return ignored.get() == null;
                            })
                        .map(
                            row -> {
                              published.set(row.releaseRequestId);
                              row.publishState =
                                  green
                                      ? ReleasedTagPendingMerge.PublishState.PASSED
                                      : ReleasedTagPendingMerge.PublishState.FAILED;
                              row.publishDetail = said;
                              row.publishRunId = runId;
                              if (!green) {
                                // The branches the tag released failed with it (qits-1796), in
                                // this transaction: the ledger announces after the commit.
                                releasedRequestOf(row)
                                    .ifPresent(
                                        request ->
                                            deliveries.gateFailed(
                                                request, BranchDeliveries.Failure.PUBLISH, runId));
                              } else if (row.deploymentFailedAt == null) {
                                // A green run whose start was never heard: the branches a red one
                                // failed are RELEASED again, for the finalization to make LIVE.
                                retried(row);
                              }
                              return owedOf(row);
                            })
                        .orElse(null));
    // Gate 3's trigger (epic qits-897), after the commit and best effort: the publish is what the
    // released request's downstream requests were waiting for.
    downstreamReevaluation.upstreamMoved(published.get());
    if (ignored.get() != null) {
      LOG.infof(
          "The red release run %s of %s of %s is not the publish gate's word and is ignored: %s",
          runId, version, repoId, ignored.get());
      return;
    }
    if (owed == null) {
      // The overwhelmingly ordinary case: a verdict for a branch, not for a tag of ours.
      LOG.debugf("No release of %s is waiting on a run for %s", repoId, version);
      return;
    }
    if (green) {
      LOG.infof("The publish gate passed for %s of %s: %s", version, repoId, said);
      advance(owed);
      return;
    }
    LOG.warnf(
        "The publish gate FAILED for %s of %s and the release request stays open: %s",
        version, repoId, said);
  }

  /**
   * Why a red publish verdict of {@code runId} is not {@code row}'s gate's word, or null where it is
   * (qits-2164) — see {@link #onPublishVerdict}. In the verdict's transaction, so the ledger and the
   * mirror are read beside the row they protect.
   */
  private String staleRed(ReleasedTagPendingMerge row, String runId, Instant occurredAt) {
    if (row.publishState == ReleasedTagPendingMerge.PublishState.PASSED) {
      return "the gate already passed on run "
          + row.publishRunId
          + ", and a green run is final for the version";
    }
    if (ledger.answeredByRetry(runId)) {
      return "a retry of it has already reported";
    }
    return pipelineRuns
        .newerPublishRun(row.releaseRequestId, runId, occurredAt)
        .map(
            newer ->
                "the newer release run "
                    + newer.runId
                    + " ("
                    + newer.status
                    + ") of the same tag answers for it")
        .orElse(null);
  }

  /**
   * <b>A publish run of {@code version} was queued or started</b> (qits-1796): qits-ci's {@code
   * BuildStatusChanged} of phase {@code RELEASE} in {@code QUEUED} or {@code RUNNING}, whose branch
   * is the version. Where that version's tag is still owed {@code main} and its publish gate stands
   * FAILED — this is the retry — the branches its request released are put back from FAILED to
   * RELEASED ({@link BranchDeliveries#gateRetried}), so the retry's verdict is news to a {@code
   * --until live} wait: LIVE through the finalization, or FAILED again. The first run of a tag
   * finds the gate PENDING and moves nothing, and neither does a retry while the deployment is
   * recorded failed too: the branches are still failed by that gate.
   *
   * <p>Its own transaction; it never throws — the caller is a durable consumption.
   */
  public void onPublishRunStarted(String repoId, String version) {
    if (repoId == null || repoId.isBlank() || version == null || version.isBlank()) {
      return;
    }
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  pendingTags
                      .find(repoId, version.trim())
                      .filter(
                          row ->
                              row.mergedAt == null
                                  && row.abandonedAt == null && row.declinedAt == null
                                  && row.publishState
                                      == ReleasedTagPendingMerge.PublishState.FAILED
                                  && row.deploymentFailedAt == null)
                      .ifPresent(this::retried));
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not put the branches of %s of %s back to RELEASED on its retry",
          version,
          repoId);
    }
  }

  /**
   * <b>The DEPLOY phase of {@code requestId} was asked again and the far side accepted it</b>
   * (qits-1796): {@code ReleaseRequests.rerunPhase}. Where the request is RELEASED and its tag
   * still owed {@code main}, the branches a failed deployment failed go back to RELEASED ({@link
   * BranchDeliveries#gateRetried}) — unless its publish gate stands FAILED, which still fails
   * them. Its own transaction; it never throws, because the rerun has already been accepted.
   */
  public void onDeploymentRerun(String requestId) {
    if (requestId == null || requestId.isBlank()) {
      return;
    }
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  pendingTags
                      .findByRequest(requestId)
                      .filter(
                          row ->
                              row.mergedAt == null
                                  && row.abandonedAt == null && row.declinedAt == null
                                  && row.publishState
                                      != ReleasedTagPendingMerge.PublishState.FAILED)
                      .ifPresent(this::retried));
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not put the branches of release request %s back to RELEASED on its redeploy",
          requestId);
    }
  }

  /** A gate of {@code row}'s tag is retried: its request's FAILED branches are RELEASED again. */
  private void retried(ReleasedTagPendingMerge row) {
    releasedRequestOf(row).ifPresent(request -> deliveries.gateRetried(request, row.tagName));
  }

  /**
   * The request that released {@code row}, while it is still RELEASED — the only state a gate after
   * the tag can fail or be retried in (qits-1796).
   */
  private Optional<ReleaseRequest> releasedRequestOf(ReleasedTagPendingMerge row) {
    if (row.releaseRequestId == null) {
      return Optional.empty();
    }
    return requests
        .findByIdOptional(row.releaseRequestId)
        .filter(request -> request.state == ReleaseRequest.State.RELEASED);
  }

  /**
   * <b>A release landed, so decide which kind of repository it belongs to.</b> Called on the release
   * worker the instant {@code ReleaseRequests} has recorded the tag, and again by the catch-up for
   * any released tag nothing has decided about yet.
   *
   * <p><b>It hangs off the RELEASE, not off a published artifact</b> — and that move is this
   * method's whole point (2026-09-04). It used to be {@code onSoftwareRelease}, driven by qits-ci's
   * per-artifact publication event, which sounded like the closest thing a library has to "it is
   * live" and was in fact a gate only some repositories can pass: {@code SoftwareRelease} was
   * emitted by a repository's own {@code ci-event-release.yml} recipe, and every repository without
   * one — every
   * SPA, for a start — announced nothing, so its released tag never reached {@code main} and its
   * default branch fell one commit behind for ever (qits-deployments-platform-frontend
   * 2026.904.151913, measured). A release is a fact this service produces itself, so this is now
   * hung off that.
   *
   * <p><b>It finalizes a repository NOTHING ELSE WILL EVER FINALIZE, and nothing more</b> — that is
   * the ticket b27384a3 narrowing of what this arm used to do. It used to be "finalize a
   * non-deployable at once", one file read, and it therefore finalized an SPA whose publish run had
   * not even started: a red run afterwards had nothing left to hold open. The arm exists for the
   * 2026-09-04 stranding case and for that alone — a release whose tree declares <b>neither</b> a
   * release pipeline nor {@code deployments.yml} has no gate that could ever come, and without this
   * its {@code main} would never move again.
   *
   * <p><b>TEMPORARY, and the shape of what replaces it is known.</b> Until qits-maintenance becomes
   * the lifecycle for libraries the way qits-deployments is for services — a consumer taking the new
   * version <em>is</em> the deployment — the release itself has to stand in for it. When that lands,
   * this arm goes and the two real gates are the only ones again.
   *
   * <p>What is declared is read at the released tag, not at {@code main}: those files are the
   * platform's own declaration of "this publishes" and "this is deployed", and the tag is the only
   * tree that is certainly the release's own. See {@link ReleaseGates}' "Configured at the tag".
   *
   * <p><b>It never throws.</b> The caller is a release that has already happened and must not be
   * failed by anything after the tag; a git host that could not answer leaves the row ungated, which
   * is precisely what {@link #sweep()}'s catch-up picks up.
   */
  public void onReleased(String repoId, String version) {
    if (repoId == null || repoId.isBlank() || version == null || version.isBlank()) {
      return;
    }
    Owed owed =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .find(repoId, version.trim())
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.mergeRequestedAt == null
                                    && row.abandonedAt == null && row.declinedAt == null)
                        .map(ReleaseFinalization::owedOf)
                        .orElse(null));
    if (owed == null) {
      // Either this service did not release that tag, or it is already merged, or something has
      // already gated it — the two gates, or an earlier pass of this very method — or a later
      // release has superseded it whole.
      LOG.debugf("Nothing to gate for %s of %s on its release", version, repoId);
      return;
    }
    advance(owed);
  }

  /**
   * <b>The whole post-release state machine, and the ONLY copy of it.</b> Every arrival reaches it —
   * the release, a publish verdict, a deployment, the catch-up — and it always asks the same
   * question: has every gate the released tree declares passed? If so the merge is owed and made; if
   * not, nothing happens and whatever is still owed will arrive later.
   *
   * <p>One tree listing per pass, which is what it costs to know which gates apply at all. The
   * alternative — remembering the answer on the row — was rejected for {@link ReleaseGates}' own
   * reason: it is the same bytes the git host would answer with again, and a stored requirement
   * would be a second copy of a fact the tag already carries immutably.
   *
   * <p><b>A tree that cannot be read is said once per outage</b> (qits-2790): the first failed read
   * of a row is a WARN naming what the git host answered — after the client's own retry on a fresh
   * connection — and every later one, on any path, is DEBUG until a read of that row succeeds again.
   * qits-githost-service-rr-217's two hours of 421s were all DEBUG, because the deployment's own
   * arrival had warned once without the git host's words and the catch-up never spoke; one line
   * with the answer is what would have named the cause.
   */
  private void advance(Owed owed) {
    advance(owed, false);
  }

  /**
   * {@link #advance(Owed)}, and from the sweep ({@code fromSweep}) also allowed to ask qits-ci for a
   * publish run the release never got (qits-3655). Only the sweep asks: every other arrival may run
   * under a bus listener's claim transaction, and the ask is an HTTP call that must not.
   */
  private void advance(Owed owed, boolean fromSweep) {
    ReleasedTree declared = releasedTree(owed.repoId(), owed.tagName());
    if (declared.read()) {
      unreadWarned.remove(owed.id());
    } else {
      // The released tag stays visibly unfinished — merge_requested_at null beside a null merged_at
      // — and the catch-up, a verdict, a deployment or a person can still complete it.
      String sentence =
          "What "
              + owed.tagName()
              + " of "
              + owed.repoId()
              + " declares cannot be established, so its gates cannot be decided; it stays ungated"
              + " and the catch-up will ask again"
              + (declared.detail() == null ? "" : ": " + declared.detail());
      if (unreadWarned.add(owed.id())) {
        LOG.warn(sentence);
      } else {
        LOG.debug(sentence);
      }
      return;
    }
    Owing owing = owingOf(owed, declared.publishes());
    if (owing == null) {
      // The row went, or landed, between the listing and this read.
      return;
    }
    if (declared.publishes()
        && owing.publishState() != ReleasedTagPendingMerge.PublishState.PASSED) {
      LOG.debugf(
          "%s of %s declares a release pipeline whose run is %s; main waits for it",
          owed.tagName(), owed.repoId(), owing.publishState());
      if (owing.publishState() == ReleasedTagPendingMerge.PublishState.PENDING) {
        // A run that was never started is asked for (qits-3655), outside any transaction; a verdict
        // that never comes is a stall nothing else would ever mention — and a red one is already
        // loud, so only the waiting state is worth a window.
        String asked = askForMissingPublishRun(owed, declared.publishes(), fromSweep);
        sayIfOverdue(owed, asked);
      }
      return;
    }
    if (declared.deploys() && owing.deploymentActiveAt() == null) {
      LOG.debugf(
          "%s declares a deployment, so its release %s reaches main when that deployment does",
          owed.repoId(), owed.tagName());
      return;
    }
    gate(owed, why(owed, declared));
    merge(owed.id());
  }

  /** Why this tag became owed {@code main} — the sentence the gate stamp is logged with. */
  private static String why(Owed owed, ReleasedTree declared) {
    List<String> passed = new ArrayList<>();
    if (declared.publishes()) {
      passed.add("the release run of " + owed.tagName() + " is green");
    }
    if (declared.deploys()) {
      passed.add("a deployment of " + owed.tagName() + " is active");
    }
    if (passed.isEmpty()) {
      return "the released tree declares neither a release pipeline nor "
          + DEPLOYMENTS_MANIFEST
          + ", so nothing else will ever finalize "
          + owed.tagName();
    }
    return "every post-release gate passed — " + String.join(" and ", passed);
  }

  /** What the row itself says about the two gates, and the PENDING stamp that goes with asking. */
  private record Owing(
      ReleasedTagPendingMerge.PublishState publishState, Instant deploymentActiveAt) {}

  /**
   * Read the row's gate facts, stamping the publish gate PENDING the first time a release is found
   * to declare a pipeline. The stamp is what makes the gate <b>visible</b> — it is where {@code
   * gateReport} reads the PUBLISH gate's existence from, since nothing at {@code main} says whether
   * the released commit declared one — and it is never written over a verdict that has already
   * answered.
   *
   * <p><b>And it CLEARS a stamp the release turns out not to owe</b>, which is the other half of the
   * same fact and the half that heals what the old predicate left behind. {@code gateReport} reports
   * a PUBLISH gate for exactly as long as this column is non-null, so a row stamped PENDING while
   * this class still read {@code archetype:} as the gate would go on rendering a pending publish
   * gate on a FINALIZED request for ever. Now that qits-ci answers the question, a release it says
   * has no run has no gate — so the column and its sentence go, the report stops mentioning
   * it, and the live stuck rows heal on the next sweep rather than by hand in the database. Nothing
   * is lost by clearing: the column is the gate's own record and there is no gate.
   */
  private Owing owingOf(Owed owed, boolean publishes) {
    java.util.concurrent.atomic.AtomicReference<String> written =
        new java.util.concurrent.atomic.AtomicReference<>();
    Owing owing =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(owed.id())
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.abandonedAt == null
                                    && row.declinedAt == null)
                        .map(
                            row -> {
                              if (publishes && row.publishState == null) {
                                written.set(row.releaseRequestId);
                                row.publishState = ReleasedTagPendingMerge.PublishState.PENDING;
                                row.publishDetail =
                                    "Waiting for the release run of " + row.tagName + " to finish";
                              } else if (!publishes && row.publishState != null) {
                                LOG.infof(
                                    "%s of %s has no release run, so its publish gate (%s) is not a"
                                        + " gate and is cleared",
                                    row.tagName, row.repoId, row.publishState);
                                written.set(row.releaseRequestId);
                                row.publishState = null;
                                row.publishDetail = null;
                              } else if (publishes
                                  && row.publishState
                                      == ReleasedTagPendingMerge.PublishState.FAILED
                                  && healed(row)) {
                                written.set(row.releaseRequestId);
                              }
                              return new Owing(row.publishState, row.deploymentActiveAt);
                            })
                        .orElse(null));
    // Gate 3's trigger (epic qits-897): the publish gate was stamped or cleared after the commit.
    downstreamReevaluation.upstreamMoved(written.get());
    return owing;
  }

  /**
   * <b>A FAILED publish gate the ledger proves green is PASSED again</b> (qits-2164), in {@link
   * #owingOf}'s transaction. The verdict rule in {@link #onPublishVerdict} stops a late red from
   * overwriting a green one from now on; this is what heals a row a late red already overwrote —
   * qits-landing-app-rr-228's, deployed and stuck — with no new publish run and no database surgery.
   * Every arrival and every sweep reaches {@link #advance}, and the catch-up selects exactly these
   * rows: a red gate leaves {@code merge_requested_at} null.
   *
   * <p>The proof is a {@code SUCCESS} verdict in {@link BuildStatusLedger} for the row's own {@code
   * released_sha} <b>whose branch is the row's version</b> — the publish run of this tag, the same
   * correlation {@link #onPublishVerdict} makes. A green fold build of some other branch at the
   * same commit proves nothing about the publish and is not accepted. A green run is final for the
   * version, so no red beside it is weighed. The branches the red failed are put back to RELEASED
   * as the green arm does, unless the deployment is recorded failed too, and {@link #advance} then
   * goes on to merge where the deployment has gone live.
   *
   * @return whether the row was healed
   */
  private boolean healed(ReleasedTagPendingMerge row) {
    if (row.releasedSha == null) {
      return false;
    }
    Optional<eu.wohlben.qits.projects.dto.CommitBuildStatusDto> green =
        ledger.verdictsOf(row.repoId, row.releasedSha).stream()
            .filter(verdict -> "SUCCESS".equals(verdict.status()))
            .filter(verdict -> row.tagName.equals(verdict.branch()))
            .findFirst();
    if (green.isEmpty()) {
      return false;
    }
    String runId = green.get().runId();
    LOG.infof(
        "The publish gate of %s of %s read FAILED (%s) while its release run %s is recorded green;"
            + " a green run is final for the version, so the gate is PASSED again",
        row.tagName, row.repoId, row.publishDetail, runId);
    row.publishState = ReleasedTagPendingMerge.PublishState.PASSED;
    row.publishDetail = "The release run " + runId + " of " + row.tagName + " finished green";
    row.publishRunId = runId;
    if (row.deploymentFailedAt == null) {
      retried(row);
    }
    return true;
  }

  /**
   * <b>A publish gate that has been PENDING too long is said out loud.</b> The stall is otherwise
   * invisible: {@link #advance}'s own line is DEBUG because the catch-up re-asks about the same row
   * every sweep, so a release run that never reports holds {@code main} back with nothing but a JSON
   * field to show for it — which is how the case this whole change came from ran unnoticed.
   *
   * <p><b>It says it once per window, not once per sweep</b>, and the row's own {@code
   * publish_detail} is what makes that possible: {@link PublishGatePatience} quantizes the waited
   * time to a multiple of the patience, so the sentence changes once an hour, and this speaks only
   * when it changed — {@link #failed}'s idiom for a merge that will not apply. Carrying the sentence
   * there also puts it on {@code GET …/release-requests}, where the person who can act on it is
   * already looking.
   *
   * <p><b>It is an ERROR</b> (qits-3655), so qits-observability opens an issue for it: the hourly
   * WARN it used to be was the only signal of qits-deployments-service-rr-311's missing publish run
   * for ninety minutes, and nobody saw it. The line names the release request's qualified id and
   * what the sweep did about a missing run ({@code askNote}); the row's {@code publish_detail}
   * keeps the bare sentence, which is what the once-per-window comparison reads.
   *
   * <p><b>It passes nothing.</b> A slow publish keeps {@code main} waiting for as long as it takes;
   * this only changes who knows.
   */
  private void sayIfOverdue(Owed owed, String askNote) {
    java.util.concurrent.atomic.AtomicReference<String> requestName =
        new java.util.concurrent.atomic.AtomicReference<>();
    String said =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(owed.id())
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.abandonedAt == null && row.declinedAt == null
                                    && row.publishState
                                        == ReleasedTagPendingMerge.PublishState.PENDING)
                        .flatMap(
                            row ->
                                PublishGatePatience.overdue(
                                        row.tagName,
                                        row.repoId,
                                        row.releasedAt,
                                        Instant.now(),
                                        publishGatePatience)
                                    .filter(sentence -> !sentence.equals(row.publishDetail))
                                    .map(
                                        sentence -> {
                                          row.publishDetail = sentence;
                                          requestName.set(requestNameOf(row.releaseRequestId));
                                          return sentence;
                                        }))
                        .orElse(null));
    if (said != null) {
      LOG.errorf(
          "%s (release request %s); %s",
          said,
          requestName.get(),
          askNote == null ? "no publish run was asked for" : askNote);
    }
  }

  /** A request's qualified id, its bare id where it has none, or a phrase where the row names none. */
  private String requestNameOf(String releaseRequestId) {
    if (releaseRequestId == null) {
      return "unknown: the row names none";
    }
    return requests
        .findByIdOptional(releaseRequestId)
        .map(request -> request.qualifiedId)
        .filter(name -> !name.isBlank())
        .orElse(releaseRequestId);
  }

  /**
   * <b>Ask qits-ci for the publish run a release never got</b> (qits-3655), and answer a clause
   * saying what was done about it for {@link #sayIfOverdue}'s line.
   *
   * <p>{@link MissingPublishRun} decides from the row (PENDING, still owed), {@code publishGated}
   * (qits-ci's {@code PublishRuns} answer that stamped the gate) and the run mirror holding no
   * publish-phase run of the request in any status; this method adds the memory — the grace window
   * last asked in, claimed atomically so two arrivals never both ask — and the call. The call is
   * {@link PipelinePhaseReruns#askMissingPublish}, i.e. {@code onlyIfMissing}: qits-ci replays the
   * recorded release where there is no publish run and refuses where there is one, so it can never
   * retry a red run.
   *
   * <p><b>Outside every transaction, never throwing, changing no row.</b> The facts are read in a
   * short transaction of their own and the HTTP call is made after it has closed; any failure — a
   * 409, a 5xx, an unreachable qits-ci, a port bug — is logged and kept as the ask's answer. The gate
   * stays PENDING whatever qits-ci says: a run it starts reports on the bus like any other.
   *
   * @param mayAsk whether this arrival may make the call (the sweep); otherwise only the clause is
   *     composed
   */
  private String askForMissingPublishRun(Owed owed, boolean publishGated, boolean mayAsk) {
    try {
      AskFacts facts =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      pendingTags
                          .findByIdOptional(owed.id())
                          .map(
                              row -> {
                                boolean pending =
                                    row.mergedAt == null
                                        && row.abandonedAt == null
                                        && row.declinedAt == null
                                        && row.publishState
                                            == ReleasedTagPendingMerge.PublishState.PENDING;
                                String mirrored =
                                    row.releaseRequestId == null
                                        ? null
                                        : pipelineRuns.runsOf(row.releaseRequestId).stream()
                                            .filter(
                                                run ->
                                                    ReleasePipelineRuns.PHASE_RELEASE.equals(
                                                        run.phase))
                                            .findFirst()
                                            .map(ReleaseFinalization::describe)
                                            .orElse(null);
                                return new AskFacts(
                                    pending,
                                    row.releaseRequestId,
                                    mirrored,
                                    row.releasedAt,
                                    pending ? requestNameOf(row.releaseRequestId) : null);
                              })
                          .orElse(null));
      if (facts == null) {
        return null;
      }
      Instant now = Instant.now();
      MissingPublishRun.Decision decision =
          MissingPublishRun.decide(
              facts.pending(),
              publishGated,
              facts.releaseRequestId(),
              facts.mirroredPublishRun(),
              facts.releasedAt(),
              now,
              publishRunGrace,
              publishRunAskedWindow.get(owed.id()));
      if (decision.asks() && mayAsk && claim(owed.id(), decision.window())) {
        String answer = ask(owed, facts.releaseRequestId());
        lastPublishRunAsk.put(owed.id(), new PublishRunAsk(now, answer));
        LOG.infof(
            "Release request %s: %s of %s is publish-gated and no publish run is mirrored %s after"
                + " its release; asked qits-ci for the missing publish run (onlyIfMissing): %s",
            facts.requestName(),
            owed.tagName(),
            owed.repoId(),
            PublishGatePatience.humanize(Duration.between(facts.releasedAt(), now)),
            answer);
      }
      PublishRunAsk last = lastPublishRunAsk.get(owed.id());
      if (last != null) {
        return "asked qits-ci for the missing publish run at " + last.at() + ": " + last.answer();
      }
      if (decision.asks()) {
        return "no publish run was asked for: no publish run is mirrored, and only the sweep asks";
      }
      return "no publish run was asked for: " + decision.whyNot();
    } catch (RuntimeException e) {
      // The ask is a convenience on top of a gate that stays exactly where it is; it must never
      // stop the sweep or the arrival that reached it.
      LOG.warnf(
          e, "Could not decide whether to ask for the missing publish run of %s of %s",
          owed.tagName(), owed.repoId());
      return "no publish run was asked for: deciding failed (" + e + ")";
    }
  }

  /** The facts the missing-publish ask is decided on, carried out of their transaction. */
  private record AskFacts(
      boolean pending,
      String releaseRequestId,
      String mirroredPublishRun,
      Instant releasedAt,
      String requestName) {}

  /** A mirrored run as the decision's reason names it. */
  private static String describe(ReleasePipelineRun run) {
    return run.runId + " (" + run.status + ")";
  }

  /** Claim {@code window} for the row: true for exactly one caller per window. */
  private boolean claim(String rowId, long window) {
    boolean[] won = {false};
    publishRunAskedWindow.compute(
        rowId,
        (id, previous) -> {
          if (previous == null || previous < window) {
            won[0] = true;
            return window;
          }
          return previous;
        });
    return won[0];
  }

  /** The call itself: qits-ci's run id, or its refusal or the failure, as one clause. Never throws. */
  private String ask(Owed owed, String releaseRequestId) {
    if (!phaseReruns.isResolvable()) {
      return "not sent, no qits-ci rerun port is configured";
    }
    try {
      return "qits-ci started publish run "
          + phaseReruns.get().askMissingPublish(owed.repoId(), releaseRequestId);
    } catch (DomainException e) {
      return "qits-ci answered " + e.statusCode() + ": " + e.getMessage();
    } catch (RuntimeException e) {
      return "the ask failed: " + e;
    }
  }

  /**
   * The belt under every gate, in two arms.
   *
   * <p><b>The catch-up</b> re-asks the gate question for every released tag nothing has gated yet.
   * It is what makes the release-path arm crash-safe — a process that died between the tag and it
   * loses nothing but time — and it is what heals a tag nothing ever decided about, which is every
   * non-deployable release made while this decision hung off {@code SoftwareRelease}. A release
   * still waiting on a gate is looked at and left alone on every pass, which is one cheap tree
   * listing per release in flight. A release whose publish gate reads FAILED is among them — a red
   * gate stamps no {@code merge_requested_at} — which is what lets {@link #advance} heal one the
   * ledger proves green (qits-2164) and merge it once its deployment is live.
   *
   * <p><b>The retry</b> re-attempts each merge this service already owes {@code main}, turning an
   * unreachable git host, a merge that raced a concurrent writer and a conflict somebody has since
   * resolved into delays instead of stalls. <b>It selects on {@code merge_requested_at} and nothing
   * else</b>: a released tag whose deployment has not happened is not owed anything, and sweeping it
   * would be this class merging on no gate at all.
   */
  public void sweep() {
    List<String> owed =
        QuarkusTransaction.requiringNew()
            .call(() -> pendingTags.listOwedMerges().stream().map(row -> row.id).toList());
    owed.forEach(this::merge);
    List<Owed> ungated =
        QuarkusTransaction.requiringNew()
            .call(() -> pendingTags.listUngated().stream().map(ReleaseFinalization::owedOf).toList());
    // The missing-publish memory (qits-3655) is about rows still waiting; a row that is gated, merged
    // or gone has nothing more to ask.
    Set<String> waiting = ungated.stream().map(Owed::id).collect(Collectors.toSet());
    publishRunAskedWindow.keySet().retainAll(waiting);
    lastPublishRunAsk.keySet().retainAll(waiting);
    ungated.forEach(row -> advance(row, true));
  }

  // -----------------------------------------------------------------------------------------------
  // The merge
  // -----------------------------------------------------------------------------------------------

  /** One row's identity, carried out of the transaction that read it. */
  record Owed(String id, String repoId, String tagName) {}

  /**
   * Stamp the gate, once. A second gate for the same tag — a re-deployment, a replayed frame, the
   * publish path and the deployment path racing — finds the stamp and changes nothing.
   */
  private void gate(Owed owed, String why) {
    boolean stamped =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(owed.id())
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.mergeRequestedAt == null
                                    && row.abandonedAt == null && row.declinedAt == null)
                        .map(
                            row -> {
                              row.mergeRequestedAt = Instant.now();
                              return true;
                            })
                        .orElse(false));
    if (stamped) {
      LOG.infof(
          "The released tag %s of %s is owed main: %s", owed.tagName(), owed.repoId(), why);
    }
  }

  /**
   * Merge one owed tag into its repository's default branch, and act on what came back.
   *
   * <p>The git-host call is made <b>outside</b> every transaction, the shape {@code
   * ReleaseRequests.remerge} already takes: a short read, a round trip, a short write.
   *
   * <p><b>The source is the released sha, never the tag ref.</b> The branches a release consumed are
   * deleted when it lands, and the tag is a ref somebody could move or delete; the sha recorded when
   * the release happened is the fact, and it is what {@code released_tag_pending_merge} exists to
   * remember.
   */
  private void merge(String rowId) {
    record Ask(
        String repoId,
        String projectId,
        String repoName,
        String tagName,
        String sha,
        String target,
        boolean owed) {}
    Ask ask =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(rowId)
                        .filter(
                            row ->
                                row.mergedAt == null
                                    && row.mergeRequestedAt != null
                                    && row.abandonedAt == null && row.declinedAt == null)
                        .map(
                            row -> {
                              // The address pair the git host announces this merge under — read off
                              // the repository row as it stands now rather than the request's copy,
                              // so a repository renamed since its release is announced by the name
                              // its readers know it by today.
                              Repository repository =
                                  repositories.findByIdOptional(row.repoId).orElse(null);
                              return new Ask(
                                  row.repoId,
                                  repository == null || repository.project == null
                                      ? null
                                      : repository.project.id,
                                  repository == null
                                      ? null
                                      : names.nameFor(repository).orElse(null),
                                  row.tagName,
                                  row.releasedSha,
                                  "refs/heads/" + mainOf(row.repoId),
                                  true);
                            })
                        .orElse(new Ask(null, null, null, null, null, null, false)));
    if (!ask.owed()) {
      return;
    }
    String what = ask.tagName() + " of " + ask.repoId();
    if (!mergers.isResolvable()) {
      failed(
          rowId,
          what,
          "No git host is configured; the released tag "
              + ask.tagName()
              + " cannot be merged into "
              + ask.target(),
          false);
      return;
    }
    BackingBranchMerger.Outcome outcome;
    try {
      outcome =
          mergers
              .get()
              .merge(
                  ask.repoId(),
                  ask.projectId(),
                  ask.repoName(),
                  ask.target(),
                  List.of(ask.sha()),
                  "Release " + ask.tagName() + " is deployed; finalizing " + ask.target());
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not lose the merge.
      LOG.warnf(e, "The merger threw finalizing %s of %s", ask.tagName(), ask.repoId());
      outcome = BackingBranchMerger.Outcome.unreachable("merger error: " + e.getMessage());
    }
    if (!outcome.folded()) {
      failed(
          rowId,
          what,
          detailOf(outcome, ask.target()),
          outcome.result() == BackingBranchMerger.Result.CONFLICT);
      return;
    }
    landed(rowId);
    // This service just moved main, and main is what the gate configuration is read from: the
    // remembered gate set is from before the move, so drop it rather than let a display serve it
    // stale for a window (qits-1203). A release merges its own tree, which may change .config/qits/.
    // onMainMoved, below, forgets it again and re-reads it — and every open fold's approval content
    // — in the background (qits-1201); forgetting first keeps a decision racing this line honest.
    gates.forget(ask.repoId());
    // merged_at is stamped THERE and only there — one writer of that column — by asking whether main
    // at its new head contains each pending tag: this one, and any obsoleted tag that rode in with it.
    // The git host announces this merge as an SCMPublishCommit on main too, and the head listener
    // asks the same question again when it arrives; asking here as well is what keeps finalization
    // from depending on the bus being up, and the second ask is harmless because the stamp re-checks
    // merged_at under its own transaction and a request leaves RELEASED once. A check that could not
    // be made leaves this row owed, and the next sweep re-merges (`unchanged`) and asks again.
    releaseRequests.onMainMoved(ask.repoId(), outcome.sha());
    LOG.infof(
        "The released tag %s of %s reached %s (%s)",
        ask.tagName(), ask.repoId(), ask.target(), outcome.result());
  }

  /** The attempt landed: the row keeps no stale reason for a failure it recovered from. */
  private void landed(String rowId) {
    QuarkusTransaction.requiringNew()
        .run(() -> pendingTags.findByIdOptional(rowId).ifPresent(row -> row.mergeDetail = null));
  }

  /**
   * The attempt did not land: the reason goes on the row, the row stays owed, and the sweep asks
   * again.
   *
   * <p>Loud on a conflict every time, and loud once on anything else — a git host that is down for
   * ten minutes is twenty sweeps, and twenty ERRORs about one outage is a log nobody reads.
   */
  private void failed(String rowId, String what, String detail, boolean conflict) {
    boolean first =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags
                        .findByIdOptional(rowId)
                        .map(
                            row -> {
                              boolean changed = !detail.equals(row.mergeDetail);
                              row.mergeDetail = detail;
                              return changed;
                            })
                        .orElse(false));
    if (conflict) {
      LOG.errorf(
          "A released tag CANNOT be merged into main and that is an anomaly, not traffic (%s): %s",
          what, detail);
    } else if (first) {
      LOG.errorf("A released tag is owed main and the merge did not apply (%s): %s", what, detail);
    } else {
      LOG.warnf("Still owed main (%s): %s", what, detail);
    }
  }

  private static String detailOf(BackingBranchMerger.Outcome outcome, String target) {
    if (outcome.result() == BackingBranchMerger.Result.CONFLICT) {
      return "The release conflicts with "
          + target
          + ": "
          + outcome.conflicts().stream()
              .map(BackingBranchMerger.Conflict::path)
              .collect(Collectors.joining(", "));
    }
    return outcome.detail() == null ? "The git host could not be asked" : outcome.detail();
  }

  // -----------------------------------------------------------------------------------------------
  // What the released tree declares — ONE listing, and the only copy of the reading
  // -----------------------------------------------------------------------------------------------

  /**
   * Which post-release gates a released tag declares, or the fact that its tree could not be read.
   *
   * <p>Both questions come out of <b>one</b> listing on purpose. They used to be one question
   * (deployability) and are now two, and asking them separately would double this service's git-host
   * traffic per sweep for two membership tests on the same list of paths.
   *
   * @param readability whether the tree was read at all; the two failure words are kept apart for
   *     the reason stated on {@link Readability#UNREADABLE}
   * @param publishes the tree declares a release pipeline, so the publish gate applies
   * @param deploys the tree declares {@link #DEPLOYMENTS_MANIFEST}, so the deployment gate applies
   * @param detail why it could not be read, in the answering side's words — null when it was read
   */
  record ReleasedTree(Readability readability, boolean publishes, boolean deploys, String detail) {

    ReleasedTree(Readability readability, boolean publishes, boolean deploys) {
      this(readability, publishes, deploys, null);
    }

    static ReleasedTree unread(Readability readability, String detail) {
      return new ReleasedTree(readability, false, false, detail);
    }

    boolean read() {
      return readability == Readability.READ;
    }
  }

  /**
   * Whether the released tree could be read. Neither failure is ever an answer about the release —
   * "could not ask" resolving to "declares nothing" would merge a commit to {@code main} on no gate
   * at all.
   */
  enum Readability {
    READ,
    /** The git host could not be asked. Retrying is exactly what fixes it. */
    UNKNOWN_FOR_NOW,
    /** The git host answered, and its answer was a refusal that will not change: settle. */
    UNREADABLE
  }

  /**
   * What does this release declare? Read as the released tag's own tree, through the git host, and
   * nowhere else.
   *
   * <p><b>The tree rather than the file.</b> {@code ReleaseGitHost.file} answers "failed" for a blob
   * that is absent, one that is binary and a rev that does not resolve alike, and the difference
   * between "this repository declares nothing" and "the git host could not tell us" is the whole
   * decision here. A tree listing separates them: a successful listing without the path is an
   * answer, and an unsuccessful one is not an answer at all.
   *
   * <p>A refusal that is <b>not</b> about the moment — a tag the git host does not know — is kept
   * apart as {@link Readability#UNREADABLE} even though {@link #advance} treats the two alike today:
   * the same bytes really would fail identically forever, and only the volume of the retry
   * distinguishes them. Neither is ever read as an answer.
   *
   * <p><b>The one question asked elsewhere, and only where the listing already said the file is
   * there</b>: where the tree carries {@link #RELEASE_SLOT_CONFIG}, <b>qits-ci</b> is asked whether
   * a release run exists for this tag ({@link PublishRuns}). The file is not opened here at all any
   * more, and that is the 2026-09-16 correction rather than a tidy-up. This class used to read it
   * for a non-blank {@code archetype:} and call that the publish gate — but naming an archetype says
   * only that qits-ci composes <em>something</em>, and only a composition carrying a {@code
   * release:} slot produces a run at a tag. The {@code spa-frontend} and {@code cli} archetypes
   * deliberately carry none (an SPA publishes nothing; the consuming service builds the bundle into
   * its own image), so every such release stamped a gate no run would ever answer and its {@code
   * main} stopped moving — qits-observability-frontend, found stuck in RELEASED with a PENDING
   * publish gate. <b>The answer is not reachable from here</b>: the archetype lives at the wrapper
   * repository's {@code main}, and the repository's own file may override the {@code release:} slot
   * wholesale, so the composer is the only honest reader. See {@link PublishRuns}.
   *
   * <p><b>"Could not ask" is not an answer, and is never {@code false}.</b> An unresolvable port, an
   * unset address, an unreachable qits-ci and a 503 all come back empty and make the whole released
   * tree {@link Readability#UNKNOWN_FOR_NOW} — exactly what an unreadable tree does, and for the
   * identical reason: reading a missing answer as "this release publishes nothing" would merge a tag
   * to {@code main} whose publish was never checked, and {@code main} cannot be taken back. A
   * release held one sweep longer costs thirty seconds.
   *
   * <p><b>Its failures are logged at DEBUG</b>, because the catch-up asks about the same row on
   * every sweep; each carries its words back in {@link ReleasedTree#detail}, and {@link #advance}
   * says them once per outage.
   */
  private ReleasedTree releasedTree(String repoId, String version) {
    if (!gitHosts.isResolvable()) {
      LOG.debugf("No git host is configured, so what %s declares cannot be read", repoId);
      return ReleasedTree.unread(Readability.UNKNOWN_FOR_NOW, "no git host is configured");
    }
    String rev = "refs/tags/" + version;
    ReleaseGitHost host = gitHosts.get();
    ReleaseGitHost.Answer<List<String>> tree;
    try {
      tree = host.tree(repoId, rev);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not be read as an answer.
      LOG.debugf(e, "The git host threw reading the tree of %s at %s", repoId, version);
      return ReleasedTree.unread(Readability.UNKNOWN_FOR_NOW, "the git host threw: " + e);
    }
    if (!tree.ok()) {
      LOG.debugf(
          "Could not read the tree of %s at %s (%s): %s",
          repoId, rev, tree.retryable() ? "retryable" : "final", tree.detail());
      return ReleasedTree.unread(
          tree.retryable() ? Readability.UNKNOWN_FOR_NOW : Readability.UNREADABLE,
          "reading the tree at " + rev + ": " + tree.detail());
    }
    List<String> paths = tree.value();
    boolean deploys = paths.contains(DEPLOYMENTS_MANIFEST);
    if (!paths.contains(RELEASE_SLOT_CONFIG)) {
      return new ReleasedTree(Readability.READ, false, deploys);
    }
    if (!publishRuns.isResolvable()) {
      LOG.debugf(
          "%s is declared at %s of %s and no qits-ci is configured to say whether it runs a release"
              + " for it",
          RELEASE_SLOT_CONFIG, rev, repoId);
      return ReleasedTree.unread(
          Readability.UNKNOWN_FOR_NOW, "no qits-ci is configured to say whether it runs a release");
    }
    Optional<Boolean> declared;
    try {
      declared = publishRuns.get().declaredFor(repoId, rev);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not be read as an answer.
      LOG.debugf(e, "qits-ci threw being asked about the release phase of %s at %s", repoId, rev);
      return ReleasedTree.unread(Readability.UNKNOWN_FOR_NOW, "qits-ci threw: " + e);
    }
    if (declared == null || declared.isEmpty()) {
      LOG.debugf(
          "qits-ci could not say whether %s of %s has a release run; %s stays ungated",
          rev, repoId, version);
      return ReleasedTree.unread(
          Readability.UNKNOWN_FOR_NOW, "qits-ci could not say whether " + rev + " has a release run");
    }
    return new ReleasedTree(Readability.READ, declared.get(), deploys);
  }

  // -----------------------------------------------------------------------------------------------
  // Correlation
  // -----------------------------------------------------------------------------------------------

  /**
   * Which pending released tag a deployed {@code (application, version)} is, or null when none is.
   *
   * <p>Three answers and all three are ordinary. <b>No row</b> is a version this service did not
   * release — every deployment on the platform passes through here — or one whose merge already
   * landed, and both are a DEBUG and a return. <b>One row</b> is the answer. <b>Several rows</b> is
   * the same calver held by two repositories, which the platform's stamp makes vanishingly unlikely
   * and does not make impossible; the application name breaks the tie, and where it cannot, nothing
   * is merged and the rows stay visibly unfinished. A wrong {@code main} is not recoverable and a
   * late one is.
   */
  private Owed correlate(String applicationName, String version) {
    return correlate(applicationName, version, null);
  }

  /**
   * The same, for an event that may name a variant (qits-2296). The version is still the whole
   * key; only the tie-break changes. A variant's application ({@code qits-edge-private}) is not
   * the main application a repository answers to, so the tie is first tried with the variant's
   * suffix taken off ({@code qits-edge}), and where that does not single one out, with the
   * releases' own listings: the repository whose release deployed an application of that name.
   * An unbreakable tie still merges nothing.
   */
  private Owed correlate(String applicationName, String version, String variant) {
    if (version == null || version.isBlank()) {
      return null;
    }
    String application = mainApplicationOf(applicationName, variant);
    record Candidates(int rows, List<Owed> open, List<Owed> named) {}
    Candidates found =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<ReleasedTagPendingMerge> rows = pendingTags.listByTag(version.trim());
                  List<ReleasedTagPendingMerge> open =
                      rows.stream()
                          .filter(
                              row ->
                                  row.mergedAt == null
                                      && row.abandonedAt == null
                                      && row.declinedAt == null)
                          .toList();
                  List<ReleasedTagPendingMerge> named =
                      open.size() < 2
                          ? open
                          : open.stream().filter(row -> answersTo(row.repoId, application)).toList();
                  return new Candidates(
                      rows.size(),
                      open.stream().map(ReleaseFinalization::owedOf).toList(),
                      named.stream().map(ReleaseFinalization::owedOf).toList());
                });
    if (found.open().isEmpty()) {
      LOG.debugf(
          "Nothing here owes main for version %s (%d released rows carry that tag)",
          version, found.rows());
      return null;
    }
    if (found.open().size() == 1) {
      return found.open().get(0);
    }
    List<Owed> named = found.named();
    if (named.size() != 1 && !isBlank(variant) && !isBlank(applicationName)) {
      named =
          found.open().stream().filter(owed -> releaseDeploys(owed, applicationName)).toList();
    }
    if (named.size() == 1) {
      LOG.infof(
          "Version %s is pending in %d repositories; the application name %s names one of them",
          version, found.open().size(), applicationName);
      return named.get(0);
    }
    LOG.errorf(
        "Version %s is pending a merge to main in %d repositories and the application"
            + " name %s tells them apart in %d of them; NOTHING is merged, because a"
            + " wrong main cannot be taken back. Merge one by hand and the rest follow.",
        version, found.open().size(), applicationName, named.size());
    return null;
  }

  /**
   * The main application a variant's application belongs to, by the deployer's naming ({@code
   * qits-edge-private} for variant {@code private} of {@code qits-edge}); the name itself where it
   * is no variant's or does not read that way.
   */
  static String mainApplicationOf(String applicationName, String variant) {
    if (applicationName == null || variant == null || variant.isBlank()) {
      return applicationName;
    }
    String suffix = "-" + variant.trim();
    return applicationName.endsWith(suffix) && applicationName.length() > suffix.length()
        ? applicationName.substring(0, applicationName.length() - suffix.length())
        : applicationName;
  }

  /** Whether {@code owed}'s release deployed an application named {@code applicationName}. */
  private boolean releaseDeploys(Owed owed, String applicationName) {
    if (!deploymentRequests.isResolvable()) {
      return false;
    }
    try {
      return deploymentRequests
          .get()
          .forReleaseWithVariants(owed.repoId(), owed.tagName())
          .map(
              rows ->
                  rows.stream().anyMatch(row -> applicationName.equals(row.applicationName())))
          .orElse(false);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static Owed owedOf(ReleasedTagPendingMerge row) {
    return new Owed(row.id, row.repoId, row.tagName);
  }

  /**
   * Whether a repository is plausibly what an application was built from. The platform's own
   * grammar and nothing cleverer: the application {@code qits-ci} is built from {@code
   * qits-ci-service}, a repository with no role suffix answers to its own name, and this is only
   * ever asked to break a tie between rows that already share a version.
   */
  private boolean answersTo(String repoId, String applicationName) {
    if (applicationName == null || applicationName.isBlank()) {
      return false;
    }
    String application = applicationName.trim();
    return repositories
        .findByIdOptional(repoId)
        .flatMap(names::nameFor)
        .map(name -> name.equals(application) || name.startsWith(application + "-"))
        .orElse(false);
  }

  /** The repository's default branch — {@code ReleaseRequests}' reading, which is private there. */
  private String mainOf(String repoId) {
    return repositories
        .findByIdOptional(repoId)
        .map(repository -> repository.mainBranch)
        .filter(branch -> branch != null && !branch.isBlank())
        .orElse(DEFAULT_MAIN);
  }
}
