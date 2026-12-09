package eu.wohlben.qits.projects.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.projects.control.approval.ApprovalRequirement;
import eu.wohlben.qits.projects.control.approval.ApprovalRole;
import eu.wohlben.qits.projects.control.approval.ApprovalRoles;
import eu.wohlben.qits.projects.control.approval.ApprovalStanding;
import eu.wohlben.qits.projects.control.approval.Approver;
import eu.wohlben.qits.projects.control.gate.AutomationsGate;
import eu.wohlben.qits.projects.control.gate.CiVerdicts;
import eu.wohlben.qits.projects.control.gate.DeploymentRollbackGate;
import eu.wohlben.qits.projects.control.gate.FoldFailure;
import eu.wohlben.qits.projects.control.gate.GateEvaluation;
import eu.wohlben.qits.projects.control.gate.GateSubject;
import eu.wohlben.qits.projects.control.gate.LegacyGates;
import eu.wohlben.qits.projects.control.gate.ReleaseGateEvaluator;
import eu.wohlben.qits.projects.control.gate.UpstreamInFlightGate;
import eu.wohlben.qits.projects.dto.ApprovalEligibilityDto;
import eu.wohlben.qits.projects.dto.ApprovalRequirementDto;
import eu.wohlben.qits.projects.dto.CommitBuildStatusDto;
import eu.wohlben.qits.projects.dto.CommitDto;
import eu.wohlben.qits.projects.dto.FoldParentDto;
import eu.wohlben.qits.projects.dto.FoldSourceDto;
import eu.wohlben.qits.projects.dto.CommitFileChangeDto;
import eu.wohlben.qits.projects.dto.CommitFileDiffDto;
import eu.wohlben.qits.projects.dto.FeatureFreezeDto;
import eu.wohlben.qits.projects.dto.MergeConflictDto;
import eu.wohlben.qits.projects.dto.PlacementDto;
import eu.wohlben.qits.projects.dto.ReleaseAutomationDto;
import eu.wohlben.qits.projects.dto.ReleaseAutomationFailureDto;
import eu.wohlben.qits.projects.dto.ReleaseGateDto;
import eu.wohlben.qits.projects.dto.ReleaseQualityGateDto;
import eu.wohlben.qits.projects.dto.ReleasePipelineDto;
import eu.wohlben.qits.projects.dto.ReleasePreRunDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestApprovalDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestChangesDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestDependencyChangesDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestCommitsDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestItemDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestSourceDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestSourceMoveDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestWorkItemDto;
import eu.wohlben.qits.projects.dto.SubmoduleChangesDto;
import eu.wohlben.qits.projects.dto.SubmoduleRefDto;
import eu.wohlben.qits.projects.entity.ReleasePipelineRun;
import eu.wohlben.qits.projects.entity.ReleasePriority;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestApproval;
import eu.wohlben.qits.projects.entity.ReleaseRequestAutomationWaiver;
import eu.wohlben.qits.projects.entity.ReleaseRequestUpstreamOverride;
import eu.wohlben.qits.projects.entity.ReleaseRequestSource;
import eu.wohlben.qits.projects.entity.ReleaseRequestSourceMove;
import eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import eu.wohlben.qits.projects.error.BadRequestException;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.error.NotFoundException;
import eu.wohlben.qits.projects.persistence.ReleaseRequestApprovalRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestAutomationWaiverRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestUpstreamOverrideRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestParticipantRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestSourceRepository;
import eu.wohlben.qits.projects.persistence.ReleaseRequestSourceMoveRepository;
import eu.wohlben.qits.projects.persistence.ReleasedTagPendingMergeRepository;
import eu.wohlben.qits.projects.persistence.RepositoryNameRepository;
import eu.wohlben.qits.projects.persistence.RepositoryRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The release-request state machine: N sources folded onto a backing branch, settled by quality
 * gates, executed when they pass. The reason the build-status ledger lives in this service — a
 * verdict arrives, the ledger row is written, and the matching requests resolve in the same
 * consumption.
 *
 * <h2>A request is an octopus merge</h2>
 *
 * <p>Its participants are the <b>named branches</b> on it ({@code main} is implied by every create,
 * and more are added later) plus the <b>implicit tag sources</b>: every released tag of the
 * repository not yet merged to {@code main}. The implicit set is what makes each release a superset
 * of the releases still in flight — a release is a tag and {@code main} is finalized only after the
 * deployment, so between those two moments a request that did not fold the tag in would be a step
 * backwards from what is already shipping.
 *
 * <p><b>A repository has at most one open request, whatever its archetype.</b> Every ask joins the
 * request already open as a further named source, and asking again for a branch that already
 * participates answers that request — so a night of work on one repository is one tag, one build,
 * one approval and one deployment. {@link #request} holds the rule and the argument for it (bug
 * qits-552: it used to hold for the wrapper alone).
 *
 * <p>{@link #remerge} folds them into {@code refs/heads/release/<id>} through {@link
 * BackingBranchMerger} and stores the tip as {@code mergedSha}. <b>That fold is the re-arm</b>:
 * a new tip invalidates the gates and puts the request back to PENDING, exactly as a new branch head
 * used to. Five things trigger it, and each is per-request — a shared trigger is never a shared
 * merge, and one request's fold never touches a sibling's backing branch:
 *
 * <ol>
 *   <li>the request being created, and a source being added to it;
 *   <li>a push touching any of its named branches ({@link #onBranchMoved}, off {@code
 *       SCMPublishCommit});
 *   <li><b>an automation branch found ahead of the fold</b> (qits-3606): the sweep, for a fold
 *       holding on its automations, and a join naming the branch again ask the git host whether the
 *       fold contains the branch's head, and re-fold when it does not ({@link
 *       #refoldUnfoldedAutomationHeads}). The backstop under a lost {@code SCMPublishCommit}, which
 *       left qits-deployments-service-rr-308 three hours on a fold its dependency bump had moved
 *       past (2026-12-09);
 *   <li>a sibling release JOINING the implicit set — every open request of that repository re-folds,
 *       and it is a real change;
 *   <li>pending tags LEAVING the set once {@code main} is found to contain them ({@link
 *       #onMainMoved}, after a finalization merge or a push to {@code main}) — content-idempotent,
 *       so the fold usually answers {@code unchanged} and nothing is announced.
 * </ol>
 *
 * <p><b>{@code unchanged} is not a change — when the sha it answers is the one recorded.</b> The
 * git host answers it when every head is already contained in the target: same sha, no new commit.
 * Nothing is re-armed and no {@code ReleaseRequestChanged} is dispatched, which is what makes a
 * trigger with no content behind it free. An {@code unchanged} at a <em>different</em> sha is the
 * tip an earlier fold moved the branch to and whose answer was lost — the call failed after the ref
 * had already moved — and it is recorded and re-armed like any move (qits-1565). A fold that
 * cannot be made at all is {@code CONFLICTED} — no ref moved, the conflict stored for a person to
 * act on, and <b>no event</b>; the next fold that succeeds clears it and dispatches,
 * <em>including</em> one answering {@code unchanged}, unless that sha already carries a verdict the
 * gate can read. A fold naming a source the git host does not have ({@code 404 no-such-source})
 * REJECTS the request with {@code rejecting_gate = fold} (qits-1221) and is likewise lifted by the
 * next fold that succeeds; any other failure to fold is a fact about the moment and leaves the state
 * where it was.
 *
 * <h2>The gate set</h2>
 *
 * <p><b>A request is gated by every quality gate its repository configures, and by no other.</b>
 * {@link ReleaseGates} answers which those are, read from the repository's {@code main} and never
 * from the fold, so a change cannot alter the rules it is judged by. Configured means required: a
 * repository declaring all three passes all three, and one declaring none has nothing to wait on —
 * which is not the same as unreviewed, because pressing release is still a person's act.
 *
 * <p>Two of the three are asked here. The <b>deployment</b> gate cannot be: a deployment cannot
 * happen before the release it deploys, so it is not a wait in front of the tag at all but the rule
 * that a release is not finished until its deployment is live — {@link ReleaseFinalization}, which
 * this epic named and did not change.
 *
 * <p><b>A gate set that could not be read holds the request and is never an empty one.</b> "Could
 * not ask" resolving to "no gates" would release something unreviewed, so an unknown set is PENDING
 * with a sentence saying so, and never a rejection either: nothing was refused.
 *
 * <h2>The CI gate</h2>
 *
 * <p><b>It applies where {@code .config/qits/release.yml} on main names an {@code archetype:}</b>,
 * which is almost every repository here — qits-ci composes the QA pipeline from that archetype — and
 * where it applies it is unchanged. A PENDING request becomes READY when, for its {@code
 * mergedSha}:
 *
 * <ol>
 *   <li><b>No verdict is red.</b> One red verdict is a REJECTED request, immediately — nothing to
 *       wait for. It is only ever read once the fold's <b>pre-run</b> is done (see "The pre-run"
 *       below): before that no QA run was asked for, so a verdict at that sha answers nothing this
 *       request started and the automations gate holds in front of it.
 *   <li><b>A verdict is green.</b> <b>No verdict is not a pass</b>: the request stays PENDING and
 *       the sweep asks again, for as long as it takes. A repository that <em>declares</em> a
 *       pipeline and whose pipeline never materializes therefore cannot release, and that is what a
 *       release gate is <em>for</em>. What changed is only which repositories are asked: one that
 *       declares no recipe has no verdict coming and is not held for one.
 *   <li><b>No run is still queued or running</b>, where qits-ci can be asked. The ledger cannot see
 *       those (only terminal runs announce), so {@link ActiveBuilds} asks; a second pipeline still
 *       grinding on the same fold could still come back red, and a positive count holds the
 *       request. An answer that cannot be had does <b>not</b> hold a vouched sha back — the green
 *       verdict is the gate, the probe only ever narrows it and never satisfies one.
 * </ol>
 *
 * <p><b>There was a fourth arm and it was a hole.</b> A sha nothing vouched for used to pass
 * vacuously once a settle window had lapsed, on the theory that a repository with no CI must still
 * be releasable. What it actually did — QA runs are created over the bus and executed by one serial
 * runner, so the active-runs probe answers 0 while a run is still being accepted — was wave releases
 * through in under two minutes, before their QA runs had executed at all (measured 2026-09-04). The
 * window is gone, with the property that configured it.
 *
 * <p>A request with no {@code mergedSha} yet is gated on nothing and stays PENDING: the fold has not
 * been computed, so there is no content to have an opinion about.
 *
 * <p><b>The merged sha is the correlation key, in both directions.</b> Only a verdict naming the
 * request's <em>current</em> fold can flip it — one for a superseded merge matches no request and is
 * simply not read — and the ledger rows of superseded merges are kept rather than deleted, because
 * they are the record of what was built. That is what makes the gate safe without anybody stopping
 * the runs, which in turn is what lets the run cancellation a re-fold asks for be best effort: it
 * frees a build agent, it does not decide anything. See {@link #evaluate(String, String)} and {@link
 * QaRunCancellations}.
 *
 * <h2>The pre-run (qits-1133)</h2>
 *
 * <p><b>The release-request automations run BEFORE QA, and QA is asked for once per fold.</b> Every
 * fold first asks qits-maintenance where its automations stand ({@link #refreshAutomations}); a fold
 * whose automations still have work to do is announced {@code preRun=PENDING}, which qits-ci builds
 * nothing for, because an automation's commit will re-fold the request and cancel that build. Once
 * every applicable automation is FRESH or waived at the fold — or none applies — {@link #evaluate}
 * announces {@code preRun=DONE}, at most once per sha ({@code qa_announced_sha}, V40), and that is
 * the announcement qits-ci starts QA on. The stamp is written before the publish and given back by
 * compare-and-set when the publish throws, so a refused announcement is made again on the next
 * sweep; what remains unrecoverable is a process dying between the stamp's commit and the publish,
 * or {@code QitsEventBus} swallowing an event it could neither deliver nor put in its outbox (it
 * logs and never throws, so this side cannot see it) — those lose one DONE until the next re-fold.
 * So in {@link #evaluate} the automations gate is asked FIRST, ahead of the CI gate. <b>A failed
 * automation REJECTS the request</b> (qits-1199), as a red CI gate does, once nothing at the fold is
 * still in flight — with {@code rejecting_gate = automations} (V43) and the note kept, so the gate
 * and the automations rows go on showing the failure. Three things answer it: a push re-arms it; a
 * re-run that comes back fresh (or is running again) reopens it at the same fold — the sweep's
 * re-read, or the re-run door's own; and a person's waiver of the fold reopens it. None of the three
 * ever reopens a red build or a decline ({@link #reopenAutomationRejection}). A source moving
 * during the pre-run re-folds and restarts it; one moving during QA cancels QA ({@link #cancel}) and
 * restarts the pre-run rather than going straight back to QA.
 *
 * <p><b>Except an automation's own branch, whose move during QA is OWED rather than made</b>
 * (qits-1570). qits-maintenance commits onto {@code maintenance/automations/<kind>/<request>} once
 * per member release, so during a release wave every one of those commits re-folded the request,
 * cancelled its QA and lapsed its approval, and the request never reached READY (qits-qits-rr-190
 * went green five times). While the current fold is in flight ({@link #foldInFlight}: QA announced
 * at it with no verdict yet, or green and waiting on its approval) such a move only stamps {@link
 * ReleaseRequest#refoldOwedAt}; the owed re-fold is made once the fold is no longer in flight — a red
 * verdict, a decline, QA un-announced, the sweep as the backstop ({@link #payOwedRefold}) — and never
 * for a request that went READY, whose release ships the fold that was gated. The commit the move
 * brought is not lost then: the release finds the branch's head outside the tagged fold and hands
 * the branch on to the next request (qits-3592). Every other move, and every other re-fold cause,
 * re-folds at once exactly as before and pays what was owed with it.
 *
 * <p><b>A re-fold owed because it could not be made is not forgiven</b> (qits-1852). One the git
 * host could not make ({@link #FOLD_UNREACHABLE}, qits-1850) or one waiting for a fresh source's
 * push ({@link #AWAITING_PUSH}, qits-1751) says the fold being gated lacks a source the request
 * names, so {@link #evaluate} holds the request PENDING in front of READY however green that fold
 * is, and a READY request whose re-fold fails either way goes back to PENDING owing it. Only the
 * automation's owed re-fold is dropped at READY.
 *
 * <h2>The approval gate</h2>
 *
 * <p><b>Some releases need a person to say yes, and that is a gate of its own rather than a clause
 * of the CI one.</b> Where {@link ApprovalPolicy} says this request has to be approved — {@code
 * manual-review: true} in its repository's {@code .config/qits/release-requests.yml}, or a fold that
 * changes the repository's own {@code .config/qits/} — a request does not become READY until
 * somebody has decided about it. The decision is a {@link
 * eu.wohlben.qits.projects.entity.ReleaseRequestApproval} row: APPROVED lets it through, DECLINED
 * rejects it with the decider's own sentence, and no row at all holds it PENDING saying so.
 *
 * <p><b>It stands alone.</b> A repository that configures approval and no CI gate reaches this
 * question with no build having gone green first, which is the whole point of a set: a repository
 * whose graduation is a person reading a diff would otherwise wait forever on a verdict nothing was
 * ever going to produce.
 *
 * <p><b>It is correlated to {@code mergedSha}, exactly as the build gate is, and that is what makes
 * it cost nothing to invalidate.</b> A decision names the fold it was made about, so anything that
 * re-folds this request lands a new sha and the old decision stops matching — no column to clear, no
 * path that has to remember to clear it, and no way for an approval of one content to authorise
 * another. Pushing a fix onto a declined request is the ordinary way to answer it, the same move
 * that answers a red build.
 *
 * <p><b>Nothing about it is stored on the request.</b> Whether approval is required is asked of
 * {@link ApprovalPolicy} on every evaluation and on every read, and the decision is read out of the
 * approval table at the current sha. That is deliberate rather than incidental: the policy is a seam
 * whose rule is going to change, and a stored answer would leave the requests that are already open
 * holding the old one. What the API answers is derived the same way, for the same reason — see
 * {@link ReleaseRequestDto}.
 *
 * <p><b>Its rule is the repository's own configuration or the request's own content, and that is
 * what the placeholder became.</b> {@link ApprovalPolicy} tested the archetype until the gate set
 * landed — the wrapper was the population that needed a person first — and it reads {@code
 * manual-review} and the fold's changes to {@code .config/qits/} now, so approval has stopped being
 * about being a wrapper at all. The wrapper still requires it, because its own {@code main} says so.
 *
 * <p><b>The decision arrives through {@link #approve} and {@link #decline}, and both name the fold
 * they are about.</b> The stated {@code mergedSha} is what makes an approval a statement about
 * content rather than about a request: a page left open while somebody pushed must not sign off an
 * estate its reader never saw, so a stale sha is refused with the current one in the message. Both
 * doors then ask the gate again outside their own transaction, so an approval releases on the click
 * and a decline rejects on it, rather than at the sweep's next pass. {@link #approvals} is the trail
 * they leave.
 *
 * <p><b>An approved fold is closed to new branches</b> (qits-2526). Because a decision names its
 * fold, every join re-folds the request and voids an approval just given, so a PENDING or READY
 * request whose newest decision at its {@code mergedSha} is APPROVED ({@link #joinLocked}) behaves as
 * frozen for joiners: the create door queues a new branch behind it ({@link #place}) and the sources
 * door refuses one with a 409 that says where to go ({@link #join}), except {@code main} and the
 * request's own automation branches. It is derived from the approval table like everything else
 * here, so the re-fold that lapses the approval lifts it too.
 *
 * <p><b>Where both gates apply, both must pass, and their order relative to each other is not a
 * rule.</b> It is asked last here for a reason that is a convenience rather than a law: a red
 * verdict rejects the request before anybody is asked, so nobody is put in front of a fold CI has
 * already failed, and the most expensive thing a gate can waste is a person's attention. What is
 * <em>not</em> true any more is that approval sits <em>behind</em> the CI gate — a repository with no
 * CI gate reaches it with nothing in front of it, which is exactly what "stands alone" means. A
 * <b>decline is not an unattended-gate ticket</b> for the mirror-image reason: a person just said
 * no, so by definition somebody is watching, and {@link UnattendedGateTickets} stays wired to red
 * builds and failed automations alone (qits-1561).
 *
 * <h2>The release</h2>
 *
 * <p><b>Execution happens off every other thread.</b> A READY request is handed to the one-thread
 * {@code release-request-worker}: the resolution runs under the bus consumption and the sweep on a
 * scheduler thread, and the release is several HTTP round trips neither may sit on. The worker
 * re-reads the row, so a request executed twice over is settled by the first arrival.
 *
 * <h2>The tag is not the end</h2>
 *
 * <p><b>A request stays open until the release is FINALIZED</b> (ticket b27384a3). RELEASED means
 * the tag is cut, and what it released has still to publish, to deploy and to reach {@code main} —
 * {@link ReleaseFinalization} is where those two gates and that merge live, and {@link
 * #onMainMoved} — {@code main} found to contain the tag — is where the request finishes. Three
 * rules follow here:
 *
 * <ul>
 *   <li><b>RELEASED is in {@link ReleaseRequestRepository#OPEN} and not in {@link
 *       ReleaseRequestRepository#UNRELEASED}.</b> It is open — a listing shows it, its gates keep
 *       reporting — and it is past changing: nothing re-folds it, no source may be added and nobody
 *       may approve it. Every write path in this class reads the second set.
 *   <li><b>A new request waits behind a release in flight, and supersedes only a red one</b>
 *       (qits-1471). FINALIZATION is the green light, not the tag: while an earlier release of the
 *       same repository is still publishing or deploying, the fresh request runs every gate and
 *       then stays PENDING, saying which release it waits for, until that one finalizes. Only a
 *       release that went red — its publish run FAILED, or its deployment failed and never went
 *       live — is made OBSOLETE, because nothing will ever finish it and the fresh fold already
 *       contains its tag. See {@link #releasedSiblingsOf} and {@link #obsolete}.
 *   <li><b>Nothing here decides a post-release gate.</b> A publish verdict and a deployment are
 *       {@link ReleaseFinalization}'s to read; this class learns the outcome when a tag reaches
 *       {@code main}.
 * </ul>
 *
 * <p>What {@link ReleaseExecutor} does is stamp a calver, rewrite the manifests at the fold, commit
 * them onto the backing branch, <b>tag</b> that commit, delete the branches the release consumed and
 * announce {@code SCMRelease}. There is no push to {@code main} in it: a release is a tag, and
 * {@code main} is finalized after the deployment. This class's own share of that is the bookkeeping
 * — {@link #recordReleasedTag} puts the new tag in the repository's implicit source set and re-folds
 * every <em>other</em> open request, so each of them is a superset of what is already shipping.
 */
@ApplicationScoped
public class ReleaseRequests {

  private static final Logger LOG = Logger.getLogger(ReleaseRequests.class);

  /** The fallback default branch, for a repository row that names none. */
  private static final String DEFAULT_MAIN = "main";

  @Inject ReleaseRequestRepository requests;

  @Inject ReleaseRequestSourceRepository sources;

  /** Every source moved out of a request into the one queued after it (qits-1665, V71). */
  @Inject ReleaseRequestSourceMoveRepository sourceMoves;

  /** Announces each such move after its commit, as {@code ReleaseRequestSourceMoved}. */
  @Inject Instance<ReleaseRequestSourceMoveAnnouncer> sourceMoveAnnouncers;

  /**
   * Who took part in each request (qits-1673): written on every ask and on every source an internal
   * path adds, never deleted, and what {@link #isUnattended} and the failure notices read.
   */
  @Inject ReleaseRequestParticipantRepository participants;

  /** What each request is about, and the text that replaced the typed summary (qits-1673). */
  @Inject ReleaseRequestItems items;

  @Inject ReleasedTagPendingMergeRepository pendingTags;

  /**
   * The approval gate's two halves — the policy that says whether a person has to be asked, and the
   * rows that say what one answered. Both are read on every evaluation and on every read of a
   * request, and neither is cached: see the approval gate in this class's javadoc for why nothing
   * about it may be stored on the request row.
   */
  @Inject ApprovalPolicy approvalPolicy;

  /** The rest of the owner's rule for a delivery-desk approval (epic qits-1440). */
  @Inject DeskApprovalPolicy deskApprovals;

  /**
   * Whether a source's branch is a feature, stamped on its row (epic qits-1580). Asked <b>before</b>
   * the transaction that adds the row: it reads the epics database in transactions of its own, and
   * the create holds the repository's row lock while it runs.
   */
  @Inject FeatureBranches featureBranches;

  @Inject ReleaseRequestApprovalRepository approvals;

  /** Approval roles written down and read back, with project slugs (epic qits-1038). */
  @Inject ApprovalRoles approvalRoles;

  /** What is announced about each approval requirement, once per state (epic qits-1038). */
  @Inject ApprovalNotices approvalNotices;

  /**
   * Which gates this repository configures — resolved per request from its {@code main}, never stored
   * on a request (a display's copy is stored per repository, see {@link #render}), and the thing every
   * arm of {@link #evaluate} is now a member of. It is this module's own bean rather than a port: what
   * is behind a port is the git host it reads through.
   */
  @Inject ReleaseGates gates;

  /**
   * Reads the approval question's content half in the background and writes it onto the request, so
   * that {@link #render} reads only the row — see {@link #render}.
   */
  @Inject ApprovalContentRecorder contentRecorder;

  @Inject ReleaseGateEvaluator gateEvaluator;

  /** qits-deployments, asked by a single-request read for the rollback gate. */
  @Inject Instance<DeploymentRequests> deploymentRequests;

  /**
   * The automations gate's halves, in the approval gate's own shape one field up — the thing that
   * asks qits-maintenance where a fold's automations stand, the memory of what the last ask
   * established about the fold it established it for, and the durable waivers a person can give
   * one fold. The first two are this module's own beans rather than ports: the port is {@link
   * ReleaseRequestAutomations}, and it is behind {@link AutomationRefresh} where its absence is a
   * decision made once rather than at every call site here.
   */
  @Inject AutomationRefresh automationRefresh;

  @Inject AutomationLedger automationLedger;

  @Inject ReleaseRequestAutomationWaiverRepository waivers;

  /** A person's overrides of gate 3, one per (request, upstream request) (qits-914). */
  @Inject ReleaseRequestUpstreamOverrideRepository upstreamOverrides;

  /** The re-run door's way out; the trigger and the read go through {@link #automationRefresh}. */
  @Inject Instance<ReleaseRequestAutomations> automationPort;

  @Inject RepositoryRepository repositories;

  @Inject RepositoryNameRepository names;

  @Inject BuildStatusLedger ledger;

  /** Recovers a QA verdict whose frame never reached the ledger (qits-3609). */
  @Inject LostVerdicts lostVerdicts;

  /**
   * What a red run's reports found (qits-1920, qits-1940), asked of qits-ci once per red verdict
   * before the gate transaction opens — see {@link #findingsOf}. Absent is "nothing more to say".
   */
  @Inject Instance<CiRunLineage> ciRuns;

  /**
   * The live position of this request's phase runs, and the thing that draws them beside the gates.
   *
   * <p>Both are this module's own beans rather than ports, and both are <b>read-only</b> from here:
   * the mirror is written by a bus consumption of its own. Every gate is still settled by the fields
   * above — the ledger, the approval table, the released tag's row. <b>The one decision path that
   * reads the mirror is a hold, never a pass</b> (qits-1731): a red verdict does not reject, and a
   * run's start reopens a CI rejection, while a newer QA run of the request's own is building the
   * same fold ({@link ReleasePipelineRuns#buildingAgain}, {@link #onOwnRunStarted}). A mirror that
   * fell behind therefore delays a rejection by its lag and can never release anything.
   */
  @Inject ReleasePipelineRuns pipelineRuns;

  @Inject ReleasePipelineAssembler pipelineAssembler;

  /**
   * The mirror-backed git reader, for the one question this class answers out of a repository rather
   * than out of its own tables: what a fold brought in. Not an {@code Instance} — it is this
   * module's own bean and not a port, and the mirror it reads is cloned on first use.
   */
  @Inject CommitService commits;

  /** What the fold's dependency bumps moved, asked of qits-maintenance (qits-2995). */
  @Inject ReleaseDependencyChanges dependencyChanges;

  /**
   * The shared by-name resolution a gitlink's label needs. Not a second spelling of it: {@link
   * WrapperReconcileService#view} joins a wrapper's manifest to this project's rows through exactly
   * this method, and a copy here would let the components list and a release's change list disagree
   * about which repository a submodule is.
   */
  @Inject RepositoryService repositoryService;

  @Inject ObjectMapper json;

  @Inject Instance<ActiveBuilds> activeBuilds;

  @Inject Instance<ReleaseExecutor> executors;

  @Inject Instance<BackingBranchMerger> mergers;

  @Inject Instance<ReleaseRequestAnnouncer> announcers;

  /** Every state write goes through it, so every real change is announced (qits-1153). */
  @Inject ReleaseRequestStates states;

  /** Allocates each new request's per-repository number (qits-1158). */
  @Inject ReleaseRequestNumbers numbers;

  @Inject Instance<QaRunCancellations> cancellations;

  @Inject Instance<ReleasedBranchWorkspaces> releasedBranchWorkspaces;

  @Inject Instance<DownstreamComponents> downstreamComponents;

  /** Every closure answer is remembered here for gate 3 (epic qits-897). */
  @Inject UpstreamClosures upstreamClosures;

  /** Gate 3's facts: the open requests upstream of a request, and which of them is building. */
  @Inject UpstreamRequests upstreamRequests;

  /** Gate 3's triggers: a request that moved has its downstream requests evaluated again. */
  @Inject DownstreamReevaluation downstreamReevaluation;

  @Inject Instance<UnattendedGateTickets> gateTickets;

  /**
   * Where each branch stands (qits-1719): every point below where a named branch joins, moves,
   * fails, conflicts, is withdrawn, releases or goes live writes it there, inside the transaction
   * that took the step, and {@code BranchDeliveryChanged} follows the commit.
   */
  @Inject BranchDeliveries deliveries;

  /**
   * Tells the work item behind a request withdrawn by a branch deletion that it was, and whether
   * anything was lost (qits-1671) — see {@link #onBranchDeleted}. Optional: absent is a no-op.
   */
  @Inject Instance<ReleaseRequestWithdrawalComments> withdrawalComments;

  /**
   * Told when a wrapper branch is deleted with nothing left to add to main (qits-150), so the
   * ticket it names goes DONE. Optional like every port here.
   */
  @Inject Instance<WrapperBranchEndings> wrapperEndings;

  /** Asked whether a caller's transaction is active — see {@link #closeGateTicket}. */
  @Inject Instance<TransactionSynchronizationRegistry> transactions;

  /**
   * The two hops a <b>rerun</b> of a phase goes out through — qits-ci for the QA and publish runs,
   * qits-deployments for the deployment. Optional like every other port here; absent is a 503 at the
   * door rather than a silent no-op, because a rerun is a button somebody pressed.
   */
  @Inject Instance<PipelinePhaseReruns> phaseReruns;

  @Inject Instance<DeploymentRedeploys> redeploys;

  /** Asked whether {@code main} contains a pending tag — see {@link #onMainMoved}. */
  @Inject Instance<ReleaseGitHost> gitHosts;

  /**
   * The principals that are <b>machines</b>, and therefore the requests nobody is waiting on: a
   * request whose participants are all named here is unattended ({@link #isUnattended}). A
   * participant is the authenticated caller of an ask, never a name a body stated (qits-1673), so
   * qits-maintenance's bumps are its own machine principal's and land here, and nobody else can claim
   * to be it. Comma-separated, matched exactly, and a platform that names none simply files no
   * tickets. The key keeps the name it shipped with ({@code unattended-requesters}) although it
   * lists participants: deployments set it, and a renamed key would leave their value unread.
   *
   * <p>Configuration rather than a constant because the identity is an OIDC client name and a
   * platform may run a second robot; it is not a switch for turning the behaviour off, which is what
   * leaving the port unimplemented does.
   *
   * <p>{@code dev-qits-maintenance} is the one robot now (qits-162 finished the cutover to its own
   * deployer-provisioned idp client): the shared {@code qits-platform-maintenance} client it used to
   * sign in as is gone from every environment.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.unattended-requesters",
      defaultValue = "dev-qits-maintenance")
  List<String> unattendedRequesters;

  /**
   * <b>How long a freshly added source may be missing on the git host before the fold rejects
   * over it</b> (qits-1751). An agent commits and a daemon pushes the branch seconds later, so a
   * request created right after the commit folds before the ref exists. Inside this window, counted
   * from the source's {@link ReleaseRequestSource#addedAt}, a {@code no-such-source} is a push still
   * on its way: the request stays where it was and owes a re-fold the sweep pays ({@link
   * #AWAITING_PUSH}). Past it, the fold rejects as qits-1221 made it. Configuration so the suite can
   * set it to zero; a zero or negative value is no grace.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.missing-source-grace",
      defaultValue = "PT2M")
  java.time.Duration missingSourceGrace;

  /**
   * The {@link ReleaseRequest#refoldOwedReason} prefix of a re-fold owed because a fresh source is
   * not on the git host yet (qits-1751). Owed this way, the knock is not held for a fold in flight
   * ({@link #payOwedRefold}) and an automation's move does not defer over it ({@link
   * #deferAutomationRefold}): the fold that pays it is the one that must carry the new source.
   */
  static final String AWAITING_PUSH = "a source is not on the git host yet: ";

  /** Whether {@code row} owes its re-fold to a fresh source still on its way (qits-1751). */
  private static boolean awaitingPush(ReleaseRequest row) {
    return row.refoldOwedAt != null
        && row.refoldOwedReason != null
        && row.refoldOwedReason.startsWith(AWAITING_PUSH);
  }

  /**
   * <b>How long the sweep leaves a re-fold the git host could not make before it knocks again</b>
   * (qits-1850). A fold answered with anything but a merge or a {@code merge-conflict} is {@code
   * unreachable}, and on a request that already had a fold nothing used to ask again: the sweep
   * re-folds only a request with no fold or one owing a re-fold, so qits-projects-service-rr-427
   * sat PENDING on its old fold for hours while every re-fold crashed in qits-githost with a 500.
   * Such a fold now owes its re-fold ({@link #FOLD_UNREACHABLE}), and the sweep pays it no sooner
   * than this long after the last attempt — one fixed interval, restarted by every failed knock, so
   * a 500 that answers the same every time costs the git host one fold per interval rather than one
   * per thirty-second tick, and a passing outage still heals within it. Configuration so a
   * deployment can tune it; the suite backdates the stamp instead.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.unreachable-refold-backoff",
      defaultValue = "PT5M")
  java.time.Duration unreachableRefoldBackoff;

  /**
   * <b>How long a fold announced {@code preRun=DONE} may wait with no run at all before the sweep
   * announces it again</b> (qits-3184). DONE is announced once per sha, and nothing used to ask
   * again: on 2026-12-04 qits-githost-goservice-rr-2's announcement at c5ca09e was taken by a
   * qits-ci that could not read its release.yml and settled without a run, the qits-ci that could
   * read it deployed twenty-five minutes later, and the request waited for a CI verdict until a
   * person pushed an empty commit. The same silence follows the window the stamp names as
   * unrecoverable — a process dying between the stamp's commit and the publish. Past this interval,
   * a fold with no verdict of its own and nothing queued or running in qits-ci is announced again,
   * and every re-announcement restarts the interval. Configuration so a deployment can tune it; the
   * suite backdates {@code qa_announced_at} instead.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.qa-reannounce-after",
      defaultValue = "PT10M")
  java.time.Duration qaReannounceAfter;

  /**
   * <b>How old a fold holding on its automations must be before the sweep asks whether its
   * automation branches moved past it, and how often it asks again</b> (qits-3606). A push onto a
   * request's {@code maintenance/automations/<kind>/<request>} branch re-folds the request only
   * through {@link #onBranchMoved}, fed by {@code SCMPublishCommit}; on 2026-12-09 that event was
   * lost and qits-deployments-service-rr-308 stood three hours on fold 4b75ec2a while its
   * dependency-bump branch was at 509a4b1e — this service waiting for the automations, and
   * qits-maintenance waiting for the re-fold. The sweep's head check ({@link
   * #refoldUnfoldedAutomationHeads}) is the backstop: a fold at least this old ({@code armedAt}) and
   * not head-checked within this interval asks the git host once per automation branch. The
   * interval keeps the check off a fold whose push event is merely still on its way, and keeps it
   * to one read per branch per interval rather than per thirty-second tick. Configuration so a
   * deployment can tune it; the suite backdates {@code armed_at} instead. A zero or negative value
   * turns both guards off.
   */
  @ConfigProperty(
      name = "qits.projects.release-requests.head-check-interval",
      defaultValue = "PT2M")
  java.time.Duration headCheckInterval;

  /**
   * When the sweep last asked the git host about each request's automation heads (qits-3606), by
   * request id. In memory on purpose: a restart forgets it and costs one extra round of reads, which
   * is cheaper than a column. Pruned to the open requests on every sweep.
   */
  private final Map<String, Instant> headCheckedAt =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The {@link ReleaseRequest#refoldOwedReason} prefix of a re-fold owed because the git host could
   * not make the last one (qits-1850), followed by what it answered. Owed this way the re-fold is,
   * like {@link #AWAITING_PUSH}, not held for a fold in flight — the fold that failed was asked for
   * at once (a push, a join, a move), so the fold being gated lacks what it would have carried — but
   * it is backed off by {@link #unreachableRefoldBackoff}, and while it stands the request's detail
   * keeps the failure ({@link #waiting}).
   */
  static final String FOLD_UNREACHABLE = "the git host could not fold the sources: ";

  /** Whether {@code row} owes its re-fold to a fold the git host could not make (qits-1850). */
  private static boolean foldUnreachable(ReleaseRequest row) {
    return row.refoldOwedAt != null
        && row.refoldOwedReason != null
        && row.refoldOwedReason.startsWith(FOLD_UNREACHABLE);
  }

  /**
   * The sentence {@link #apply} writes for a re-fold owed "now" ({@link #AWAITING_PUSH} or {@link
   * #FOLD_UNREACHABLE}), rebuilt from the marker's reason: what {@link #evaluate}'s last hold names
   * (qits-1852). {@link #waiting} keeps the sentence already standing, which is this one wherever
   * the write half wrote it.
   */
  private static String owedRefoldDetail(ReleaseRequest row) {
    if (awaitingPush(row)) {
      return "The sources could not be folded yet: "
          + row.refoldOwedReason.substring(AWAITING_PUSH.length())
          + " is not on the git host; waiting for its push";
    }
    return "The sources could not be folded: "
        + row.refoldOwedReason.substring(FOLD_UNREACHABLE.length());
  }

  /**
   * The source of {@code requestId} that {@code ref} spells — {@code refs/heads/<branch>} or bare —
   * when it was added less than {@link #missingSourceGrace} ago; null when none is that fresh
   * (qits-1751). Read in the caller's transaction.
   */
  private ReleaseRequestSource freshSourceNamed(String requestId, String ref, Instant now) {
    String branch = FoldAttempt.branchOf(ref);
    if (branch == null
        || missingSourceGrace == null
        || missingSourceGrace.isZero()
        || missingSourceGrace.isNegative()) {
      return null;
    }
    Instant since = now.minus(missingSourceGrace);
    return sources.listByRequest(requestId).stream()
        .filter(source -> branch.equals(source.name))
        .filter(source -> source.addedAt != null && source.addedAt.isAfter(since))
        .findFirst()
        .orElse(null);
  }

  /**
   * The publish phase, called on the worker the instant a release lands: a repository that declares
   * no deployment has nothing to wait for and its tag is merged to {@code main} there and then.
   *
   * <p>The reverse edge — {@link ReleaseFinalization} injects this class to clear a tag out of the
   * implicit source set — makes this a cycle between two {@code @ApplicationScoped} beans, which
   * CDI's client proxies resolve. It is the honest shape: a release and its finalization are two
   * halves of one lifecycle and each has to be able to start the other.
   */
  @Inject ReleaseFinalization finalization;

  /** Re-reads a wrapper's {@code project.yml} when its {@code main} moves — see {@link #onMainMoved}. */
  @Inject WrapperReconcileService wrapperReconcile;

  private ExecutorService worker;

  /**
   * Where a wrapper's {@code project.yml} is re-read after its {@code main} moved: a thread of its
   * own, never the caller's. {@link #onMainMoved} runs inside the event funnel's transaction (the
   * head listener), and a reconcile joining that transaction poisoned it: any failure in it marked
   * the funnel's transaction rollback-only, so the frame was redelivered forever and the listener
   * behind it stopped (qits-767, 2026-10-08).
   */
  private ExecutorService wrapperConfigWorker;

  @PostConstruct
  void start() {
    wrapperConfigWorker = Executors.newVirtualThreadPerTaskExecutor();
    worker =
        Executors.newSingleThreadExecutor(
            task -> {
              Thread thread = new Thread(task, "release-request-worker");
              thread.setDaemon(true);
              return thread;
            });
  }

  @PreDestroy
  void stop() {
    worker.shutdownNow();
    wrapperConfigWorker.shutdownNow();
  }

  // ---------------------------------------------------------------------------------------------
  // The caller-facing arms
  // ---------------------------------------------------------------------------------------------

  /**
   * Create (or converge on) the repository's one open request. The fresh request's named sources
   * are the repository's default branch and {@code branch} — {@code main} is <b>implied</b> rather
   * than asked for, because a release that does not contain what is already on main is not a
   * release anybody wants; naming the default branch itself simply makes a main-only request.
   *
   * <h2>A repository converges per REPOSITORY, not per branch</h2>
   *
   * <p><b>The unit of convergence is the repository, for every archetype.</b> An ask naming a
   * branch nothing has asked about yet <b>joins</b> the request that is already open and becomes a
   * named source of it, exactly as {@link #addSource} would; asking again for a branch that already
   * participates answers that request and adds nothing to it; only when the repository has no open
   * request at all is a fresh one minted.
   *
   * <p>The reason is what a release <em>is</em>: a tag of the repository, cut from one fold. Two
   * workspaces releasing one repository on the same night are two asks about one thing, and
   * answering them with two requests gives it two tags, two builds, two approvals and two
   * deployments, each folding a different half — and the second request's fold contains the
   * first's tag only once that tag is cut, so the two race each other through qits-ci rather than
   * build on each other. The wrapper ({@link RepositoryArchetype#PROJECT}) was where this was first
   * seen, because its content is the estate; it was never only true of the wrapper (qits-552). One
   * request with many participating branches is the honest shape, and it is the shape {@link
   * ReleaseRequestSource} already models — a request is an octopus merge of N sources and always
   * was; what changed is only which asks are allowed to reach the same one.
   *
   * <p><b>Two asks arriving at once still meet.</b> The transaction takes a {@code
   * PESSIMISTIC_WRITE} lock on the repository's row before it reads what is open, so concurrent
   * asks on one repository serialise there and the second one finds — and joins — the request the
   * first minted. Nothing else in the schema forbids a second open request; the lock is the rule.
   *
   * <h2>Who asked, and what the request is about</h2>
   *
   * <p><b>{@code requester} is the authenticated caller</b> (qits-1673), never a name a body stated:
   * the doors pass their principal, {@code PhaseAdvance} its {@code changedBy}, the hand-on after a
   * release the handed-on source's recorded {@code addedBy}. Every ask records it as a participant
   * of the request it lands in — created, joined or converged on, an ask naming {@code main}
   * included — and the new source row's {@link ReleaseRequestSource#addedBy} carries it too. The
   * request row itself names nobody: {@code release_request.requester} was dropped by V70.
   *
   * <p><b>Nobody states what a request is about any more.</b> The typed summary repeated the work
   * items the request already carries, so it is derived from the sources instead ({@link
   * ReleaseRequestItems}) by every reader at the moment it needs it, and stored nowhere.
   *
   * <p><b>A caller can always tell what happened</b>, because the answer is the whole {@link
   * ReleaseRequestDto}: an id that is not new, a source list carrying branches the caller never
   * named, and participants besides itself. See {@code ReleaseRequestController.create}.
   *
   * <h2>A fresh request WAITS behind a release in flight, and OBSOLETES only a red one</h2>
   *
   * <p>A RELEASED request stays open until its tag reaches {@code main}, so a repository can be
   * asked for a new release while an earlier one is still owed its publish run or its deployment.
   * The fresh request folds that earlier tag in either way, so its content is a superset of what is
   * shipping. What it does to the earlier <em>request</em> depends on whether that release can still
   * finish (qits-1471):
   *
   * <ul>
   *   <li><b>In flight</b> — still publishing or deploying, nothing red. It is left RELEASED and
   *       its tag row is not abandoned: it finalizes as it would have, and the fresh request runs
   *       its gates and then waits before READY ({@link #evaluate}) until it has. This used to
   *       obsolete it unconditionally, which kept its publish run (qits-733) but meant it never
   *       finalized and its tag never merged, so a release that was deploying fine was thrown away
   *       the moment anybody asked for the next one.
   *   <li><b>Red</b> — its publish run FAILED, or its deployment failed and never went live. Nothing
   *       will finish it, so it is marked {@link ReleaseRequest.State#OBSOLETE} exactly as before:
   *       its QA runs are cancelled and its owed merge abandoned.
   * </ul>
   *
   * <p>Which siblings are red is read <b>before</b> the transaction below opens, because a
   * deployment is an HTTP read ({@link #releasedSiblingsOf}); inside it, {@link #obsolete}
   * re-reads the RELEASED rows and touches only those. It also states why obsolescence and
   * convergence cannot fight — the short of it is that the convergence read is over {@link
   * ReleaseRequestRepository#UNRELEASED} and the obsolescence read is over RELEASED, two disjoint
   * sets, so a converging ask never reaches this at all.
   *
   * @param priority how urgently the named branch wants to be released, or null/blank for {@code
   *     MEDIUM}. The implied {@code main} row takes the default rather than the caller's word: the
   *     caller asked about their branch and said nothing about main. On the <b>converge</b> arm an
   *     absent priority changes nothing — re-asking for a branch must never silently downgrade the
   *     urgency somebody escalated it to — and a stated one updates the branch's row. A converging
   *     ask states its own branch's urgency and <b>no other branch's</b>; the request's effective
   *     priority stays the max over its sources, so a BLOCKING newcomer escalates the whole fold
   *     without touching a single sibling's row.
   */
  public ReleaseRequestDto request(
      String repoId, String branch, String requester, String priority) {
    return ask(repoId, branch, requester, priority).request();
  }

  /**
   * {@link #request}, answering where the branch landed beside the request it landed in (epic
   * qits-1580) — the create door's answer. Every rule of {@link #request} holds; what it adds is the
   * <b>soft feature freeze</b>, decided by {@link #place} under the repository's row lock: once the
   * repository's active request is frozen, <em>every</em> branch new to the repository's unreleased
   * requests — a work item's, a bug fix, a maintenance bump — lands in the request queued behind it,
   * minted if absent. A branch already a participant answers where it is ({@code PRESENT}), which is
   * why {@code main}, a source of every request, never queues.
   */
  public Asked ask(String repoId, String branch, String requester, String priority) {
    return ask(repoId, branch, requester, priority, false);
  }

  /**
   * {@link #ask}, and with {@code askGitHost} the create door's ask (qits-2365): whether the git
   * host holds the branch is asked first, and a branch it answered it does not have is said so in
   * the placement's detail ({@link #unpushedNote}). The request is placed exactly as without —
   * the grace of qits-1751 is what waits for the push — and only the detail differs. The other
   * callers (a VERIFIED phase move, which asks the git host itself first; an archive's hand-on)
   * pass false and pay no read.
   */
  public Asked ask(
      String repoId, String branch, String requester, String priority, boolean askGitHost) {
    String named = requireBranch(branch);
    ReleasePriority stated = statedPriority(priority);
    Repository repository =
        repositories
            .findByIdOptional(repoId)
            .orElseThrow(() -> new NotFoundException("Repository not found: " + repoId));
    String projectId = repository.project == null ? null : repository.project.id;
    String repoName = names.nameFor(repository).orElse(null);
    String main =
        repository.mainBranch == null || repository.mainBranch.isBlank()
            ? DEFAULT_MAIN
            : repository.mainBranch;

    // What the fold that follows is about. It is only ever "created" on the fresh arm; a branch
    // joining the repository's open request is the same content change an explicit addSource is, and
    // the announcement should say which branch arrived rather than claim a creation.
    AtomicReference<String> why = new AtomicReference<>("created");
    // The red releases a fresh request may supersede, read HERE and not in the transaction below:
    // whether a deployment failed is an HTTP read into qits-deployments (qits-1471). A release in
    // flight is not in it and is left RELEASED; evaluate() holds the fresh request behind it.
    Map<String, String> red = redOf(releasedSiblingsOf(repoId, null));
    // Read HERE for the same reason: the classification reads the epics database (qits-1580), and
    // the repository's own freeze is read from its main through the gate configuration's read.
    boolean namedFeature = featureBranches.isFeature(named);
    boolean mainFeature = featureBranches.isFeature(main);
    ReleaseGates.DeclaredFeatureFreeze declared = gates.featureFreeze(repoId);
    // And HERE too: whether the git host holds the branch is an HTTP read (qits-2365).
    String unpushed =
        askGitHost ? unpushedNote(repoId, named, main, repoName == null ? repoId : repoName) : null;
    // The requests this create OBSOLETES, carried out of the transaction: their runs are cancelled
    // and their owed merges stopped afterwards, because both reach out of this database. Empty on
    // every converging ask — see the obsolescence paragraph in this method's javadoc.
    List<Obsoleted> ended = new ArrayList<>();
    AtomicReference<String> qualified = new AtomicReference<>();
    // Queues whose active request had already ended, activated by this ask (epic qits-1580) and
    // folded after its commit.
    List<Activation> activated = new ArrayList<>();
    AtomicReference<PlacementDto> answered = new AtomicReference<>();
    String id =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // The repository's row is the lock two concurrent asks meet on: the second waits
                  // here until the first commits, then reads the request the first minted and
                  // joins it. See the javadoc. It is also the lock the feature freeze's queue is
                  // decided under (epic qits-1580), so two feature asks cannot mint two queues.
                  Repository locked = repositories.findById(repoId, LockModeType.PESSIMISTIC_WRITE);
                  FeatureFreezeThreshold threshold = thresholdOf(locked, declared);
                  activated.addAll(activateStale(repoId));
                  Placement placement = place(repoId, named, threshold);
                  ReleaseRequest target = placement.target();
                  if (target != null) {
                    // Every ask makes its caller a participant, a converging one included (qits-1673).
                    participants.add(target.id, requester);
                    if (placement.outcome() == Outcome.JOINED) {
                      // A branch nothing has asked about joins the repository's one open request
                      // instead of opening a second — or, past the freeze, the one queued behind it.
                      addSourceRow(
                          target.id, named, requester, orDefault(stated), namedFeature, false);
                      why.set("a source was added: " + named);
                    } else {
                      ReleaseRequestSource participating =
                          sources
                              .find(target.id, ReleaseRequestSource.Kind.BRANCH, named)
                              .orElseThrow();
                      if (stated != null) {
                        participating.priority = stated;
                      }
                    }
                    target.updatedAt = Instant.now();
                    qualified.set(target.qualifiedId);
                    answered.set(
                        unpushed(
                            placementOf(placement, named, namedFeature, target, threshold),
                            unpushed));
                    return target.id;
                  }
                  ReleaseRequest fresh =
                      mint(
                          repoId,
                          projectId,
                          repoName,
                          requester,
                          main,
                          named,
                          stated,
                          namedFeature,
                          mainFeature,
                          placement.queued() ? placement.active() : null);
                  if (fresh.queuedBehind == null) {
                    // A queued request folds nothing and so releases past nothing yet: it supersedes
                    // the red releases once it is active and releases (supersedeRedSiblings).
                    ended.addAll(obsolete(repoId, fresh, red));
                  }
                  qualified.set(fresh.qualifiedId);
                  answered.set(
                      unpushed(
                          placementOf(placement, named, namedFeature, fresh, threshold),
                          unpushed));
                  return fresh.id;
                });
    endSuperseded(repoId, ended, id, qualified.get());
    // A queued request returns at once: nothing is folded for it until it is active.
    remerge(id, why.get());
    activated.forEach(activation -> remerge(activation.id(), activation.why()));
    return new Asked(get(id), answered.get());
  }

  /**
   * What a door that puts a branch on a request answers (epic qits-1580): the request the branch
   * landed in, and where and why — see {@link PlacementDto}.
   */
  public record Asked(ReleaseRequestDto request, PlacementDto placement) {}

  /**
   * <b>What an ask says about a branch the git host does not hold</b> (qits-2365), or null where
   * there is nothing to say. Asked of the git host before the ask's transaction opens, since it is
   * an HTTP read, and never for {@code main}: the repository's default branch is a source of every
   * request and qits-maintenance opens main-only requests by naming it.
   *
   * <p>Only the git host's definitive no counts ({@link ReleaseGitHost.Answer#noSuchBranch}: the
   * repository answered and the branch is not in it). No git host, an unreachable one, a refusal of
   * any other kind and a throw are all "could not ask", which says nothing — the rule {@code
   * ReleasableBranch} states for the VERIFIED phase move.
   *
   * <p>A missing branch is <b>not refused</b>: an agent asks mid-turn and its workspace daemon pushes
   * at the turn's end, which is what the grace of qits-1751 ({@link #missingSourceGrace}) waits
   * for. The answer used to read "joined" with nothing more, and the fold then rejected the request
   * two minutes later over a 404 the caller was never told about (qits-landing-app-rr-257); it now
   * says the branch is missing and what the request will do about it.
   */
  private String unpushedNote(String repoId, String branch, String main, String repository) {
    if (branch.equals(main) || !gitHosts.isResolvable()) {
      return null;
    }
    try {
      if (!gitHosts.get().head(repoId, branch).noSuchBranch()) {
        return null;
      }
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not ask the git host for %s of %s", branch, repoId);
      return null;
    }
    String missing = branch + " is not on the git host in " + repository + " yet; the request ";
    if (missingSourceGrace == null
        || missingSourceGrace.isZero()
        || missingSourceGrace.isNegative()) {
      return missing + "rejects it at its fold, and folds it again on its push";
    }
    return missing + "folds it on its push, or rejects it after " + human(missingSourceGrace);
  }

  /** {@code placement} with {@link #unpushedNote}'s sentence, where the ask added the branch. */
  private static PlacementDto unpushed(PlacementDto placement, String note) {
    if (note == null || Outcome.PRESENT.name().equals(placement.outcome())) {
      return placement;
    }
    return new PlacementDto(
        placement.outcome(), placement.queued(), placement.detail() + "; " + note);
  }

  /** A grace as a person reads it: {@code 2m}, {@code 90s}, {@code 1h}, {@code 1h30m}. */
  static String human(java.time.Duration duration) {
    long seconds = Math.max(1, (duration.toMillis() + 999) / 1000);
    if (seconds % 60 != 0) {
      return seconds + "s";
    }
    long minutes = seconds / 60;
    if (minutes < 60) {
      return minutes + "m";
    }
    return minutes % 60 == 0 ? minutes / 60 + "h" : minutes / 60 + "h" + minutes % 60 + "m";
  }

  /** How an ask landed: {@link PlacementDto#outcome()}'s words. */
  enum Outcome {
    /** A request was minted for the branch. */
    CREATED,
    /** The branch became a source of a request that already existed. */
    JOINED,
    /** The branch was already a source of an unreleased request; nothing was added. */
    PRESENT
  }

  /**
   * Where {@link #place} put an ask.
   *
   * @param target the request the branch lands in, or null where one is to be minted
   * @param active the repository's active request where the answer depends on it — the request a
   *     queued target waits behind (or a minted one is to wait behind), the request a joined branch
   *     joins; null where the repository has none
   * @param activeFeatures {@code active}'s feature count before this ask, or 0 with no active
   * @param queued whether the target (or the request to mint) is queued behind {@code active}
   * @param approved whether it is queued because {@code active}'s current fold is approved
   *     (qits-2526, {@link #joinLocked}) rather than, or as well as, because it is frozen — the
   *     cause the placement's sentence names
   */
  private record Placement(
      ReleaseRequest target,
      Outcome outcome,
      ReleaseRequest active,
      int activeFeatures,
      boolean queued,
      boolean approved) {}

  /** A queue activated with the reason its fold is to carry. */
  private record Activation(String id, String why) {}

  /**
   * <b>Where an ask for {@code named} lands</b> (epic qits-1580) — the one placement rule, which
   * replaced {@code openOfRepository}. Inside the caller's transaction, under the repository's row
   * lock, after {@link #activateStale} has run.
   *
   * <ol>
   *   <li>An unreleased request already naming the branch answers: {@link Outcome#PRESENT}. A re-ask
   *       must answer the request it answered last time, queued or not — and {@code main}, a source
   *       of every request, always lands here.
   *   <li>No active request — an unreleased one with {@code queued_behind} null; the oldest is
   *       <em>the</em> active one, as a legacy repository may hold several — mints a fresh active
   *       one: {@link Outcome#CREATED}.
   *   <li>The active request is not frozen ({@link FeatureFreezeThreshold#freezes}; never at a
   *       threshold of 0): the branch joins it, {@link Outcome#JOINED}.
   *   <li>Frozen — the active request holds at least {@code threshold} counted sources: <b>any</b>
   *       branch, counted or not (a bug fix, a {@code maintenance/*} bump), joins the request queued
   *       behind the active one ({@link Outcome#JOINED}, queued), or one is minted queued behind it
   *       ({@link Outcome#CREATED}, queued). A queued request has no limit of its own, and there is
   *       at most one per active request. Only {@link #join}, naming the frozen request by id, puts
   *       a branch past the freeze.
   *   <li><b>Approved</b> — the active request's current fold is approved ({@link #joinLocked},
   *       qits-2526) — is treated exactly as frozen, at any count and whatever the threshold: the
   *       branch joins the request queued behind it or mints one queued behind it, and the sentence
   *       says the active request is approved rather than frozen. Joining would re-fold it and lapse
   *       the approval somebody just gave. A re-fold lifts it, and the queue activates as any queue
   *       does, once the active request leaves the unreleased states.
   * </ol>
   *
   * <p>"Open" is still {@link ReleaseRequestRepository#UNRELEASED}, never {@link
   * ReleaseRequestRepository#OPEN}: a request whose tag is cut must not be joined, because its
   * content is already tagged. Such an ask mints a fresh request, which waits before READY until the
   * released one finalizes, and supersedes it ({@link #obsolete}) only if it went red (qits-1471).
   */
  private Placement place(String repoId, String named, FeatureFreezeThreshold threshold) {
    List<ReleaseRequest> open = requests.listUnreleasedByRepo(repoId);
    ReleaseRequest active =
        open.stream().filter(row -> row.queuedBehind == null).findFirst().orElse(null);
    int activeFeatures = active == null ? 0 : featureCountOf(active.id);
    for (ReleaseRequest candidate : open) {
      if (sources.find(candidate.id, ReleaseRequestSource.Kind.BRANCH, named).isPresent()) {
        ReleaseRequest behind =
            candidate.queuedBehind == null
                ? active
                : open.stream()
                    .filter(row -> row.id.equals(candidate.queuedBehind))
                    .findFirst()
                    .orElse(active);
        return new Placement(
            candidate,
            Outcome.PRESENT,
            behind,
            behind == null ? 0 : featureCountOf(behind.id),
            candidate.queuedBehind != null,
            false);
      }
    }
    if (active == null) {
      return new Placement(null, Outcome.CREATED, null, 0, false, false);
    }
    boolean approved = joinLocked(active);
    if (!approved && !threshold.freezes(activeFeatures)) {
      return new Placement(active, Outcome.JOINED, active, activeFeatures, false, false);
    }
    ReleaseRequest queued =
        open.stream().filter(row -> active.id.equals(row.queuedBehind)).findFirst().orElse(null);
    return queued != null
        ? new Placement(queued, Outcome.JOINED, active, activeFeatures, true, approved)
        : new Placement(null, Outcome.CREATED, active, activeFeatures, true, approved);
  }

  /**
   * <b>Activate every queue of {@code repoId} whose active request has ended</b> (epic qits-1580):
   * a queued request whose {@code queued_behind} names a request that is no longer unreleased — or
   * no request at all — is active from here on. Inside the caller's transaction, under the
   * repository's row lock; the caller folds each one after its commit. This is what keeps the
   * placement right before the sweep has caught up with an ending.
   */
  private List<Activation> activateStale(String repoId) {
    List<Activation> activated = new ArrayList<>();
    for (ReleaseRequest row : requests.listUnreleasedByRepo(repoId)) {
      if (row.queuedBehind == null) {
        continue;
      }
      ReleaseRequest behind = requests.findByIdOptional(row.queuedBehind).orElse(null);
      if (behind != null && ReleaseRequestRepository.UNRELEASED.contains(behind.state)) {
        continue;
      }
      activate(row);
      activated.add(
          new Activation(
              row.id,
              behind == null
                  ? "activated: the request it was queued behind no longer exists"
                  : activatedWhy(behind)));
    }
    return activated;
  }

  /** The re-fold reason of a queue activated because {@code ended} left the unreleased states. */
  private static String activatedWhy(ReleaseRequest ended) {
    return "activated: " + ended.qualifiedId + " left the queue as " + ended.state;
  }

  /** The row half of an activation: no longer queued, armed now, its queued sentence gone. */
  private void activate(ReleaseRequest row) {
    LOG.infof(
        "Release request %s is active: the request it was queued behind (%s) has left the"
            + " unreleased states",
        row.qualifiedId, row.queuedBehind);
    row.queuedBehind = null;
    row.armedAt = Instant.now();
    row.updatedAt = row.armedAt;
    row.detail = null;
  }

  /**
   * <b>The request queued behind {@code endedId} becomes active</b> (epic qits-1580), now that
   * {@code endedId} has left the unreleased states — RELEASED, or WITHDRAWN by a person, by its
   * branches' deletion or as an estate wrapper's empty fold. Called after the commit of that move,
   * never inside it: the activation is its own transaction under the repository's row lock, the lock
   * {@link #place} decides the queue under, and its fold follows outside every transaction. A no-op
   * where {@code endedId} is still unreleased or nothing is queued behind it. Never throws: the
   * ending already happened, and the sweep activates whatever this could not.
   *
   * <p>From then on it is the active request: it folds — with the RELEASED tag as an implicit source,
   * as every request of the repository does — and runs its gates, and {@link #evaluate}'s hold keeps
   * it from READY until a RELEASED predecessor finalizes. Activating at RELEASED rather than at
   * FINALIZED lets its QA overlap the predecessor's publish and deployment. A request activated with
   * as many feature sources as the threshold is frozen at once — frozen is derived — so the next
   * feature asked for opens a fresh queue behind it.
   */
  void activateQueuedBehind(String endedId) {
    Activation activation;
    try {
      activation =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    ReleaseRequest ended = requests.findByIdOptional(endedId).orElse(null);
                    if (ended == null
                        || ReleaseRequestRepository.UNRELEASED.contains(ended.state)) {
                      return null;
                    }
                    repositories.findById(ended.repoId, LockModeType.PESSIMISTIC_WRITE);
                    ReleaseRequest queued = requests.findQueuedBehind(endedId).orElse(null);
                    if (queued == null) {
                      return null;
                    }
                    activate(queued);
                    return new Activation(queued.id, activatedWhy(ended));
                  });
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not activate the request queued behind %s; the sweep activates it",
          endedId);
      return;
    }
    if (activation != null) {
      remerge(activation.id(), activation.why());
    }
  }

  /**
   * <b>The sweep's half of the activation</b> (epic qits-1580): every queue whose active request
   * has ended and that no ending activated — a process that died between the ending's commit and
   * {@link #activateQueuedBehind}, an ending some other path made — is activated here and folded.
   */
  private void activateStaleQueues() {
    Set<String> repos;
    try {
      repos =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    Set<String> stale = new LinkedHashSet<>();
                    for (ReleaseRequest row : requests.listQueued()) {
                      boolean waiting =
                          requests
                              .findByIdOptional(row.queuedBehind)
                              .filter(
                                  behind ->
                                      ReleaseRequestRepository.UNRELEASED.contains(behind.state))
                              .isPresent();
                      if (!waiting) {
                        stale.add(row.repoId);
                      }
                    }
                    return stale;
                  });
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not read the queued release requests; the next sweep reads them again");
      return;
    }
    for (String repoId : repos) {
      List<Activation> activated =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    repositories.findById(repoId, LockModeType.PESSIMISTIC_WRITE);
                    return activateStale(repoId);
                  });
      activated.forEach(activation -> remerge(activation.id(), activation.why()));
    }
  }

  /**
   * Mint a fresh request of {@code repoId}: PENDING, {@code main} first and then {@code named}
   * (unless they are one branch), inside the caller's transaction. With {@code queuedBehind} set it
   * is minted <b>queued</b> behind that active request (epic qits-1580) and says so on its detail.
   *
   * @param requester the authenticated caller, recorded as the request's first participant
   */
  private ReleaseRequest mint(
      String repoId,
      String projectId,
      String repoName,
      String requester,
      String main,
      String named,
      ReleasePriority stated,
      boolean namedFeature,
      boolean mainFeature,
      ReleaseRequest queuedBehind) {
    ReleaseRequest fresh = new ReleaseRequest();
    fresh.id = Ids.newId().toString();
    fresh.repoId = repoId;
    fresh.projectId = projectId;
    fresh.repoName = repoName;
    // Its own transaction: a create that rolls back leaves a gap (qits-1158).
    fresh.name(numbers.next(repoId));
    states.move(fresh, ReleaseRequest.State.PENDING);
    fresh.createdAt = Instant.now();
    fresh.armedAt = fresh.createdAt;
    fresh.updatedAt = fresh.createdAt;
    if (queuedBehind != null) {
      fresh.queuedBehind = queuedBehind.id;
      fresh.detail = queuedDetail(queuedBehind.qualifiedId);
    }
    requests.persist(fresh);
    // The caller takes part however the sources fall: on a main-only request the one source is the
    // implied main, which names nobody (qits-1673).
    participants.add(fresh.id, requester);
    // main first: it is the head the fold starts from, and the order sources are added in is the
    // order they become parents. It is IMPLIED rather than asked for, so it takes the default
    // priority — unless the caller named it, in which case that one row is the branch they spoke
    // about.
    boolean mainWasNamed = main.equals(named);
    addSourceRow(
        fresh.id,
        main,
        null,
        mainWasNamed ? orDefault(stated) : ReleasePriority.DEFAULT,
        mainFeature,
        false);
    if (!mainWasNamed) {
      addSourceRow(fresh.id, named, requester, orDefault(stated), namedFeature, false);
    }
    return fresh;
  }

  /** The detail a queued request carries while it waits (epic qits-1580). */
  public static String queuedDetail(String activeQualifiedId) {
    return "Queued behind " + activeQualifiedId + ": it folds once that request has released";
  }

  /**
   * How many of {@code requestId}'s named sources count toward the freeze — branches naming a work
   * item, stamped {@code feature} when added. Inside the caller's transaction.
   */
  private int featureCountOf(String requestId) {
    return featureCount(sources.listByRequest(requestId));
  }

  private static int featureCount(List<ReleaseRequestSource> named) {
    return (int)
        named.stream()
            .filter(source -> source.kind == ReleaseRequestSource.Kind.BRANCH && source.feature)
            .count();
  }

  /**
   * The threshold in force for {@code locked}, the repository row this transaction holds the lock on
   * (epic qits-1580): its own {@code feature_freeze} over its project's over the platform's ({@link
   * FeatureFreezeThreshold}). Where {@code declared} — read from its main before the transaction —
   * is known and differs from what the row has stored, the row is brought in line here, so the
   * request reads that follow show the threshold this decision used.
   */
  private static FeatureFreezeThreshold thresholdOf(
      Repository locked, ReleaseGates.DeclaredFeatureFreeze declared) {
    if (locked != null
        && declared != null
        && declared.known()
        && !java.util.Objects.equals(locked.releaseFeatureFreeze, declared.value())) {
      locked.releaseFeatureFreeze = declared.value();
    }
    return FeatureFreezeThreshold.of(locked);
  }

  /** The words a placement sentence uses for a threshold: "3 of 3 counted branches". */
  private static String counted(int count, FeatureFreezeThreshold threshold) {
    return count + " of " + threshold.threshold() + " counted branches";
  }

  /**
   * The sentence and the words the create door answers about {@code placement} (epic qits-1580).
   *
   * @param counted whether {@code named} counts toward the freeze ({@link FeatureBranches})
   * @param target the request the branch is in now, minted or not
   */
  private PlacementDto placementOf(
      Placement placement,
      String named,
      boolean counted,
      ReleaseRequest target,
      FeatureFreezeThreshold threshold) {
    ReleaseRequest active = placement.active();
    String detail =
        switch (placement.outcome()) {
          case PRESENT ->
              named
                  + " is already a source of "
                  + target.qualifiedId
                  + (placement.queued() && active != null
                      ? ", queued behind " + active.qualifiedId
                      : "")
                  + "; nothing was added";
          case CREATED, JOINED -> {
            if (placement.queued() && active != null) {
              yield active.qualifiedId
                  + (placement.approved()
                      ? " is approved"
                      : " is frozen at " + counted(placement.activeFeatures(), threshold))
                  + "; "
                  + named
                  + (placement.outcome() == Outcome.CREATED ? " opened " : " joined ")
                  + target.qualifiedId
                  + ", queued behind it";
            }
            if (placement.outcome() == Outcome.CREATED) {
              yield named
                  + " opened "
                  + target.qualifiedId
                  + ", the repository's active release request";
            }
            yield named
                + " joined "
                + target.qualifiedId
                + ", the active release request ("
                + (threshold.enabled()
                    ? counted(placement.activeFeatures() + (counted ? 1 : 0), threshold)
                    : "the feature freeze is off")
                + ")";
          }
        };
    return new PlacementDto(placement.outcome().name(), placement.queued(), detail);
  }

  /**
   * <b>The one place a door's {@code {requestId}} is read</b> (qits-1158): the request's uuid, or its
   * qualified id ({@code <repo>-rr-<n>}, any case) within {@code repoId}. Answers the uuid every verb
   * below takes; a reference that names nothing comes back unchanged, so the verb answers its own
   * 404 as it always did.
   */
  public String resolveId(String repoId, String reference) {
    if (reference == null || reference.isBlank()) {
      return reference;
    }
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                requests
                    .findByReference(repoId, reference)
                    .map(row -> row.id)
                    .orElse(reference));
  }

  /**
   * One red request a later one superseded, carried out of the transaction that marked it — with its
   * gate ticket, which is closed after that transaction commits and never inside it.
   */
  private record Obsoleted(
      String requestId, String version, String gateTicketId, String repoName) {}

  /**
   * <b>Mark the RED releases of this repository that never finalized OBSOLETE</b> — and only those
   * (qits-1471). Called inside a transaction from two places: the fresh arm of {@link #request},
   * and {@link #supersedeRedSiblings} once a successor has released. {@code red} is what {@link
   * #releasedSiblingsOf} found red <b>before</b> that transaction opened, keyed by request id with
   * the reason as its value; this re-reads the RELEASED rows and touches a listed one only if it is
   * still RELEASED, so a release that finalized in the meantime is left alone.
   *
   * <p>A RELEASED request is open until its tag reaches {@code main}, so a repository can be asked
   * for a new release while an earlier one is still owed its publish run or its deployment. <b>One
   * still in flight is not touched</b>: FINALIZATION is the green light, not the tag, so it is left
   * to publish, deploy and merge, and the successor waits for it before READY ({@link #evaluate}).
   * Until qits-1471 every such release was obsoleted here, and a release that was deploying fine
   * never finalized and its tag never merged.
   *
   * <p><b>A red one is ended</b>: its publish run FAILED, or its deployment failed and never went
   * live, so nothing will ever finish it. The successor folds its tag in — an implicit source, which
   * is what makes every release a superset of the ones in flight — so its content is not lost, and
   * what is left of it is a request nothing will finish and a merge the sweep would go on attempting
   * for a version the platform has moved past. Both are ended here: the row says which request
   * superseded it ({@link ReleaseRequest#supersededBy}) and why, and its tag row is abandoned so the
   * finalization sweep stops asking. Its QA runs are cancelled and its gate ticket closed afterwards,
   * outside the transaction, by {@link #endSuperseded}.
   *
   * <h2>Obsolescence and convergence cannot fight, and this is why</h2>
   *
   * <p><b>Convergence wins wherever it applies, because obsolescence cannot reach the same rows.</b>
   * {@link #request} converges through {@link #place}, which reads {@link
   * ReleaseRequestRepository#UNRELEASED}, so a converging ask answers a request whose tag has
   * <em>not</em> been cut and never gets here at all. This runs only after that read
   * came back empty and a fresh request was minted (or once a successor has released), and it looks
   * only at RELEASED rows, which no convergence read can return. The two operate on disjoint sets by
   * construction rather than by ordering, which is what makes "a second workspace joins the
   * repository's open request" and "a new release supersedes a red one" both true of one repository
   * at the same time.
   *
   * <p>The tag itself stays in the implicit source set: it was really cut and every later fold must
   * still contain it, or the next release would be a step backwards from something that shipped.
   */
  private List<Obsoleted> obsolete(
      String repoId, ReleaseRequest successor, Map<String, String> red) {
    List<Obsoleted> ended = new ArrayList<>();
    if (red.isEmpty()) {
      return ended;
    }
    for (ReleaseRequest earlier : requests.listReleasedUnfinalized(repoId)) {
      if (earlier.id.equals(successor.id) || !red.containsKey(earlier.id)) {
        continue;
      }
      states.move(earlier, ReleaseRequest.State.OBSOLETE);
      earlier.supersededBy = successor.id;
      // Its branches ride the successor now, inside the tag it folds in (qits-1719).
      deliveries.superseded(earlier, successor);
      earlier.detail =
          "Superseded by release request "
              + successor.qualifiedId
              + (earlier.version == null
                  ? ""
                  : ", which folds " + earlier.version + " in and releases past it")
              + ": "
              + red.get(earlier.id);
      earlier.retryable = false;
      earlier.updatedAt = Instant.now();
      pendingTags
          .findByRequest(earlier.id)
          .filter(tag -> tag.mergedAt == null && tag.abandonedAt == null)
          .ifPresent(tag -> tag.abandonedAt = Instant.now());
      ended.add(
          new Obsoleted(earlier.id, earlier.version, earlier.gateTicketId, earlier.repoName));
      LOG.infof(
          "Release request %s (%s) is obsolete: %s; %s releases past it",
          earlier.id, earlier.version, red.get(earlier.id), successor.id);
    }
    return ended;
  }

  /**
   * The half of a supersession that reaches out of this database, after the transaction that wrote
   * {@link #obsolete}'s rows has committed — the one place both of its callers end a red release,
   * so the create arm and the release arm cannot drift. Per request: the automations note is
   * dropped, its QA runs are cancelled (QA-only, and never its publish run — see {@link #cancel}),
   * and its gate ticket is closed naming the successor.
   */
  private void endSuperseded(
      String repoId, List<Obsoleted> superseded, String successorId, String successorQualifiedId) {
    for (Obsoleted earlier : superseded) {
      stopFinalizing(earlier);
      cancel(
          repoId, earlier.requestId(), "was superseded by release request " + successorQualifiedId);
      closeGateTicket(
          earlier.requestId(),
          earlier.gateTicketId(),
          earlier.repoName(),
          UnattendedGateTickets.Ending.OBSOLETE,
          successorId);
    }
  }

  /**
   * <b>A successor released: end every red release it now supersedes</b> (qits-1471). A release
   * that went red while its successor was held behind it — or after the successor was created and
   * before it released — is past what the create arm saw, so it is caught here, with the same
   * bookkeeping: {@link #obsolete} under the repository's row lock, the lock {@link #request} takes,
   * so the two arms never both end one row, and {@link #endSuperseded} after the commit. Which
   * siblings are red is read first and outside every transaction, because a deployment is an HTTP
   * read. A sibling still in flight is left alone, as it is everywhere.
   */
  private void supersedeRedSiblings(String repoId, String successorId) {
    Map<String, String> red = redOf(releasedSiblingsOf(repoId, successorId));
    if (red.isEmpty()) {
      return;
    }
    List<Obsoleted> superseded = new ArrayList<>();
    AtomicReference<String> qualified = new AtomicReference<>();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              repositories.findById(repoId, LockModeType.PESSIMISTIC_WRITE);
              ReleaseRequest successor = requests.findByIdOptional(successorId).orElse(null);
              if (successor == null) {
                return;
              }
              qualified.set(successor.qualifiedId);
              superseded.addAll(obsolete(repoId, successor, red));
            });
    endSuperseded(repoId, superseded, successorId, qualified.get());
  }

  /**
   * One RELEASED, unfinalized request of a repository as the hold and the supersession read it.
   *
   * @param red why it is red, in a clause a detail can carry — or null for a release still in
   *     flight, which is every one that is not known to have failed
   */
  record ReleasedSibling(String id, String qualifiedId, String version, String red) {}

  /**
   * <b>The one predicate behind the hold and the supersession</b> (qits-1471): every RELEASED,
   * unfinalized request of {@code repoId} other than {@code exceptId}, oldest first, each marked red
   * or not. {@link #inFlightReleasesOf} and {@link #redOf} are its two halves.
   *
   * <p><b>Red is a fact somebody stated, never an inference from silence.</b> A release is red when
   * <ul>
   *   <li>its tag row's {@link ReleasedTagPendingMerge#publishState} is {@code FAILED} — its release
   *       run came back red; or
   *   <li>its deployment failed: the row records it ({@link
   *       ReleasedTagPendingMerge#deploymentFailedAt}, qits-1690), or the newest of {@link
   *       DeploymentRequests#forRelease} is {@code ROLLED_BACK} or folds to {@code FAILED} under
   *       {@link ReleasePipelineAssembler#deploymentStateOf} ({@code IMAGE_MISSING}, {@code
   *       SPEC_UNREADABLE}, {@code FAILED}, {@code DECLARATION_REFUSED}) <b>and</b> the row's
   *       {@link ReleasedTagPendingMerge#deploymentActiveAt} is null — a version that once went live
   *       did ship, whatever happened to it afterwards.
   * </ul>
   * Everything else is in flight and holds: a deployment that could not be read, no deployments
   * port, a repository whose gate set (read at {@code main}, the way {@link #deploymentOf} reads
   * it) does not require {@link ReleaseGates.Kind#DEPLOYMENT}, an unknown gate set, a deployment
   * still queued. Holding wrongly costs a wait the sweep re-asks about every thirty seconds;
   * superseding wrongly throws away a release that would have finished.
   *
   * <p><b>A declined release is neither, and is left out</b> (qits-2271): its tag row stamped
   * {@code declinedAt}, or qits-deployments' newest request for it declined before the event or the
   * reconcile ended it here. It holds no successor and is never superseded — the decline ends it
   * WITHDRAWN ({@link #endDeclined}), and an OBSOLETE end would fold its tag into the successor.
   *
   * <p><b>Never call it inside a transaction.</b> The rows are read in one short transaction of
   * its own, the gate set in another (the resolver reads the repository's row, and the release
   * worker that calls this has no transaction or request context of its own), and qits-deployments
   * is asked after both, the shape {@link #deploymentOf} and {@code
   * ReleasePipelineAssembler.deployPhase} already take; and only for a sibling whose publish is not
   * already red, that has a tag, and has not gone live, so a repository with nothing released in
   * flight costs one indexed read and no call at all.
   */
  List<ReleasedSibling> releasedSiblingsOf(String repoId, String exceptId) {
    record Row(
        String id,
        String qualifiedId,
        String version,
        String tagName,
        ReleasedTagPendingMerge.PublishState publish,
        Instant deploymentActiveAt,
        String deploymentFailed) {}
    List<Row> rows =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests.listReleasedUnfinalized(repoId).stream()
                        .filter(row -> !row.id.equals(exceptId))
                        .map(
                            row -> {
                              ReleasedTagPendingMerge tag =
                                  pendingTags.findByRequest(row.id).orElse(null);
                              if (tag != null && tag.declinedAt != null) {
                                // Declined (qits-2271): its request is on its way to WITHDRAWN
                                // and its tag out of every fold, so it holds nothing.
                                return null;
                              }
                              return new Row(
                                  row.id,
                                  row.qualifiedId,
                                  row.version,
                                  tag != null && tag.tagName != null ? tag.tagName : row.version,
                                  tag == null ? null : tag.publishState,
                                  tag == null ? null : tag.deploymentActiveAt,
                                  tag == null || tag.deploymentFailedAt == null
                                      ? null
                                      : tag.deploymentFailedDetail == null
                                          ? "FAILED"
                                          : tag.deploymentFailedDetail);
                            })
                        .filter(java.util.Objects::nonNull)
                        .toList());
    if (rows.isEmpty()) {
      return List.of();
    }
    ReleaseGates.GateSet set = null;
    List<ReleasedSibling> siblings = new ArrayList<>();
    for (Row row : rows) {
      String red = null;
      if (row.publish() == ReleasedTagPendingMerge.PublishState.FAILED) {
        red = "the release run of " + row.version() + " FAILED";
      } else if (row.deploymentActiveAt() == null && row.deploymentFailed() != null) {
        // Recorded on the row by a DeploymentFailed or the deployment reconcile (qits-1690): no
        // call is needed to know it, and the event alone may never have come.
        red =
            "the deployment of "
                + row.tagName()
                + " FAILED and never went live ("
                + row.deploymentFailed()
                + ")";
      } else if (row.deploymentActiveAt() == null
          && row.tagName() != null
          && !row.tagName().isBlank()) {
        if (set == null) {
          // Its own short transaction: the resolver reads the repository's row, and this runs on
          // the release worker too, where nothing else has opened one. The deployment read below
          // stays outside it.
          set = QuarkusTransaction.requiringNew().call(() -> gates.resolve(repoId));
        }
        DeploymentRequests.DeploymentRequestView newest =
            newestDeployment(set, repoId, row.tagName());
        if (newest != null && newest.declined()) {
          // Declined at qits-deployments and not ended here yet (qits-2271): neither in flight nor
          // red — the decline, by its event or the reconcile, ends it WITHDRAWN, never OBSOLETE.
          continue;
        }
        // ROLLED_BACK folds to CANCELLED for the pipeline panel, and stays so there; for the hold it
        // is a deployment that never went live, which is red (qits-1690).
        if (newest != null && ReleaseFinalization.failedDeployment(newest.status())) {
          red = "the deployment of " + row.tagName() + " FAILED and never went live";
        }
      }
      siblings.add(new ReleasedSibling(row.id(), row.qualifiedId(), row.version(), red));
    }
    return siblings;
  }

  /** The siblings still in flight — the ones a fresh request waits behind. */
  List<ReleasedSibling> inFlightReleasesOf(String repoId, String exceptId) {
    return releasedSiblingsOf(repoId, exceptId).stream()
        .filter(sibling -> sibling.red() == null)
        .toList();
  }

  /** The red ones among {@code siblings}, keyed by request id with why each is red. */
  private static Map<String, String> redOf(List<ReleasedSibling> siblings) {
    Map<String, String> red = new LinkedHashMap<>();
    for (ReleasedSibling sibling : siblings) {
      if (sibling.red() != null) {
        red.put(sibling.id(), sibling.red());
      }
    }
    return red;
  }

  /**
   * qits-deployments' newest deployment request of {@code version}, or null for everything that is
   * not an answer naming one — see {@link #releasedSiblingsOf}. Outside every transaction.
   */
  private DeploymentRequests.DeploymentRequestView newestDeployment(
      ReleaseGates.GateSet set, String repoId, String version) {
    if (!set.requires(ReleaseGates.Kind.DEPLOYMENT) || !deploymentRequests.isResolvable()) {
      return null;
    }
    Optional<List<DeploymentRequests.DeploymentRequestView>> answered;
    try {
      answered = deploymentRequests.get().forRelease(repoId, version);
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not read the deployment of %s %s; it is held as in flight: %s",
          repoId, version, e.toString());
      return null;
    }
    if (answered == null || answered.isEmpty() || answered.get().isEmpty()) {
      return null;
    }
    return answered.get().get(0);
  }

  /** The sentence a request held behind {@code inFlight} carries on its detail. */
  private static String waitingFor(List<ReleasedSibling> inFlight) {
    return "Waiting for "
        + inFlight.stream()
            .map(sibling -> sibling.qualifiedId() + " (" + sibling.version() + ")")
            .collect(Collectors.joining(", "))
        + " to finalize";
  }

  /**
   * Nothing is left to finalize for an obsoleted request, so say it once where a reader will look.
   * The abandoning itself is one field written in the transaction above — this is the log line and
   * the automations note, both of which belong outside it.
   */
  private void stopFinalizing(Obsoleted earlier) {
    automationLedger.forget(earlier.requestId());
    if (earlier.version() != null) {
      LOG.infof(
          "The released tag %s is abandoned: it went red and its request was superseded before it"
              + " reached main, and the release that superseded it folds it in",
          earlier.version());
    }
  }

  /**
   * Put another branch on an open request. Idempotent — a branch already named is not added twice
   * and the request is answered unchanged — and a request past changing refuses with a 409, because
   * widening what has already been released or withdrawn would rewrite a record. A RELEASED request
   * (and anything after it) refuses naming the next request of its repository ({@link
   * #requireJoinable}): from the SCM release on, a request's content is the tag.
   *
   * <p>Only <b>named</b> sources are caller-managed. The implicit tag sources are derived from what
   * the repository has in flight and an API that let a caller drop one would let somebody release a
   * step backwards from what is already shipping.
   *
   * @param priority how urgently this branch wants to be released, or null/blank for {@code
   *     MEDIUM}. On the idempotent arm — the branch is already a source — a stated priority updates
   *     the row it names and an absent one leaves it exactly where it was, so a retried add never
   *     downgrades an escalation. Neither re-folds: a priority is not content. <b>Except for an
   *     automation's own branch</b> (qits-3606): naming it again asks the git host whether the
   *     fold contains its head, and re-folds when it does not — the heal for a push whose {@code
   *     SCMPublishCommit} was lost. The answer is PRESENT either way.
   */
  public ReleaseRequestDto addSource(
      String requestId, String branch, String actor, String priority) {
    return join(requestId, branch, actor, priority).request();
  }

  /**
   * {@link #addSource}, answering where the branch landed beside the request it landed in (epic
   * qits-1580) — the sources door's answer. <b>An explicit join overrides the soft feature
   * freeze</b>: the branch joins the request it names, always — a work item's branch, a bug fix, a
   * {@code maintenance/*} bump or an automation's {@code maintenance/automations/<kind>/<request>}
   * alike — and is never redirected, frozen request or not. Naming the request by id is the caller
   * saying it belongs in that release, which is the one judgement the freeze leaves to a caller.
   *
   * <p><b>Except past an approval</b> (qits-2526): a request whose current fold is approved ({@link
   * #joinLocked}) refuses a new branch with a 409 naming the request queued behind it, or the create
   * door that opens one, because the join would re-fold it and lapse the approval — the gate's own
   * invalidation, spent on a branch that could as well have waited. A branch already a source still
   * answers PRESENT with nothing re-folded (an automation branch whose head the fold lacks aside,
   * qits-3606: see {@link #addSource}), and two branches are admitted all the same: {@code main},
   * and the request's own {@code maintenance/automations/<kind>/<request>} branches, whose commits
   * regenerate what the approved request releases. A re-fold, or a decline, lifts the refusal.
   *
   * <p>A source that joins a request <b>frozen at the moment of the join</b> is stamped {@code
   * explicit_join} (V55), so a reader can tell what came past the freeze from what the request
   * held when it froze; a join below the freeze, or onto a queued request (never frozen), is not
   * stamped. The placement's sentence says which.
   *
   * <p><b>A branch is a source of one open release request at a time</b> (qits-2510). Naming a
   * branch that is not already a source of {@code requestId} is refused with a 409 where another
   * unreleased request of the same repository already names it — {@code main} is exempt, since
   * every request carries it. {@code moveSource} is the ordinary way a branch ends up elsewhere:
   * without this check a join onto the request it left could re-add it there while the row
   * {@code moveSource} wrote still sits on the request it was moved to, and the table's own {@code
   * unique (request_id, kind, name)} would refuse the insert as a 500 rather than as a sentence
   * naming where the branch already is.
   */
  public Asked join(String requestId, String branch, String actor, String priority) {
    String named = requireBranch(branch);
    ReleasePriority stated = statedPriority(priority);
    // Before the transaction: the classification reads the epics database (qits-1580), and the
    // repository's own freeze is read from its main through the gate configuration's read.
    boolean feature = featureBranches.isFeature(named);
    record Of(String repoId, String repository, String main) {}
    Of of =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest found =
                      requests
                          .findByIdOptional(requestId)
                          .orElseThrow(
                              () ->
                                  new NotFoundException("Release request not found: " + requestId));
                  Repository repository = repositories.findByIdOptional(found.repoId).orElse(null);
                  String main =
                      repository == null
                              || repository.mainBranch == null
                              || repository.mainBranch.isBlank()
                          ? DEFAULT_MAIN
                          : repository.mainBranch;
                  return new Of(
                      found.repoId,
                      found.repoName == null ? found.repoId : found.repoName,
                      main);
                });
    String repoId = of.repoId();
    ReleaseGates.DeclaredFeatureFreeze declared = gates.featureFreeze(repoId);
    // Before the transaction as well: whether the git host holds the branch is an HTTP read
    // (qits-2365). The sources door is a door, so it always asks.
    String unpushed = unpushedNote(repoId, named, of.main(), of.repository());
    record Joined(boolean added, PlacementDto placement) {}
    List<Activation> activated = new ArrayList<>();
    Joined joined =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // The repository's row lock first, the order every placement takes (epic
                  // qits-1580): whether the request is frozen is decided against the same count a
                  // concurrent create reads.
                  Repository locked =
                      repositories.findById(repoId, LockModeType.PESSIMISTIC_WRITE);
                  FeatureFreezeThreshold threshold = thresholdOf(locked, declared);
                  activated.addAll(activateStale(repoId));
                  ReleaseRequest row = requireJoinable(requestId);
                  int counted = featureCountOf(row.id);
                  // A queued request is never frozen: it has no limit of its own.
                  boolean frozen = row.queuedBehind == null && threshold.freezes(counted);
                  ReleaseRequestSource existing =
                      sources.find(row.id, ReleaseRequestSource.Kind.BRANCH, named).orElse(null);
                  // qits-2510: a branch is a source of one open release request at a time. A join
                  // naming a request this branch does not already sit on is refused where another
                  // unreleased request of the repository already names it — moveSource may have
                  // just carried it onto the request queued behind this one, say — before the
                  // caller takes part, so a refused join leaves no trace of having been asked.
                  if (existing == null && !named.equals(of.main())) {
                    for (ReleaseRequest other : requests.listUnreleasedByRepo(row.repoId)) {
                      if (other.id.equals(row.id)) {
                        continue;
                      }
                      if (sources
                          .find(other.id, ReleaseRequestSource.Kind.BRANCH, named)
                          .isPresent()) {
                        throw new DomainException(409, crossRequestRefusal(row, other, named));
                      }
                    }
                  }
                  // A join is an ask: its caller takes part, idempotent arm included (qits-1673).
                  participants.add(row.id, actor);
                  if (existing != null) {
                    if (stated != null && stated != existing.priority) {
                      existing.priority = stated;
                      row.updatedAt = Instant.now();
                    }
                    return new Joined(
                        false,
                        new PlacementDto(
                            Outcome.PRESENT.name(),
                            row.queuedBehind != null,
                            named
                                + " is already a source of "
                                + row.qualifiedId
                                + "; nothing was added"));
                  }
                  if (!exemptFromApprovalLock(row, named, of.main()) && joinLocked(row)) {
                    throw new DomainException(409, approvedRefusal(row));
                  }
                  addSourceRow(row.id, named, actor, orDefault(stated), feature, frozen);
                  row.updatedAt = Instant.now();
                  return new Joined(
                      true,
                      unpushed(
                          new PlacementDto(
                              Outcome.JOINED.name(),
                              row.queuedBehind != null,
                              joinedDetail(row, named, feature, counted, frozen, threshold)),
                          unpushed));
                });
    if (joined.added()) {
      // A queued request returns at once: nothing is folded for it until it is active.
      remerge(requestId, "a source was added: " + named);
    } else if (isAutomationBranch(named)) {
      // THE JOIN AS A HEAL (qits-3606): qits-maintenance joins its own branch again after every
      // committed run, so a push whose SCMPublishCommit was lost is folded here if the fold lacks
      // the branch's head. Never throws; the join's answer stays PRESENT whatever it finds.
      try {
        refoldUnfoldedAutomationHeads(requestId, named);
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not check the head of %s joined again to %s", named, requestId);
      }
    }
    activated.forEach(activation -> remerge(activation.id(), activation.why()));
    return new Asked(get(requestId), joined.placement());
  }

  /** The sentence the sources door answers for a branch it added to {@code row} (epic qits-1580). */
  private String joinedDetail(
      ReleaseRequest row,
      String named,
      boolean feature,
      int counted,
      boolean frozen,
      FeatureFreezeThreshold threshold) {
    if (frozen) {
      return named
          + " joined "
          + row.qualifiedId
          + " explicitly, past its feature freeze: it is frozen at "
          + counted(counted, threshold)
          + ", and a join that names a frozen request is admitted";
    }
    if (row.queuedBehind != null) {
      return named
          + " joined "
          + row.qualifiedId
          + ", queued behind "
          + qualifiedIdOf(row.queuedBehind);
    }
    return named
        + " joined "
        + row.qualifiedId
        + " as asked ("
        + (threshold.enabled()
            ? counted(counted + (feature ? 1 : 0), threshold)
            : "the feature freeze is off")
        + ")";
  }

  /**
   * {@link #requireOpenForChange} for a join (epic qits-1580): the row, locked, if a branch may
   * still join it. <b>From RELEASED on, no join of any kind is accepted</b> — its fold is tagged, so
   * a further source would edit a release that has happened — and the refusal names where the
   * branch should go instead: the repository's next request, the active unreleased one (with the
   * one queued behind it, if any), by qualified id. Inside the caller's transaction.
   */
  private ReleaseRequest requireJoinable(String id) {
    ReleaseRequest row =
        requests
            .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
            .orElseThrow(() -> new NotFoundException("Release request not found: " + id));
    if (ReleaseRequestRepository.UNRELEASED.contains(row.state)) {
      return row;
    }
    List<ReleaseRequest> open = requests.listUnreleasedByRepo(row.repoId);
    ReleaseRequest active =
        open.stream()
            .filter(candidate -> candidate.queuedBehind == null)
            .findFirst()
            .orElse(open.isEmpty() ? null : open.get(0));
    String next;
    if (active == null) {
      next =
          "no release request of "
              + repositoryWord(row)
              + " is open; ask for a release of the branch to open the next one";
    } else {
      ReleaseRequest queued =
          open.stream()
              .filter(candidate -> active.id.equals(candidate.queuedBehind))
              .findFirst()
              .orElse(null);
      next =
          "the next release request of "
              + repositoryWord(row)
              + " is "
              + active.qualifiedId
              + (queued == null ? "" : ", with " + queued.qualifiedId + " queued behind it");
    }
    String reason =
        row.state == ReleaseRequest.State.RELEASED || row.state == ReleaseRequest.State.FINALIZED
            ? " is released: its fold is tagged, so no branch can join it any more"
            : " is already " + row.state + ", so no branch can join it";
    throw new DomainException(409, "Release request " + row.qualifiedId + reason + "; " + next);
  }

  /** The repository a refusal names: its name where the request carries one, else its id. */
  private static String repositoryWord(ReleaseRequest row) {
    return row.repoName != null && !row.repoName.isBlank() ? row.repoName : row.repoId;
  }

  /**
   * <b>Whether {@code row}'s current fold is approved, and so closed to new branches</b>
   * (qits-2526): PENDING or READY, folded, and the newest decision recorded at that {@code
   * mergedSha} is APPROVED. Every further source would re-fold it, land a new sha and leave the
   * approval behind — the gate's own invalidation, paid by the person who has to approve again — so
   * {@link #join} refuses and {@link #place} queues instead, exactly as for a frozen request. It is
   * derived on every call and never stored, as the approval gate always is: a re-fold moves {@code
   * mergedSha} and lifts it by itself, a DECLINED-newest fold is not approved, a fold nobody has
   * decided about (a repository that needs no approval among them) is not, and REJECTED, FAILED and
   * CONFLICTED are never locked. A plain read of the approval table inside the caller's transaction:
   * it never asks the git host, so it answers what was decided, not whether the policy would still
   * ask.
   */
  private boolean joinLocked(ReleaseRequest row) {
    return (row.state == ReleaseRequest.State.PENDING || row.state == ReleaseRequest.State.READY)
        && row.mergedSha != null
        && approvals
            .latestFor(row.id, row.mergedSha)
            .map(newest -> newest.decision == ReleaseRequestApproval.Decision.APPROVED)
            .orElse(false);
  }

  /**
   * The branches an approved request still admits by an explicit join (qits-2526): the repository's
   * {@code main}, a source of every request already, and the request's <b>own</b> automation
   * branches — {@code maintenance/automations/<kind>/<request>}, the last segment naming this
   * request by uuid or qualified id — which qits-maintenance joins through the same door to
   * regenerate what the request releases. Another request's automation branch is a new joiner like
   * any other.
   */
  private static boolean exemptFromApprovalLock(ReleaseRequest row, String branch, String main) {
    if (branch.equals(main)) {
      return true;
    }
    if (!isAutomationBranch(branch)) {
      return false;
    }
    String last = branch.substring(branch.lastIndexOf('/') + 1);
    return last.equals(row.id) || last.equals(row.qualifiedId);
  }

  /**
   * The 409 {@link #join} answers a new branch for an approved request (qits-2526), in {@link
   * #requireJoinable}'s shape: what the request is, why the branch cannot join it, and where it
   * should go instead — the request queued behind it, or, with none, the create door that opens one.
   * Inside the caller's transaction.
   */
  private String approvedRefusal(ReleaseRequest row) {
    String next =
        requests
            .findQueuedBehind(row.id)
            .map(queued -> "join " + queued.qualifiedId + ", queued behind it")
            .orElse(
                "ask for a release of the branch (qits release-request create) and it opens a"
                    + " request queued behind "
                    + row.qualifiedId);
    return "Release request "
        + row.qualifiedId
        + " is approved at "
        + row.mergedSha.substring(0, Math.min(8, row.mergedSha.length()))
        + ": a new branch would refold it and lapse the approval; "
        + next;
  }

  /**
   * The 409 {@link #join} answers a branch that is already a source of {@code other}, an
   * unreleased request of the same repository other than the one named (qits-2510): {@code
   * moveSource} may have carried it onto the request queued behind {@code row}, or {@code row}
   * may itself be the one queued behind {@code other} — named either way, by qualified id, so the
   * caller is told exactly which request to look at rather than merely that one exists.
   */
  private String crossRequestRefusal(ReleaseRequest row, ReleaseRequest other, String named) {
    String extra;
    if (row.id.equals(other.queuedBehind)) {
      extra = ", queued behind " + row.qualifiedId;
    } else if (other.id.equals(row.queuedBehind)) {
      extra = ", which " + row.qualifiedId + " is queued behind";
    } else {
      extra = "";
    }
    return named
        + " is already a source of "
        + other.qualifiedId
        + extra
        + "; a branch is a source of one open release request at a time";
  }

  /**
   * Re-state how urgently one named branch of an open request wants to be released. The request's
   * effective priority — the max over its named sources — follows on the next read.
   *
   * <p><b>Nothing is re-folded and nothing is announced.</b> The fold did not move: the same
   * branches are folded onto the same backing branch and the sha is the one the gates are already
   * evaluating, so asking the git host again would be a call with no content behind it and a {@code
   * ReleaseRequestChanged} would ask qits-ci for a second build of a sha it has already built. The
   * value reaches the platform on the next event that carries it anyway — {@code SCMRelease} reads
   * the sources live at release time, so an escalation made while a request waits on its gate still
   * arrives with the release. <b>The queue-ordering feature revisits this</b>: the moment something
   * downstream orders by the value, a priority-only change becomes news and this arm needs a
   * statement of its own.
   *
   * <p>Refusals, in the order they are met: a request that does not exist is a 404; a RELEASED or
   * WITHDRAWN one is a 409 ({@link #requireOpenForChange}, because re-pricing what already
   * concluded would rewrite a record); a branch this request does not name is a 404 naming it; and
   * a word naming no priority is a 400 naming the word. Implicit tag sources are not addressable
   * here — they have no row, and their urgency is the release they came from.
   */
  public ReleaseRequestDto updateSourcePriority(
      String requestId, String branch, String priority, String actor) {
    String named = requireBranch(branch);
    ReleasePriority wanted = requirePriority(priority);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row = requireOpenForChange(requestId);
              ReleaseRequestSource source =
                  sources
                      .find(row.id, ReleaseRequestSource.Kind.BRANCH, named)
                      .orElseThrow(
                          () ->
                              new NotFoundException(
                                  "Release request "
                                      + row.qualifiedId
                                      + " has no named source "
                                      + named));
              if (source.priority == wanted) {
                return;
              }
              LOG.infof(
                  "Release request %s: source %s is %s now (was %s), asked by %s",
                  requestId, named, wanted, source.priority, actor == null ? "an operator" : actor);
              source.priority = wanted;
              row.updatedAt = Instant.now();
            });
    return get(requestId);
  }

  /** The states a request's deploy hold may still be switched in (qits-2268): before it releases. */
  static final Set<ReleaseRequest.State> DEPLOY_HOLD_SWITCHABLE =
      Set.of(
          ReleaseRequest.State.PENDING,
          ReleaseRequest.State.READY,
          ReleaseRequest.State.REJECTED,
          ReleaseRequest.State.CONFLICTED);

  /**
   * Switch whether this request's deploy is <b>held for a person</b> (qits-2268): with it on, the
   * release is tagged and published as ever, and the deployment request qits-deployments opens for
   * it waits until somebody approves it there. The value rides out on {@code SCMRelease.deployHold}
   * at release time, so it must be set before the request releases: PENDING, READY, REJECTED and
   * CONFLICTED take it; every other state is a 409 saying so.
   *
   * <p><b>Nothing is re-folded, no gate is re-decided and nothing is announced</b>, on {@link
   * #updateSourcePriority}'s reasoning: the fold has not moved, and the value is read off the row
   * when the release happens. <b>Idempotent</b>: asking for the value the request already has
   * changes nothing — who switched it and when stay as they were. A switch records {@code actor}
   * and the instant in {@code deployHoldBy}/{@code deployHoldAt}, off as well as on, so the request
   * always shows who decided last.
   *
   * <p><b>A switch may say why</b> (qits-2806): {@code reason} is written with by/at into {@code
   * deployHoldReason}, null when the switch gave none, so it always belongs to the last switch.
   * Asking for the hold the request already has with no reason still changes nothing; with a
   * different reason it records that reason, and who gave it when, so a reason can be added to a
   * hold already set. {@link #deployHoldReason} has already checked it.
   *
   * @param actor the caller's principal, or null for an anonymous one
   * @param reason the one-line reason, or null for none
   */
  public ReleaseRequestDto setDeployHold(
      String requestId, boolean hold, String reason, String actor) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row =
                  requests
                      .findByIdOptional(requestId, LockModeType.PESSIMISTIC_WRITE)
                      .orElseThrow(
                          () -> new NotFoundException("Release request not found: " + requestId));
              if (!DEPLOY_HOLD_SWITCHABLE.contains(row.state)) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " is already "
                        + row.state
                        + ": a deploy hold must be set before the request releases.");
              }
              if (row.deployHold == hold
                  && (reason == null || reason.equals(row.deployHoldReason))) {
                return;
              }
              LOG.infof(
                  "Release request %s: deploy hold %s, by %s%s",
                  row.qualifiedId,
                  hold ? "on" : "off",
                  actor == null ? "an operator" : actor,
                  reason == null ? "" : ": " + reason);
              row.deployHold = hold;
              row.deployHoldBy = actor;
              row.deployHoldAt = Instant.now();
              row.deployHoldReason = reason;
              row.updatedAt = row.deployHoldAt;
            });
    return get(requestId);
  }

  /** {@link #setDeployHold(String, boolean, String, String)} with no reason. */
  public ReleaseRequestDto setDeployHold(String requestId, boolean hold, String actor) {
    return setDeployHold(requestId, hold, null, actor);
  }

  /** The most characters a deploy hold's reason may hold (qits-2806). */
  public static final int DEPLOY_HOLD_REASON_LIMIT = 120;

  /**
   * A deploy hold's reason as it is stored (qits-2806): stripped, null when absent or blank, and a
   * 400 when it spans more than one line or holds more than {@link #DEPLOY_HOLD_REASON_LIMIT}
   * characters, because the issue that quotes it has 280 characters for everything.
   */
  public static String deployHoldReason(String reason) {
    if (reason == null || reason.isBlank()) {
      return null;
    }
    String stripped = reason.strip();
    if (stripped.chars().anyMatch(Character::isISOControl)) {
      throw new DomainException(
          400, "A deploy hold's reason is one line: it holds a line break or a control character.");
    }
    if (stripped.codePointCount(0, stripped.length()) > DEPLOY_HOLD_REASON_LIMIT) {
      throw new DomainException(
          400,
          "A deploy hold's reason holds at most "
              + DEPLOY_HOLD_REASON_LIMIT
              + " characters. Put the rest on the work item.");
    }
    return stripped;
  }

  /**
   * What the move door answers (qits-1665): the request the source left, as it stands after its
   * refold, and the request queued after it, which holds the source now.
   */
  public record Moved(ReleaseRequestDto from, ReleaseRequestDto to) {}

  /**
   * <b>Move one source out of an open request into the request queued after it</b> (qits-1665) —
   * the door for a source that alone holds a shared request back: it conflicts, its check is red, or
   * it is not ready. Before this nothing removed a single source short of a release, so the way out
   * was to force-push the branch back to {@code main}'s sha (which the daemon never does and the
   * development flow forbids), to withdraw the whole request with every other source in it, or to
   * hold every other source, and the queue behind them, hostage.
   *
   * <p><b>One transaction, under the repository's row lock</b> — the lock {@link #ask} and {@link
   * #join} place a branch under, so a move and a concurrent ask cannot disagree about which request
   * is queued after this one:
   *
   * <ol>
   *   <li>The source's row leaves this request.
   *   <li>A row naming the same branch is put on the request queued behind this one ({@code
   *       queuedBehind} = this request, this request's {@code queuedNext}), keeping the moved row's
   *       priority, author, time added, feature stamp, label and causation; {@code explicit_join} is
   *       false, so it is an ordinary member there and counts toward that request's freeze like any
   *       other. Where nothing is queued yet, the move mints the queued request the way a branch
   *       asked for past the freeze does ({@link #mint} with {@code queuedBehind}): {@code main} and
   *       this branch, PENDING, unfolded.
   *   <li>The ledger takes {@code MOVED} for the branch ({@link BranchDeliveries#moved}), which is
   *       what lets {@code qits wait branch} follow it and tells its owning agent {@code fyi: your
   *       <branch> moved from <old> to <new>} — no notice of its own.
   *   <li>The move is recorded ({@code release_request_source_move}, V71) and, after the commit,
   *       announced ({@link ReleaseRequestSourceMoveAnnouncer}).
   * </ol>
   *
   * <p><b>A queued request that already holds the branch is repaired, not duplicated</b>
   * (qits-2510): the table's {@code unique (request_id, kind, name)} would otherwise 500 on a
   * branch that somehow ended up a source of both requests — {@link #join} itself refuses the
   * join that used to cause this, but a row made before that fix, or by some other path, still
   * finds the queue holding one. The source still leaves this request and its automation branches
   * still drop; only the duplicate insert onto the queue is skipped, and its existing row stands
   * unchanged as the queue's one source of that branch.
   *
   * <p>After the commit this request is folded again without the branch ({@link #remerge}), which
   * re-arms it to PENDING the way any refold does; approvals and waivers are keyed by the fold, so
   * they go stale by themselves. The queued request folds nothing until it is active: {@link
   * #activateQueuedBehind} or the sweep activates it once this one has released or been withdrawn,
   * and the moved branch releases from there.
   *
   * <p>Refusals, in the order they are met: a blank reason is a 400; a request that does not exist,
   * or a branch it does not name, is a 404; a request that is not unreleased (RELEASED, FINALIZED,
   * WITHDRAWN, OBSOLETE) is a 409 ({@link #requireOpenForChange}); so is a request that is itself
   * queued, which has no request after it; the default branch, an implicit released-tag source and
   * a stored {@code RELEASED_TAG} source are a 409, because every request carries them; and the
   * request's only branch besides the default one is a 409 pointing at withdraw, because moving it
   * would leave nothing to release.
   *
   * @param reason why the source leaves, as the mover says it — required, recorded and announced
   * @param actor the authenticated caller, recorded as {@code movedBy}
   */
  public Moved moveSource(String requestId, String branch, String reason, String actor) {
    String named = requireBranch(branch);
    if (reason == null || reason.isBlank()) {
      throw new BadRequestException(
          "A move says why: name the reason " + named + " leaves the release request");
    }
    String said = reason.trim();
    String repoId =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests
                        .findByIdOptional(requestId)
                        .map(row -> row.repoId)
                        .orElseThrow(
                            () -> new NotFoundException("Release request not found: " + requestId)));
    // Before the transaction, as ask() reads it: the classification reads the epics database, and
    // a minted queue's main row is stamped with it.
    String main = QuarkusTransaction.requiringNew().call(() -> mainOf(repoId));
    boolean mainFeature = featureBranches.isFeature(main);
    List<Activation> activated = new ArrayList<>();
    ReleaseRequestSourceMoveAnnouncer.SourceMove move =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // The repository's row lock first, the order every placement takes.
                  Repository locked =
                      repositories.findById(repoId, LockModeType.PESSIMISTIC_WRITE);
                  activated.addAll(activateStale(repoId));
                  ReleaseRequest row = requireOpenForChange(requestId);
                  requireMovable(row, named, main);
                  ReleaseRequestSource source =
                      sources
                          .find(row.id, ReleaseRequestSource.Kind.BRANCH, named)
                          .orElseThrow(
                              () ->
                                  new NotFoundException(
                                      "Release request "
                                          + row.qualifiedId
                                          + " has no named source "
                                          + named));
                  boolean others =
                      sources.listByRequest(row.id).stream()
                          .anyMatch(
                              other ->
                                  other.kind == ReleaseRequestSource.Kind.BRANCH
                                      && !other.name.equals(main)
                                      && !other.name.equals(named)
                                      // An automation's branch regenerates what this request
                                      // releases; left alone it releases nothing of anybody's.
                                      && !isAutomationBranch(other.name));
                  if (!others) {
                    throw new DomainException(
                        409,
                        named
                            + " is the only branch of release request "
                            + row.qualifiedId
                            + " besides "
                            + main
                            + ": moving it would leave nothing to release. Withdraw the request"
                            + " instead (qits release-request withdraw)");
                  }
                  ReleaseRequest queued = requests.findQueuedBehind(row.id).orElse(null);
                  boolean minted = queued == null;
                  if (minted) {
                    // The queue a branch asked for past the freeze would open: main alone, then the
                    // moved row below. Its first participant is the branch's author, not the mover.
                    queued =
                        mint(
                            repoId,
                            locked.project == null ? null : locked.project.id,
                            names.nameFor(locked).orElse(row.repoName),
                            source.addedBy,
                            main,
                            main,
                            null,
                            mainFeature,
                            mainFeature,
                            row);
                  }
                  sources.delete(source);
                  // The request's automation branches go with it (qits-1764): each sits on the old
                  // fold, which carries the source that left, so the refold would take it back in.
                  // They regenerate from the new fold.
                  List<String> dropped = dropAutomationSources(row);
                  // qits-2510: the queue may already hold this branch, from a join made before
                  // join refused one. Inserting it again breaks `unique (request_id, kind, name)`
                  // (a 500), so the queue's existing row stands as its one source, untouched.
                  ReleaseRequestSource already =
                      minted
                          ? null
                          : sources
                              .find(queued.id, ReleaseRequestSource.Kind.BRANCH, named)
                              .orElse(null);
                  if (already == null) {
                    ReleaseRequestSource carried = new ReleaseRequestSource();
                    carried.id = Ids.newId().toString();
                    carried.requestId = queued.id;
                    carried.kind = ReleaseRequestSource.Kind.BRANCH;
                    carried.name = source.name;
                    carried.priority = source.priority;
                    carried.addedAt = source.addedAt;
                    carried.addedBy = source.addedBy;
                    carried.feature = source.feature;
                    // An ordinary member of the queue: nothing joined past a freeze here.
                    carried.explicitJoin = false;
                    carried.label = source.label;
                    carried.causationId = source.causationId;
                    sources.persist(carried);
                    // Sources fold in the order they were added, main first: it is the head the
                    // fold starts from. The carried row keeps when it was first added, which
                    // predates the queue's own main row, so main is set back to just before it.
                    ReleaseRequest target = queued;
                    sources
                        .find(target.id, ReleaseRequestSource.Kind.BRANCH, main)
                        .filter(mainRow -> !mainRow.addedAt.isBefore(carried.addedAt))
                        .ifPresent(mainRow -> mainRow.addedAt = carried.addedAt.minusMillis(1));
                  }
                  // Its author takes part in the request that carries it now; the mover does not,
                  // so a desk's move leaves an unattended request unattended.
                  participants.add(queued.id, source.addedBy);
                  Instant now = Instant.now();
                  row.updatedAt = now;
                  queued.updatedAt = now;
                  deliveries.moved(row.id, row.qualifiedId, queued, named);
                  ReleaseRequestSourceMove record = new ReleaseRequestSourceMove();
                  record.id = Ids.newId().toString();
                  record.repositoryId = repoId;
                  record.fromRequestId = row.id;
                  record.toRequestId = queued.id;
                  record.branch = named;
                  record.movedBy = actor;
                  record.reason = said;
                  record.movedAt = now;
                  sourceMoves.persist(record);
                  LOG.infof(
                      "Release request %s: source %s moved to %s%s by %s: %s%s",
                      row.qualifiedId,
                      named,
                      queued.qualifiedId,
                      minted ? " (minted queued behind it)" : "",
                      actor == null ? "an operator" : actor,
                      said,
                      dropped.isEmpty() ? "" : "; automation branches dropped: " + dropped);
                  return new ReleaseRequestSourceMoveAnnouncer.SourceMove(
                      locked.project == null ? null : locked.project.id,
                      repoId,
                      row.repoName,
                      named,
                      row.id,
                      row.qualifiedId,
                      queued.id,
                      queued.qualifiedId,
                      minted,
                      actor,
                      said,
                      now);
                });
    announceMoved(move);
    remerge(
        requestId,
        named
            + " moved to "
            + move.toQualifiedId()
            + " by "
            + (actor == null ? "an operator" : actor)
            + ": "
            + said);
    activated.forEach(activation -> remerge(activation.id(), activation.why()));
    return new Moved(get(requestId), get(move.toRequestId()));
  }

  /**
   * Deletes every automation-branch source ({@link #isAutomationBranch}) of a request a person's
   * source just left (qits-1764), inside the caller's transaction, and answers their names. An
   * automation commit's only parent is the fold it was made on, and that fold carries the source
   * that left: kept as a source, the branch would fold it straight back in. The refold that follows
   * re-runs the pre-run, which regenerates from the new fold.
   *
   * <p>A push that rewrote a person's source (qits-1971) drops too, but only the automation
   * branches whose heads carry the rewritten-away tip: {@code which} narrows the drop by branch
   * name ({@link #dropAutomationSourcesCarrying}). A source that left, or was deleted, drops every
   * automation branch of the request's own ({@link #ownAutomationBranch}); one handed on from a
   * released request (qits-3592) stays.
   */
  private List<String> dropAutomationSources(ReleaseRequest row) {
    return dropAutomationSources(row, name -> ownAutomationBranch(row, name));
  }

  /**
   * Whether {@code branch} is one of {@code row}'s <b>own</b> automation branches — {@code
   * maintenance/automations/<kind>/<request>}, the last segment naming this request by uuid or
   * qualified id ({@link #exemptFromApprovalLock}'s reading). Only those were made on this request's
   * fold, so only those carry its sources and are dropped with a source that left (qits-1764).
   * Another request's automation branch here was handed on by a release that did not carry it
   * (qits-3592): it sits on that release's tagged fold, carries nothing of this request's sources,
   * and holds a commit nothing else releases, so it stays.
   */
  private static boolean ownAutomationBranch(ReleaseRequest row, String branch) {
    if (!isAutomationBranch(branch)) {
      return false;
    }
    String last = branch.substring(branch.lastIndexOf('/') + 1);
    return last.equals(row.id) || last.equals(row.qualifiedId);
  }

  /**
   * {@link #dropAutomationSources(ReleaseRequest)}, narrowed to the automation branches {@code
   * which} accepts.
   */
  private List<String> dropAutomationSources(
      ReleaseRequest row, java.util.function.Predicate<String> which) {
    List<String> dropped = new ArrayList<>();
    for (ReleaseRequestSource other : sources.listByRequest(row.id)) {
      if (other.kind == ReleaseRequestSource.Kind.BRANCH
          && isAutomationBranch(other.name)
          && which.test(other.name)) {
        dropped.add(other.name);
        sources.delete(other);
      }
    }
    return dropped;
  }

  /**
   * The refusals of {@link #moveSource} that need no source row (qits-1665): a queued request has
   * no request after it, and the default branch and the released tags are on every request.
   */
  private void requireMovable(ReleaseRequest row, String named, String main) {
    if (isAutomationBranch(named)) {
      throw new DomainException(
          409,
          named
              + " is an automation's branch of release request "
              + row.qualifiedId
              + ": it regenerates what this request releases and goes with it, so it cannot be"
              + " moved");
    }
    if (row.queuedBehind != null) {
      throw new DomainException(
          409,
          "Release request "
              + row.qualifiedId
              + " is queued behind "
              + qualifiedIdOf(row.queuedBehind)
              + ": no request is queued after a queued one, so "
              + named
              + " cannot be moved out of it");
    }
    if (main.equals(named)) {
      throw new DomainException(
          409,
          named
              + " is the default branch of "
              + repositoryWord(row)
              + ": every release request folds it, so it cannot be moved");
    }
    String tag = named.startsWith("refs/tags/") ? named.substring("refs/tags/".length()) : named;
    boolean implicit =
        implicitFor(row.repoId).stream().anyMatch(pending -> tag.equals(pending.tagName));
    boolean storedTag =
        sources.find(row.id, ReleaseRequestSource.Kind.RELEASED_TAG, tag).isPresent();
    if (implicit || storedTag || named.startsWith("refs/tags/")) {
      throw new DomainException(
          409,
          named
              + " is a released tag of "
              + repositoryWord(row)
              + ", an implicit source of every request until it reaches main: it cannot be moved");
    }
  }

  /** {@code ReleaseRequestSourceMoved}, after the move's commit. Never throws: the move happened. */
  private void announceMoved(ReleaseRequestSourceMoveAnnouncer.SourceMove move) {
    if (!sourceMoveAnnouncers.isResolvable()) {
      return;
    }
    try {
      sourceMoveAnnouncers.get().onSourceMoved(move);
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not announce %s moving from %s to %s",
          move.branch(),
          move.fromQualifiedId(),
          move.toQualifiedId());
    }
  }

  /**
   * Withdraw an open request: the ask is moot and a person (or the branch's deletion) said so.
   * WITHDRAWN is terminal and leaves its branches free — the next ask mints a fresh request rather
   * than reviving this one, and a push no longer re-merges it. A request already settled (RELEASED,
   * WITHDRAWN) refuses with a 409 naming its state: withdrawing what already concluded would rewrite
   * a record.
   *
   * <p>Also asks qits-ci to cancel this request's runs, the same best-effort call {@link #cancel}
   * makes for a supersession: a run still building this request's backing branch has nothing left to
   * report to, since the next fold this branch could ever see belongs to a different request.
   */
  public ReleaseRequestDto withdraw(String id, String reason, String actor) {
    record Withdrawn(String repoId, String repoName, String gateTicketId, String detail) {}
    Withdrawn withdrawn =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row = requireOpenForChange(id);
                  states.move(row, ReleaseRequest.State.WITHDRAWN);
                  deliveries.withdrawn(row);
                  row.detail =
                      (reason == null || reason.isBlank())
                          ? "Withdrawn by " + (actor == null ? "an operator" : actor)
                          : reason.trim();
                  row.retryable = false;
                  row.updatedAt = Instant.now();
                  return new Withdrawn(row.repoId, row.repoName, row.gateTicketId, row.detail);
                });
    automationLedger.forget(id);
    cancel(withdrawn.repoId(), id, "was withdrawn");
    closeGateTicket(
        id,
        withdrawn.gateTicketId(),
        withdrawn.repoName(),
        UnattendedGateTickets.Ending.WITHDRAWN,
        withdrawn.detail());
    // The withdrawn request was the active one, or a queue: whatever waited behind it is active now
    // (epic qits-1580). Withdrawing is the escape for an active request nobody will fix.
    activateQueuedBehind(id);
    return get(id);
  }

  /**
   * <b>A RELEASED request whose deploy was declined ends WITHDRAWN</b> (qits-2271) — the end of a
   * request a person ruled must not ship, after its tag was cut. Reached only through {@link
   * ReleaseFinalization#onDeployDeclined}, from the {@code DeploymentRequestDeclined} event or the
   * deployment reconcile; {@link #withdraw} keeps refusing RELEASED, because a person withdrawing
   * a released request by hand would end it while its deployment may still be going live.
   *
   * <p><b>Idempotent, and a no-op for anything but a RELEASED request whose tag has not merged</b>:
   * a second event, the reconcile after the event, a FINALIZED request, an unknown one and a
   * version that is not the request's own all log and return false.
   *
   * <p>In one transaction, under the repository's row lock (the lock {@link #request} and {@link
   * #obsolete} take): RELEASED → WITHDRAWN, {@code retryable=false}, the detail naming the version,
   * who declined it, the deployment request and the note; the tag row stamped {@code declinedAt},
   * which takes it out of the implicit source set and every owed-merge read — <b>never {@code
   * mergedAt}</b>, so the git tag stays on the host as the only copy of the work; and the branches
   * the tag released WITHDRAWN ({@link BranchDeliveries#withdrawnAfterTag}). After the commit, as
   * {@link #withdraw} does: the automations note forgotten, the request's QA runs cancelled, its
   * gate ticket closed WITHDRAWN, whatever is queued behind it activated — and every unreleased
   * request of the repository re-folded, {@link #settleTagsOnMain}'s path, because the active one
   * folded the declined tag in as an implicit source and must drop it. Its {@link #evaluate} hold
   * no longer sees the declined request either, which is WITHDRAWN now.
   *
   * @param version the declined version, checked against the request's own tag; null skips the check
   * @param declinedBy who declined it, or null for an unnamed operator
   * @param note what they said, or null/blank for nothing
   * @param deploymentRequestId qits-deployments' request that was declined, or null
   * @return whether this call ended the request
   */
  boolean endDeclined(
      String requestId,
      String version,
      String declinedBy,
      String note,
      String deploymentRequestId) {
    String repoId =
        QuarkusTransaction.requiringNew()
            .call(() -> requests.findByIdOptional(requestId).map(row -> row.repoId).orElse(null));
    if (repoId == null) {
      LOG.infof("A declined deploy names release request %s, which does not exist", requestId);
      return false;
    }
    record Declined(
        String repoId,
        String repoName,
        String qualifiedId,
        String gateTicketId,
        String detail,
        String tagName) {}
    Declined declined =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  repositories.findById(repoId, LockModeType.PESSIMISTIC_WRITE);
                  ReleaseRequest row = requests.findByIdOptional(requestId).orElse(null);
                  if (row == null || row.state != ReleaseRequest.State.RELEASED) {
                    LOG.infof(
                        "The deploy of %s was declined, but release request %s is %s; nothing"
                            + " to end",
                        version,
                        row == null ? requestId : row.qualifiedId,
                        row == null ? "gone" : row.state);
                    return null;
                  }
                  ReleasedTagPendingMerge tag = pendingTags.findByRequest(row.id).orElse(null);
                  if (tag != null && tag.mergedAt != null) {
                    LOG.warnf(
                        "The deploy of %s was declined, but its tag already reached main; release"
                            + " request %s is left RELEASED",
                        tag.tagName,
                        row.qualifiedId);
                    return null;
                  }
                  String released =
                      tag != null && tag.tagName != null && !tag.tagName.isBlank()
                          ? tag.tagName
                          : row.version;
                  if (version != null
                      && !version.isBlank()
                      && released != null
                      && !released.equals(version.trim())) {
                    LOG.warnf(
                        "A declined deploy of %s names release request %s, which released %s;"
                            + " nothing is ended",
                        version,
                        row.qualifiedId,
                        released);
                    return null;
                  }
                  Instant now = Instant.now();
                  states.move(row, ReleaseRequest.State.WITHDRAWN);
                  row.detail =
                      declinedDetail(
                          released != null ? released : version,
                          declinedBy,
                          deploymentRequestId,
                          note);
                  row.retryable = false;
                  row.updatedAt = now;
                  if (tag != null && tag.declinedAt == null) {
                    tag.declinedAt = now;
                  }
                  deliveries.withdrawnAfterTag(row);
                  return new Declined(
                      row.repoId,
                      row.repoName,
                      row.qualifiedId,
                      row.gateTicketId,
                      row.detail,
                      tag == null ? released : tag.tagName);
                });
    if (declined == null) {
      return false;
    }
    LOG.infof(
        "Release request %s is withdrawn: %s. Its tag %s stays on the git host and leaves every"
            + " fold",
        declined.qualifiedId(),
        declined.detail(),
        declined.tagName());
    automationLedger.forget(requestId);
    cancel(declined.repoId(), requestId, "was withdrawn: its deploy was declined");
    closeGateTicket(
        requestId,
        declined.gateTicketId(),
        declined.repoName(),
        UnattendedGateTickets.Ending.WITHDRAWN,
        declined.detail());
    activateQueuedBehind(requestId);
    // The active request folded the declined tag in as an implicit source; its fold must drop it.
    remergeOpenOf(
        declined.repoId(),
        null,
        "the released tag "
            + declined.tagName()
            + " was declined and leaves the implicit sources");
    return true;
  }

  /**
   * {@code "Deploy of <v> declined by <who> (deployment request <id>): <note>"} (qits-2271), each
   * optional part left out where it is unknown.
   */
  static String declinedDetail(
      String version, String declinedBy, String deploymentRequestId, String note) {
    return "Deploy of "
        + version
        + " declined by "
        + (declinedBy == null || declinedBy.isBlank() ? "an operator" : declinedBy)
        + (deploymentRequestId == null || deploymentRequestId.isBlank()
            ? ""
            : " (deployment request " + deploymentRequestId + ")")
        + (note == null || note.isBlank() ? "" : ": " + note.trim());
  }

  /**
   * <b>Approve this request's current fold</b> — the person's half of the second gate, and the one
   * verb on this class whose whole content is a person's judgement rather than a fact about a
   * repository.
   *
   * <p>See {@link #decide} for every refusal and for why the stated {@code mergedSha} is required.
   * What is worth saying here is what happens <em>after</em> the row lands: the gate is asked again,
   * so a fold whose build is already green releases on the click rather than at the sweep's next
   * pass. That is the difference between a door and a suggestion — a person who has just approved a
   * release watches for it to start, and a request that sat PENDING for another thirty seconds would
   * read as an approval that did not take.
   *
   * @param mergedSha the fold being approved, as the caller last saw it. Not optional; see {@link
   *     #decide}.
   * @param note what they want on the record, or null/blank for nothing. An approval often says
   *     nothing, which is why this is nullable where {@code mergedSha} is not.
   * @param actor who decided — the forwarded principal, and the point of the whole gate.
   */
  public ReleaseRequestDto approve(String id, String mergedSha, String note, Approver approver) {
    return decide(id, mergedSha, note, approver, ReleaseRequestApproval.Decision.APPROVED);
  }

  /** {@link #approve} by a verified person — every decider before epic qits-1038. */
  public ReleaseRequestDto approve(String id, String mergedSha, String note, String person) {
    return approve(id, mergedSha, note, Approver.person(person));
  }

  /**
   * <b>Decline this request's current fold.</b> The mirror of {@link #approve} and, deliberately,
   * <em>not</em> a second withdraw: a decline is answerable and a withdrawal is not.
   *
   * <p>What it lands is a REJECTED request carrying the decider's own sentence — and REJECTED is a
   * state a request comes back from. Pushing a fix onto one of its branches re-folds it, the new
   * merged sha leaves the decline behind (a decision names the fold it judged, so nothing has to be
   * cleared), and the request is PENDING again waiting for both gates afresh. That is the ordinary
   * way to answer a decline, and it is the same move that answers a red build. {@link #withdraw} is
   * the other verb and it is terminal: it says the ask itself was moot, frees the branches, and the
   * next release ask mints a fresh request rather than reviving this one.
   *
   * <p>So the two are not ranked and a caller must not treat one as a stronger form of the other.
   * "Not this content" is a decline; "not this release" is a withdrawal.
   */
  public ReleaseRequestDto decline(String id, String mergedSha, String note, Approver approver) {
    return decide(id, mergedSha, note, approver, ReleaseRequestApproval.Decision.DECLINED);
  }

  /** {@link #decline} by a verified person. */
  public ReleaseRequestDto decline(String id, String mergedSha, String note, String person) {
    return decline(id, mergedSha, note, Approver.person(person));
  }

  /**
   * The delivery desk decides only its own project's requests (qits-1596). It holds only {@code
   * desk} of its project, which never qualifies elsewhere, so this is a guard rather than a rule:
   * another project's desk is a 403 before anything else is read, either verb, with a sentence that
   * says why rather than a requirement it cannot meet.
   */
  private static void requireOwnProjectOfDesk(ReleaseRequest row, Approver approver) {
    if (approver == null || !approver.isDesk()) {
      return;
    }
    String deskProject = approver.deskProject();
    if (deskProject == null || !deskProject.equals(row.projectId)) {
      throw new DomainException(
          403,
          "The delivery desk of project "
              + deskProject
              + " decides only its own project's requests, and release request "
              + row.qualifiedId
              + " belongs to project "
              + row.projectId
              + ".");
    }
  }

  /**
   * The one path both doors take, because they differ in <b>exactly one value</b> — the word written
   * into the row — and in nothing else. Every refusal below protects both verbs equally: there is no
   * sense in which declining is the safer half that could be let through a check approving is held
   * by, and two copies of five refusals is how one of them comes to be five and the other four.
   *
   * <p>Refusals, in the order they are met, and each of them a 409 rather than a 404 or a 400
   * because in every case the caller named something real and asked for something that cannot be
   * done to it:
   *
   * <ol>
   *   <li><b>The request does not exist</b> — a 404, the only one here, since nothing was named.
   *   <li><b>Its fold is past deciding about.</b> RELEASED, FINALIZED, WITHDRAWN and OBSOLETE have
   *       all been tagged or abandoned and a decision about them would be a decision about a record
   *       — a RELEASED request is still <em>open</em>, but what it is open on is a publish run and a
   *       deployment, neither of which a person's yes can answer. READY refuses too, which the other write paths do not
   *       do: a READY request has passed both gates and has been handed to the worker, so there is
   *       no gate left to answer and an approval landing beside an execution already in flight would
   *       be a row nothing ever reads. PENDING, REJECTED, FAILED and CONFLICTED are all decidable —
   *       a request rejected by a decline is exactly the one somebody may want to approve after a
   *       conversation, and a re-fold of any of them puts the decision to work.
   *   <li><b>The fold has no approval requirement.</b> A caller error rather than a no-op, and
   *       loudly: a door that quietly recorded an approval nobody would ever read is a door an
   *       operator believes they have used. It is also the exact shape of a UI showing an Approve
   *       button on a repository that never needed one, which is a bug worth hearing about.
   *   <li><b>The request has no fold yet.</b> There is nothing to have an opinion about — no content
   *       has been computed — and an approval with no sha would be a standing yes to whatever this
   *       request becomes next, which is the one thing the whole design refuses.
   *   <li><b>The stated fold is not the current one</b>, and this is the point of the parameter.
   *   <li><b>Approve: no requirement is open at the fold</b> — every one is satisfied already — a
   *       409, unless the caller's own decline at the fold is what this approval lifts.
   *   <li><b>The caller may satisfy none of them</b> (epic qits-1038) — a <b>403</b>, the one refusal
   *       here about who is asking rather than about the request: approve needs a role an <em>open</em>
   *       requirement admits, decline a role <em>any</em> requirement admits, and a requirement that
   *       excludes the request's authors refuses an author whatever they hold. The sentence names
   *       every requirement concerned and the roles it admits, so the caller learns whom to ask.
   * </ol>
   *
   * <p><b>The approver is not bound to the request's project.</b> A reviewer from project A
   * approves in project B; eligibility — a role the requirement admits — is the binding.
   *
   * <p><b>Why {@code mergedSha} is a required argument and not read off the row.</b> A person
   * approves <em>content</em>: they opened the request, read what the fold brought in, and said yes
   * to that. A push landing between the reading and the click re-folds the request onto content they
   * have never seen, and a door that took the sha from the row would silently transfer their yes to
   * it — which is precisely the escalation the approval gate exists to prevent, arriving through the
   * approval gate itself. So the caller states what it is approving and a mismatch refuses. <b>The
   * refusal names the current sha</b>, so the SPA can say "this changed while you were reading — here
   * is what it is now" and offer the re-read, rather than "conflict" and a shrug.
   *
   * <p><b>The write is one transaction and the re-evaluation is outside it</b>, the shape every
   * ledger arrival in this class already has: {@link #evaluate} opens its own transaction, reaches
   * {@link ActiveBuilds} over HTTP and may enqueue an execution, none of which belongs inside the
   * transaction that recorded a decision. <b>Both verbs call it</b>, and the symmetry is not
   * decorative — {@code evaluate} is the only place a decision becomes a state, so without the call
   * an approval would not release and a decline would not reject until the sweep came round. The
   * request the caller gets back has already been through the gate.
   *
   * <p>A decline of a fold CI has not vouched for is therefore recorded and leaves the request
   * PENDING, still saying it is waiting for a verdict — the build gate is asked first and a decision
   * cannot jump it. The row is not wasted: it is the current decision at that fold, so the moment
   * the build lands green the request rejects with the person's sentence.
   */
  private ReleaseRequestDto decide(
      String id,
      String mergedSha,
      String note,
      Approver approver,
      ReleaseRequestApproval.Decision decision) {
    String fold = requireStatedFold(mergedSha, decision);
    String said = (note == null || note.isBlank()) ? null : note.trim();
    String actor =
        approver == null || approver.name() == null || approver.name().isBlank()
            ? "an operator"
            : approver.name().trim();
    // The delivery desk approves only once every gate before approval has passed (epic
    // qits-1440): read them as the request's own read answers them, before the decision's
    // transaction, since that read is made outside any transaction. The fold it was of is checked
    // against the locked row below.
    ReleaseRequestDto deskRead =
        decision == ReleaseRequestApproval.Decision.APPROVED && approver != null && approver.isDesk()
            ? get(id)
            : null;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row =
                  requests
                      .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
                      .orElseThrow(
                          () -> new NotFoundException("Release request not found: " + id));
              requireOwnProjectOfDesk(row, approver);
              requireDecidable(row, decision);
              List<ApprovalRequirement> requirements = approvalPolicy.requirementsFor(row);
              if (requirements.isEmpty()) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " needs no approval, so there is nothing here"
                        + " to "
                        + verb(decision)
                        + ".");
              }
              if (row.mergedSha == null) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " has not been folded yet, so there is no content to "
                        + verb(decision)
                        + ".");
              }
              if (!row.mergedSha.equals(fold)) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " is on "
                        + row.mergedSha
                        + " now, not "
                        + fold
                        + "; re-read it and "
                        + verb(decision)
                        + " the fold you are looking at.");
              }
              Set<String> authors =
                  Set.copyOf(ApprovalNotices.authorsOf(sources.listByRequest(row.id)));
              List<ApprovalRole> held =
                  approver == null ? List.of() : approver.heldRelativeTo(row.projectId);
              Set<String> names = new LinkedHashSet<>(Set.of(actor));
              if (approver != null) {
                names.addAll(approver.names());
              }
              List<ReleaseRequestApproval> atFold = approvals.atFold(row.id, row.mergedSha);
              ApprovalStanding standing =
                  ApprovalStanding.of(requirements, atFold, authors, approvalRoles::rolesOf);
              List<ApprovalRequirement> concerned = requirements;
              if (decision == ReleaseRequestApproval.Decision.APPROVED) {
                boolean liftsOwnDecline =
                    atFold.stream()
                        .filter(previous -> previous.actor.equals(actor))
                        .findFirst()
                        .map(previous -> previous.decision == ReleaseRequestApproval.Decision.DECLINED)
                        .orElse(false);
                if (standing.open().isEmpty() && !liftsOwnDecline) {
                  throw new DomainException(
                      409,
                      "Every approval requirement of release request "
                          + row.qualifiedId
                          + " at "
                          + shortSha(row.mergedSha)
                          + " is satisfied already, so there is nothing to approve.");
                }
                if (!standing.open().isEmpty()) {
                  concerned = standing.open();
                }
              }
              // The delivery desk (epic qits-1440): approving as the desk is checked against the
              // owner's rule first, so its refusals name the rule; declining it does not do.
              String recordedNote = said;
              if (decision == ReleaseRequestApproval.Decision.APPROVED) {
                Optional<String> rule = deskApprovals.ruleFor(approver, concerned);
                if (rule.isPresent()) {
                  deskApprovals.requireAllowed(
                      rule.get(),
                      row,
                      approver,
                      deskRead == null ? null : deskRead.mergedSha(),
                      deskRead == null ? List.of() : deskRead.qualityGates(),
                      sources.listByRequest(row.id),
                      mainOf(row.repoId),
                      archetypeOf(row.repoId),
                      concerned);
                  recordedNote = DeskApprovalPolicy.note(rule.get(), said);
                }
              }
              boolean eligible =
                  concerned.stream()
                      .anyMatch(
                          requirement ->
                              ApprovalStanding.qualifies(requirement, held, names, authors));
              if (!eligible) {
                throw new DomainException(
                    403, notEligible(row, decision, concerned, held, names, authors));
              }
              if (decision == ReleaseRequestApproval.Decision.DECLINED) {
                deskApprovals.refuseDecline(held, concerned, names, authors);
              }
              ReleaseRequestApproval approval = new ReleaseRequestApproval();
              approval.id = Ids.newId().toString();
              approval.requestId = row.id;
              approval.mergedSha = row.mergedSha;
              approval.decision = decision;
              approval.actor = actor;
              approval.approverRoles = approvalRoles.stored(held);
              approval.note = recordedNote;
              approval.decidedAt = Instant.now();
              approval.persist();
              // A decision is movement, and the project worklist is ordered by this column: a
              // request somebody has just answered belongs at the top of it whether or not the gate
              // that follows changes the state.
              row.updatedAt = approval.decidedAt;
              // A requirement already announced at this fold moves on now — SATISFIED, DECLINED —
              // rather than at the gate's next pass; one never announced waits for the gate.
              List<ReleaseRequestApproval> after = new ArrayList<>(atFold);
              after.add(approval);
              approvalNotices.reconcile(
                  row,
                  requirements,
                  ApprovalStanding.of(requirements, after, authors, approvalRoles::rolesOf),
                  false);
              LOG.infof(
                  "Release request %s %s by %s (%s) at %s",
                  id, decision, approval.actor, approval.approverRoles, shortSha(row.mergedSha));
            });
    evaluate(id, null);
    return get(id);
  }

  /**
   * The 403's sentence: what the caller asked, which requirements were concerned and whom each
   * admits, what the caller holds — so the caller learns whom to ask instead.
   */
  private String notEligible(
      ReleaseRequest row,
      ReleaseRequestApproval.Decision decision,
      List<ApprovalRequirement> concerned,
      List<ApprovalRole> held,
      Set<String> names,
      Set<String> authors) {
    List<String> each = new ArrayList<>();
    boolean excludedAsAuthor = false;
    for (ApprovalRequirement requirement : concerned) {
      boolean author =
          requirement.excludesAuthors() && names.stream().anyMatch(authors::contains);
      excludedAsAuthor |= author;
      each.add(
          requirement.id()
              + " ("
              + requirement.reason()
              + ") admits "
              + String.join(", ", approvalRoles.renderAll(requirement.admits()))
              + (requirement.excludesAuthors() ? ", not the request's authors" : ""));
    }
    return "You may not "
        + verb(decision)
        + " release request "
        + row.qualifiedId
        + " at "
        + shortSha(row.mergedSha)
        + ": "
        + (decision == ReleaseRequestApproval.Decision.APPROVED ? "its open" : "its")
        + " approval requirements are "
        + String.join("; ", each)
        + ". You hold "
        + (held.isEmpty() ? "no approval role" : String.join(", ", approvalRoles.renderAll(held)))
        + (excludedAsAuthor ? ", and you are one of the request's authors" : "")
        + ".";
  }

  /**
   * <b>A decision names a fold, so a caller that named none has not made one.</b> A 400 rather than
   * one of {@link #decide}'s 409s, and the difference is real: every refusal there is about the
   * state of a request that exists, while this is a request body with a required field missing —
   * most plausibly a caller that has not been taught the parameter at all, and which would otherwise
   * meet a mismatch message naming a sha it never sent.
   */
  private static String requireStatedFold(
      String mergedSha, ReleaseRequestApproval.Decision decision) {
    if (mergedSha == null || mergedSha.isBlank()) {
      throw new BadRequestException(
          "State the mergedSha you are about to " + verb(decision) + "; a decision names a fold.");
    }
    return mergedSha.trim();
  }

  /**
   * The states a decision may be made in — everything that is still open, plus the two blocked ones
   * a decision is the way out of. See {@link #decide}'s second refusal for the argument; this is
   * deliberately <b>not</b> {@link #requireOpenForChange}, which lets READY through because adding a
   * source to a request the worker is about to execute is a race the re-fold settles, while
   * approving one is a row nothing would ever read.
   */
  private static void requireDecidable(
      ReleaseRequest row, ReleaseRequestApproval.Decision decision) {
    if (row.state == ReleaseRequest.State.READY) {
      throw new DomainException(
          409,
          "Release request "
              + row.qualifiedId
              + " has passed its gates and is being released; there is nothing left to "
              + verb(decision)
              + ".");
    }
    if (!ReleaseRequestRepository.UNRELEASED.contains(row.state)) {
      throw new DomainException(
          409,
          "Release request "
              + row.qualifiedId
              + " is already "
              + row.state
              + "; a request that has concluded cannot be "
              + (decision == ReleaseRequestApproval.Decision.APPROVED ? "approved" : "declined")
              + ".");
    }
  }

  /** The verb a caller used, so a refusal is a sentence about what they asked for. */
  private static String verb(ReleaseRequestApproval.Decision decision) {
    return decision == ReleaseRequestApproval.Decision.APPROVED ? "approve" : "decline";
  }

  /**
   * <b>Waive the automations gate for this request's current fold</b> (epic qits-978) — a person's
   * escape for the day qits-maintenance itself is broken and its own fix is the request its
   * automations are holding (cf. "the deployer refuses its own fix").
   *
   * <p>Recorded durably, like an approval, and about a sha like one: the stated {@code foldSha} must
   * be the request's current fold, so a push landing between reading and clicking is a 409 naming the
   * fold the request is on now rather than a waiver silently transferred to content nobody looked
   * at. The re-fold that follows any later push leaves the waiver behind, which is the point.
   *
   * <p>Refusals, in the order they are met: 404 for a request that is not this repository's; 409 for
   * one that is READY or has concluded (nothing left to waive), for a repository the automations gate
   * does not hold, for a request with no fold yet, and for a stated fold that is not the current one.
   * A blank fold or reason is a 400 — a waiver nobody can explain later is the one worth refusing.
   *
   * <p>The gate is asked again after the write, so a fold whose other gates are already satisfied
   * releases on the click, and the answer is the request as it then stands.
   */
  public ReleaseRequestDto waiveAutomations(
      String repoId, String id, String foldSha, String reason, String actor) {
    if (foldSha == null || foldSha.isBlank()) {
      throw new BadRequestException(
          "foldSha is required: a waiver names the fold it waives, which is what stops it covering"
              + " content nobody looked at.");
    }
    if (reason == null || reason.isBlank()) {
      throw new BadRequestException("reason is required: say why this fold may ship without them.");
    }
    String fold = foldSha.trim();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row =
                  requests
                      .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
                      .filter(candidate -> candidate.repoId.equals(repoId))
                      .orElseThrow(
                          () -> new NotFoundException("Release request not found: " + id));
              if (row.state == ReleaseRequest.State.READY
                  || !ReleaseRequestRepository.UNRELEASED.contains(row.state)) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " is "
                        + row.state
                        + "; there is no automations gate left to waive.");
              }
              if (!automationsApply(row.repoId)) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " is held by no automations gate, so there is nothing here to waive.");
              }
              if (row.mergedSha == null) {
                throw new DomainException(
                    409,
                    "Release request " + row.qualifiedId + " has not been folded yet, so there is no fold to waive.");
              }
              if (!row.mergedSha.equals(fold)) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " is on "
                        + row.mergedSha
                        + " now, not "
                        + fold
                        + "; re-read it and waive the fold you are looking at.");
              }
              ReleaseRequestAutomationWaiver waiver = new ReleaseRequestAutomationWaiver();
              waiver.id = Ids.newId().toString();
              waiver.requestId = row.id;
              waiver.mergedSha = row.mergedSha;
              waiver.actor = actor == null || actor.isBlank() ? "an operator" : actor.trim();
              waiver.reason = reason.trim();
              waiver.waivedAt = Instant.now();
              waiver.persist();
              row.updatedAt = waiver.waivedAt;
              LOG.infof(
                  "Release request %s: the automations gate was waived at %s by %s: %s",
                  id, shortSha(row.mergedSha), waiver.actor, waiver.reason);
            });
    // A request the automations REJECTED at this fold is reopened by the waiver (qits-1199); a red
    // build or a decline is not, and the evaluation below then leaves it where it is.
    reopenAutomationRejection(id, "its automations were waived at this fold");
    evaluate(id, null);
    return get(id);
  }

  /**
   * <b>Let this request start QA past one upstream request</b> (epic qits-897, qits-914) — a
   * person's override of gate 3 for exactly one pair. Gate 3 holds a fresh fold before QA while a
   * request upstream of it is building; this says "do not wait for <em>that</em> one". It lifts
   * nothing else: another active upstream still holds, and every other gate is untouched.
   *
   * <p><b>About the pair, not a fold</b>: a re-fold of either request keeps the override, and so
   * does the upstream going inactive and building again. Writing it twice is the same row — the
   * newest person, time and note win.
   *
   * <p>Refusals, in the order they are met: 404 for a request, or an upstream request, that does not
   * exist (the upstream is looked up in this request's project, by uuid or qualified id); 409 unless
   * this request is PENDING with a fold and no QA verdict at it (gate 3's own applicability); 409
   * "The override is moot" unless the upstream request is active now <em>and</em> upstream of this
   * one — an override of a request that holds nothing would be a row nobody reads.
   *
   * <p>The gate is asked again after the write, so a fold nothing else holds is announced {@code
   * preRun=DONE} on the click, and the answer is the request as it then stands.
   *
   * @param upstreamReference the upstream request's uuid or qualified id
   * @param note what the person wants on the record, or null/blank for nothing
   * @param actor the verified person, or the delivery desk's token subject ({@code
   *     PersonCheck.requireAdminOrDesk}, qits-1596); the point of the row
   */
  public ReleaseRequestDto overrideUpstream(
      String id, String upstreamReference, String note, String actor) {
    if (upstreamReference == null || upstreamReference.isBlank()) {
      throw new BadRequestException(
          "upstreamRequestId is required: an override names the one upstream request it lifts.");
    }
    String said = note == null || note.isBlank() ? null : note.trim();
    String person = actor == null || actor.isBlank() ? "an operator" : actor.trim();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row =
                  requests
                      .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
                      .orElseThrow(
                          () -> new NotFoundException("Release request not found: " + id));
              ReleaseRequest upstream =
                  requests
                      .findByReference(null, upstreamReference.trim())
                      .filter(
                          candidate ->
                              row.projectId != null && row.projectId.equals(candidate.projectId))
                      .orElseThrow(
                          () ->
                              new NotFoundException(
                                  "Release request not found in this request's project: "
                                      + upstreamReference.trim()));
              String upstreamName =
                  upstream.qualifiedId == null ? upstream.id : upstream.qualifiedId;
              if (row.state != ReleaseRequest.State.PENDING
                  || row.mergedSha == null
                  || CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null)
                      .isPresent()) {
                throw new DomainException(
                    409,
                    "Release request "
                        + row.qualifiedId
                        + " is not waiting to start QA (it must be PENDING, with a fold and no QA"
                        + " verdict at it), so there is no upstream gate to override.");
              }
              boolean building =
                  upstreamRequests.activeFor(row, true).stream()
                      .anyMatch(
                          one -> one.active() && one.known() && upstream.id.equals(one.requestId()));
              if (!building) {
                throw new DomainException(
                    409, "The override is moot: " + upstreamName + " is not building");
              }
              ReleaseRequestUpstreamOverride override =
                  upstreamOverrides.forPair(row.id, upstream.id).orElse(null);
              if (override == null) {
                override = new ReleaseRequestUpstreamOverride();
                override.requestId = row.id;
                override.upstreamRequestId = upstream.id;
                override.decidedBy = person;
                override.decidedAt = Instant.now();
                override.note = said;
                override.persist();
              } else {
                override.decidedBy = person;
                override.decidedAt = Instant.now();
                override.note = said;
              }
              row.updatedAt = override.decidedAt;
              LOG.infof(
                  "Release request %s: gate 3 overridden for upstream request %s by %s%s",
                  row.qualifiedId, upstreamName, person, said == null ? "" : ": " + said);
            });
    evaluate(id, null);
    return get(id);
  }

  /**
   * <b>Run one automation again, now, on this request's current fold</b> — qits-maintenance's re-run
   * door, forwarded for the release request page's button (epic qits-978). It decides nothing here:
   * the run's outcome arrives the way every automation outcome does, on the next read of the
   * request's automations, so the answer is the far side's id and not the request.
   *
   * <p>Like the pipeline-phase rerun, a far side's refusal reaches the caller <b>with its status and
   * its sentence intact</b> — a run already active for (request, kind), the request not open, bumping
   * off, an unknown kind — because that sentence is the fact the person pressing the button has not
   * got. No port, or a port with nowhere to ask, or one that could not be reached, is a 503.
   *
   * <p><b>A port that sent the ask and got no answer in time is a 504, and never a 503</b>
   * (qits-1625). The far side may have opened the run before the bound ran out, so "could not be
   * asked" would tell the person nothing ran when it may have; the sentence says the outcome is
   * unknown and names where to look instead, and a second press settles it — 409 if the first one
   * did open the run. The same best-effort reconsideration an accepted run gets is made first,
   * because it re-reads the truth from the far side rather than assuming either answer.
   *
   * @return the far side's id for the run it accepted
   */
  public String rerunAutomation(String repoId, String id, String kind) {
    ReleaseRequest row = requireRequestOf(repoId, id);
    requireNotQueued(row);
    if (kind == null || kind.isBlank()) {
      throw new BadRequestException("Name the automation to run again.");
    }
    if (!automationRefresh.configured()) {
      throw new DomainException(
          503, "No qits-maintenance is configured, so no automation of this request can be run.");
    }
    String repoName =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    repositories
                        .findByIdOptional(row.repoId)
                        .flatMap(repository -> names.nameFor(repository))
                        .orElse(null));
    ReleaseRequestAutomations.Run run;
    try {
      run = automationPort.get().rerun(repoName, id, kind.trim());
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug, and the caller still gets an answer.
      LOG.warnf(e, "The automations port threw re-running %s of release request %s", kind, id);
      run = ReleaseRequestAutomations.Run.unreachable(e.toString());
    }
    if (run == null) {
      run = ReleaseRequestAutomations.Run.unreachable("no answer");
    }
    if (run.wasAccepted()) {
      LOG.infof("Release request %s: %s was asked to run again (%s)", id, kind, run.id());
      reopenAfterRerun(id);
      return run.id();
    }
    if (run.wasRefused()) {
      throw new DomainException(
          run.refusal(),
          run.detail() == null ? "qits-maintenance refused to run " + kind + " again." : run.detail());
    }
    if (run.wasUnknown()) {
      String named = row.qualifiedId == null ? id : row.qualifiedId;
      LOG.warnf(
          "Release request %s: %s was asked to run again and qits-maintenance did not answer (%s);"
              + " whether it runs is unknown",
          named, kind, run.detail());
      // Best effort and self-guarding: it re-reads the automations, so a run that was opened is
      // learned now rather than on the next sweep.
      reopenAfterRerun(id);
      throw new DomainException(
          504,
          "qits-maintenance did not answer in time, so whether "
              + kind.trim()
              + " was started on "
              + named
              + " is unknown: it may have been opened. `qits maintenance automations --request "
              + named
              + "` shows it; a second press answers 409 if it was.");
    }
    throw new DomainException(
        503,
        "qits-maintenance could not be asked to run "
            + kind
            + " again"
            + (run.detail() == null ? "." : ": " + run.detail()));
  }

  /**
   * After a re-run was accepted: re-read the automations and, where the automations had rejected the
   * request and the re-read shows the failure answered, reopen it at this fold (qits-1199) — the
   * sweep's arm, made at once. Best effort: the run was accepted and nothing here may fail the call.
   */
  private void reopenAfterRerun(String id) {
    try {
      refreshAutomations(id, null);
      if (reopenAutomationRejection(id, "a failed automation was asked to run again")) {
        // The evaluation confirms a FRESH note itself before it could announce QA (qits-1249).
        evaluate(id);
      } else {
        // A re-run pressed on a fold whose note is FRESH and whose QA is not announced yet: the
        // refresh above leaves a FRESH note alone, so without this the ledger would go on saying
        // fresh while the re-run runs, and the next sweep would announce QA under it (qits-1249).
        // Self-guarding — a rejected request, an announced fold or a note that is not FRESH asks
        // nothing.
        confirmAutomationsBeforeQa(id, null);
      }
    } catch (RuntimeException e) {
      LOG.warnf(e, "Release request %s: could not reconsider it after a re-run; the sweep will", id);
    }
  }

  /**
   * <b>One request's whole decision trail, newest first</b> — every fold it has ever had, not just
   * the one it is on.
   *
   * <p>It is a separate read from {@link #get} rather than a list on the request DTO for two
   * reasons, and only the second is about cost. The first is that they answer different questions:
   * the request's five approval fields are the <em>position</em> at the current fold, which is what
   * a gate and a badge need, and this is the <em>argument</em> — what was refused, what was changed
   * in answer to it, and what was accepted in the end. The second is that a release-request list is
   * the busiest read this service has and nothing on it wants a per-row history.
   *
   * <p>Rows about superseded folds are in the answer deliberately: they are most of what makes it
   * worth reading, and the {@code mergedSha} on each entry is what says which fold was judged. A
   * request nobody has decided on answers an empty list, and so does one whose repository was never
   * gated — an empty trail is not an error and never a 404. The request itself not existing is.
   */
  public List<ReleaseRequestApprovalDto> approvals(String id) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              if (requests.findByIdOptional(id).isEmpty()) {
                throw new NotFoundException("Release request not found: " + id);
              }
              return approvals.listByRequest(id).stream()
                  .map(
                      row ->
                          new ReleaseRequestApprovalDto(
                              row.id,
                              row.mergedSha,
                              row.decision.name(),
                              row.actor,
                              row.note,
                              row.decidedAt,
                              approvalRoles.renderAll(approvalRoles.rolesOf(row))))
                  .toList();
            });
  }

  /**
   * <b>What {@code viewer} may decide on this request's current fold</b> (epic qits-1038) — the
   * per-viewer read a page asks before it draws Approve and Decline. The requirements are the ones
   * the request's own read shows ({@link #get}), matched exactly as the doors match them: a
   * requirement is eligible where it admits a role the viewer holds and does not exclude the viewer
   * as an author. An open one makes Approve meaningful; any one makes Decline.
   *
   * @param viewer the roles this service proved the caller holds; null or empty-handed for a caller
   *     it proved nothing about
   * @param principal the caller's principal, named where the viewer holds no role
   */
  public ApprovalEligibilityDto eligibility(String id, Approver viewer, String principal) {
    Page page =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    loadOne(
                        requests
                            .findByIdOptional(id)
                            .orElseThrow(
                                () -> new NotFoundException("Release request not found: " + id))));
    ReleaseRequest row = page.rows().get(0);
    Map<String, ReleaseGates.GateSet> gateSets =
        gates.forDisplay(page.mainBranchByRepo(), page.storedGateSets());
    List<ApprovalRequirement> requirements =
        (contentRecorder.displayReadsSynchronously()
                ? withRequestContext(() -> approvalRequirements(page, gateSets))
                : approvalRequirements(page, gateSets))
            .getOrDefault(row.id, List.of());
    String name =
        viewer != null && viewer.name() != null && !viewer.name().isBlank()
            ? viewer.name()
            : principal;
    List<ApprovalRole> held =
        viewer == null ? List.of() : viewer.heldRelativeTo(row.projectId);
    Set<String> names = new LinkedHashSet<>();
    if (name != null) {
      names.add(name);
    }
    if (viewer != null) {
      names.addAll(viewer.names());
    }
    Set<String> authors =
        Set.copyOf(ApprovalNotices.authorsOf(page.named().getOrDefault(row.id, List.of())));
    // Another project's delivery desk decides nothing here (qits-1596), whatever it holds.
    boolean foreignDesk =
        viewer != null && viewer.isDesk() && !row.projectId.equals(viewer.deskProject());
    List<String> eligible =
        held.isEmpty() || foreignDesk
            ? List.of()
            : requirements.stream()
                .filter(requirement -> ApprovalStanding.qualifies(requirement, held, names, authors))
                .map(ApprovalRequirement::id)
                .toList();
    return new ApprovalEligibilityDto(name, approvalRoles.renderAll(held), eligible);
  }

  /**
   * One request, as the API answers it.
   *
   * <p>Read in two halves (qits-1203), as the lists are: every row it needs inside one short
   * transaction ({@link #loadOne}), then the rendering after that transaction has closed ({@link
   * #render}) — which asks the git host and the mirror nothing since qits-1201, and asks
   * qits-deployments for this one request's deployment — so no database connection is held across a
   * call to another service.
   */
  public ReleaseRequestDto get(String id) {
    Page page =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    loadOne(
                        requests
                            .findByIdOptional(id)
                            .orElseThrow(
                                () -> new NotFoundException("Release request not found: " + id))));
    return render(page).get(0);
  }

  /**
   * One request of {@code projectId}, by its uuid or its qualified id ({@code <repo>-rr-<n>}, any
   * case) — the same answer as {@link #get}, for a caller that knows the project and the request but
   * not which repository it belongs to. A reference naming nothing, and one naming a request of
   * another project, are both a 404: a request is not readable through a project that does not own
   * it.
   */
  public ReleaseRequestDto getInProject(String projectId, String reference) {
    Page page =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    loadOne(
                        requests
                            .findByReference(null, reference)
                            .filter(row -> projectId != null && projectId.equals(row.projectId))
                            .orElseThrow(
                                () ->
                                    new NotFoundException(
                                        "Release request not found in project "
                                            + projectId
                                            + ": "
                                            + reference))));
    return render(page).get(0);
  }

  /**
   * Run one <b>phase</b> of this release again, and answer the request as it stands afterwards.
   *
   * <p><b>A phase is a unit of work with a state and a rerun; there are three of them and this is
   * the rerun.</b> {@code QA} and {@code PUBLISH} are qits-ci runs and go back to qits-ci through
   * {@link PipelinePhaseReruns}; {@code DEPLOY} is a qits-deployments deployment request and goes
   * back through {@link DeploymentRedeploys}, which re-posts the same intake the release itself
   * posted. A step inside one of those runs is not a phase and cannot be asked for here, and
   * neither is any other part a run is split into: each is part of a run, and re-running a run is
   * what this door does.
   *
   * <p><b>Nothing about the request changes here.</b> No request row is written, no state moves, no
   * gate is re-decided and no request event is published by this service — the one write is the
   * branch ledger's: an accepted DEPLOY rerun of a RELEASED request puts the branches a failed
   * deployment failed back to RELEASED (qits-1796), a PUBLISH rerun the same once qits-ci reports
   * the new run queued. The new run reports on the bus exactly as the first one did, the mirror
   * records it, and the gates are settled by whatever already settled them. That is the property
   * to preserve: a rerun re-asks a question, and if this method ever starts deciding something it
   * has stopped being one. The request is read back and answered whole
   * so the caller replaces its row rather than guessing what moved.
   *
   * <p><b>The refusals are the far side's wherever the far side has one.</b> qits-ci answers 409
   * with a sentence saying why a phase cannot be asked again — that its newest run succeeded and the
   * verdict was spent, that it has never run, that it is running right now — and that message is
   * propagated unchanged, because it carries the fact the person pressing the button has not got.
   * Only two refusals are decided here, and both are about facts only this service holds: a request
   * that has not released has no version, so there is nothing to deploy; and a repository whose gate
   * set is known and carries no {@code DEPLOYMENT} declares no deployment at all, so the phase does
   * not exist for it. An <b>unknown</b> gate set refuses neither — not being able to read a
   * configuration is not evidence that a repository deploys nothing.
   *
   * @param phase the reader's word: {@code QA}, {@code PUBLISH} or {@code DEPLOY}. Anything else is a
   *     400 — a typo must never quietly re-run a different phase from the one that was asked for.
   */
  public ReleaseRequestDto rerunPhase(String repoId, String requestId, String phase) {
    ReleaseRequest row = requireRequestOf(repoId, requestId);
    requireNotQueued(row);
    String word = phase == null ? "" : phase.trim().toUpperCase(java.util.Locale.ROOT);
    switch (word) {
      case ReleasePipelineAssembler.PHASE_QA ->
          rerunCiPhase(row, PipelinePhaseReruns.CI_PHASE_QA);
      case ReleasePipelineAssembler.PHASE_PUBLISH ->
          rerunCiPhase(row, PipelinePhaseReruns.CI_PHASE_PUBLISH);
      case ReleasePipelineAssembler.PHASE_DEPLOY -> rerunDeployPhase(row);
      default ->
          throw new BadRequestException(
              "Unknown pipeline phase '"
                  + phase
                  + "': expected QA, PUBLISH or DEPLOY — the three phases of a release.");
    }
    return get(requestId);
  }

  /** One of the two run phases, asked of qits-ci with its own word. */
  private void rerunCiPhase(ReleaseRequest row, String ciPhase) {
    if (phaseReruns.isUnsatisfied()) {
      throw new DomainException(
          503, "No qits-ci context is configured, so no run of this release can be asked again.");
    }
    phaseReruns.get().rerun(row.repoId, row.id, ciPhase);
  }

  /**
   * The deployment phase, re-posted onto qits-deployments' release intake — which is the door a
   * redeploy has always gone through and the only one there has ever been; see {@link
   * DeploymentRedeploys}.
   */
  private void rerunDeployPhase(ReleaseRequest row) {
    ReleasedTagPendingMerge released = pendingTags.findByRequest(row.id).orElse(null);
    if (released == null || released.tagName == null || released.tagName.isBlank()) {
      throw new DomainException(
          409,
          "Release request "
              + row.qualifiedId
              + " has not released, so there is no version to deploy: the deployment phase begins at"
              + " the tag.");
    }
    if (row.state != ReleaseRequest.State.RELEASED) {
      // qits-2271: a request past RELEASED has nothing left to deploy — FINALIZED already shipped,
      // and a WITHDRAWN one (a declined deploy) must not, or a rerun would re-announce the declined
      // version and open a fresh held deployment request for it.
      throw new DomainException(
          409,
          "Release request "
              + row.qualifiedId
              + " is "
              + row.state
              + ", so its deployment phase cannot be run again: only a RELEASED request is still"
              + " waiting on its deployment.");
    }
    ReleaseGates.GateSet set = gates.resolve(row.repoId);
    if (set.known() && !set.requires(ReleaseGates.Kind.DEPLOYMENT)) {
      throw new DomainException(
          409,
          "This repository declares no deployment (.config/qits/deployments.yml at main), so its"
              + " release pipeline has no deployment phase to run again.");
    }
    if (redeploys.isUnsatisfied()) {
      throw new DomainException(
          503,
          "No qits-deployments context is configured, so this version cannot be asked for again.");
    }
    redeploys
        .get()
        .deployAgain(
            new DeploymentRedeploys.Redeploy(
                row.repoId,
                row.projectId,
                row.repoName,
                null,
                released.tagName,
                row.qualifiedId,
                // Held again when the release was (qits-2268): a rerun must not deploy unasked.
                row.deployHold ? Boolean.TRUE : null));
    // Accepted: a failed deployment's branches are RELEASED again, so the redeploy's outcome is
    // news to a --until live wait (qits-1796). The ledger is a record beside the rerun.
    if (row.state == ReleaseRequest.State.RELEASED) {
      finalization.onDeploymentRerun(row.id);
    }
  }

  /**
   * One repository's requests, newest first — <b>the open ones plus the last {@value
   * #RECENT_RELEASED} releases</b> when nobody names a state, and exactly what {@link #statesFor}
   * makes of the word when somebody does.
   *
   * <p>Ordered by {@code createdAt} because this list is the repository's own record, read as "what
   * has been asked for here" — the project-wide list is the worklist and orders by what moved last.
   * The two reads are merged in memory rather than in SQL, which is what lets the tail be a page:
   * the open set is bounded by the flow and the tail by {@value #RECENT_RELEASED}.
   */
  public List<ReleaseRequestDto> listByRepo(String repoId, String state) {
    Selection selection = statesFor(state);
    Page page =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<ReleaseRequest> rows =
                      new ArrayList<>(requests.listByRepo(repoId, selection.states()));
                  if (selection.recentReleased()) {
                    rows.addAll(requests.listRecentFinalized(repoId, RECENT_RELEASED));
                  }
                  rows.sort(Comparator.comparing((ReleaseRequest row) -> row.createdAt).reversed());
                  return loadPage(rows, Map.of());
                });
    return render(page);
  }

  /**
   * A whole project's requests, across every repository it owns, most recently moved first — the
   * one read that answers "what is waiting on me here" without walking the repositories.
   *
   * <p><b>Open by default, plus what has just landed.</b> With no {@code state} the answer is {@link
   * ReleaseRequestRepository#OPEN} — the requests that can still move — followed by the project's
   * last {@value #RECENT_RELEASED} releases, so that a release leaving the worklist does not also
   * leave the page. {@code all} answers every state, and a state's own name narrows to it. A word
   * naming none is a {@link BadRequestException} rather than an empty list, so a typo in the filter
   * never reads as "nothing is pending" — the same posture the epic board's status filter takes.
   *
   * <p>Each row is named with the repository's <b>current</b> alias rather than the one recorded
   * when the request was made: a rename moves the name and leaves the row's snapshot behind, and a
   * list that spans repositories is exactly where a stale name would mislead. The map is one query
   * for the project, so naming the rows costs nothing per row. A repository with no alias keeps its
   * snapshot, and then null — the caller shows the id.
   */
  public List<ReleaseRequestDto> listByProject(String projectId, String state) {
    Selection selection = statesFor(state);
    Page page =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<ReleaseRequest> rows =
                      new ArrayList<>(requests.listByProject(projectId, selection.states()));
                  if (selection.recentReleased()) {
                    rows.addAll(requests.listRecentFinalizedByProject(projectId, RECENT_RELEASED));
                  }
                  rows.sort(Comparator.comparing((ReleaseRequest row) -> row.updatedAt).reversed());
                  return loadPage(rows, names.namesByRepository(projectId));
                });
    return render(page);
  }

  /**
   * What this request's fold brought in — the fold minus every earlier release that does not
   * contain it, which is exactly what the participants contributed over what was already shipped.
   * See {@link CommitService#listMergeRange} for why the base is the earlier releases and neither
   * {@code ^1} nor {@code main}, and why those are the recorded releases rather than the tags:
   * {@code TagCollector} deletes old tags, so a tag is only the fallback.
   *
   * <p>Scoped by repository as well as by id, so a request read through the wrong repository's route
   * is a 404 rather than somebody else's answer. (The bare {@link #get} is deliberately left as it
   * is: it is the machine peers' read and has always been keyed on the id alone.)
   *
   * <p><b>Three empties, three sentences, and no error among them.</b> A request that has not been
   * folded yet has nothing to list; a fold the repository no longer holds — a withdrawn request's
   * backing branch is deleted, and history predating the mirror was never there — is a fact about
   * the repository and not a failure of this read; and a fold that added nothing over its target is
   * a real, if unusual, release. Every one of them answers 200 with the reason on {@code detail}.
   */
  public ReleaseRequestCommitsDto mergedCommits(String repoId, String requestId) {
    ReleaseRequest row = requireRequestOf(repoId, requestId);
    if (row.mergedSha == null) {
      return new ReleaseRequestCommitsDto(null, List.of(), "Nothing has been folded yet");
    }
    CommitService.MergeRange range = commits.listMergeRange(repoId, row.mergedSha);
    if (!range.present()) {
      return new ReleaseRequestCommitsDto(
          row.mergedSha, List.of(), "The fold is no longer in the repository's history");
    }
    if (range.commits().isEmpty()) {
      return new ReleaseRequestCommitsDto(
          row.mergedSha,
          List.of(),
          "The fold brought nothing in: every source was already contained in what it was folded"
              + " onto");
    }
    return lanes(row, range.commits());
  }

  /**
   * What the dependency bumps this request's fold carries moved (qits-2995, epic qits-2913): the
   * fold's {@link #mergedCommits commits} whose subject reads {@code bump(…): N dependencies}, as
   * qits-maintenance recorded each, one entry per pin — see {@link ReleaseDependencyChanges}. Scoped
   * by repository as {@link #mergedCommits} is. An empty list is never an error, and neither is
   * qits-maintenance not answering: {@code detail} says why.
   */
  public ReleaseRequestDependencyChangesDto dependencyChanges(String repoId, String requestId) {
    ReleaseRequest row = requireRequestOf(repoId, requestId);
    return dependencyChanges.of(row.projectId, mergedCommits(repoId, requestId));
  }

  /**
   * The answer with what a reader needs to draw the fold as lanes: each source's tip, the fold's
   * own merge commits marked, and the newest fold's parents named.
   *
   * <p><b>What a fold looks like.</b> qits-githost folds by an octopus onto the backing branch's
   * previous tip; a source another head contains is dropped. In practice a re-folded request's
   * backing branch is a <b>chain</b>: each fold is a merge whose first parent is the previous fold
   * and whose other parents are the sources that moved. So a reader names a lane by the source whose
   * tip reaches it first (in source order), and collapses the commits marked {@code fold}.
   *
   * <p>Everything is read off the mirror at read time: a source pushed again after the newest fold
   * already has its new tip here, which the fold has not merged yet.
   */
  private ReleaseRequestCommitsDto lanes(ReleaseRequest row, List<CommitDto> folded) {
    List<String> refs =
        QuarkusTransaction.requiringNew()
            .call(() -> refsOf(sources.listByRequest(row.id), implicitFor(row.repoId)));
    Map<String, String> tips = commits.resolveRefs(row.repoId, refs);
    Set<String> tipShas = new HashSet<>(tips.values());
    Map<String, CommitDto> byHash = new HashMap<>();
    folded.forEach(c -> byHash.put(c.hash(), c));

    // The fold chain: from mergedSha along first parents, while the commit is a merge that is no
    // source's tip. The commits it names are the backing branch's own folds.
    Set<String> chain = new HashSet<>();
    CommitDto at = byHash.get(row.mergedSha);
    while (at != null && at.parents().size() > 1 && !tipShas.contains(at.hash())) {
      chain.add(at.hash());
      at = byHash.get(at.parents().get(0));
    }
    List<CommitDto> marked =
        folded.stream().map(c -> chain.contains(c.hash()) ? c.withFold(true) : c).toList();

    List<FoldSourceDto> sourceTips =
        refs.stream()
            .map(
                ref ->
                    new FoldSourceDto(
                        sourceNameOf(ref),
                        ref.startsWith("refs/tags/")
                            ? ReleaseRequestSource.Kind.RELEASED_TAG.name()
                            : ReleaseRequestSource.Kind.BRANCH.name(),
                        ref,
                        tips.get(ref)))
            .toList();

    List<FoldParentDto> parents = new ArrayList<>();
    CommitDto fold = byHash.get(row.mergedSha);
    if (fold != null && fold.parents().size() > 1) {
      for (int i = 0; i < fold.parents().size(); i++) {
        String parent = fold.parents().get(i);
        String ref =
            refs.stream().filter(r -> parent.equals(tips.get(r))).findFirst().orElse(null);
        if (ref != null) {
          parents.add(new FoldParentDto(parent, "SOURCE", sourceNameOf(ref), ref));
          continue;
        }
        CommitDto known = byHash.get(parent);
        boolean merge =
            known != null ? known.parents().size() > 1 : commits.isMerge(row.repoId, parent);
        if (i == 0 && merge) {
          parents.add(
              new FoldParentDto(
                  parent, "PREVIOUS_FOLD", null, "refs/heads/" + row.backingBranch()));
        } else {
          parents.add(new FoldParentDto(parent, "UNMATCHED", null, null));
        }
      }
    }
    return new ReleaseRequestCommitsDto(
        row.mergedSha, marked, null, List.copyOf(parents), sourceTips);
  }

  /** A source's name as the request spells it: the ref without its refs/heads/ or refs/tags/. */
  private static String sourceNameOf(String ref) {
    if (ref.startsWith("refs/heads/")) {
      return ref.substring("refs/heads/".length());
    }
    if (ref.startsWith("refs/tags/")) {
      return ref.substring("refs/tags/".length());
    }
    return ref;
  }

  /** A change list longer than this answers its first {@value} entries with {@code truncated}. */
  static final int MAX_CHANGED_FILES = 2000;

  /**
   * A patch longer than this ({@value} characters, ~1 MiB) answers its change type with no text.
   * The viewer already renders an empty diff as "no textual change to show", which is the honest
   * thing to say about a patch no person is going to read either.
   */
  static final int MAX_DIFF_CHARS = 1024 * 1024;

  /**
   * What this request's fold <b>changed</b>: the files between {@link
   * CommitService#resolveDiffBase(String, String) the fold's diff base} and {@code mergedSha}.
   *
   * <p>The same three empties as {@link #mergedCommits}, the same three sentences, and no error
   * among them — nothing folded yet, a fold the repository no longer holds, and a fold that changed
   * nothing. A repository that has never released is diffed against the empty tree and answers its
   * whole tree, which is what its first release adds and also why the cap below exists.
   *
   * <p><b>Capped, and it says so.</b> Over {@link #MAX_CHANGED_FILES} paths the answer is the first
   * {@link #MAX_CHANGED_FILES} with {@code truncated} set and a detail naming the total: a release
   * that rewrites the estate is exactly when this page is most worth having and least able to draw
   * the whole of it.
   *
   * <p><b>A gitlink is labelled with what it points at.</b> A wrapper's release is almost entirely
   * {@code 160000} entries, and a list that names only their paths says nothing about the release at
   * all. See {@link #labelGitlinks} for what the labelling costs and what it deliberately does not
   * do.
   */
  public ReleaseRequestChangesDto foldChanges(String repoId, String requestId) {
    ReleaseRequest row = requireRequestOf(repoId, requestId);
    if (row.mergedSha == null) {
      return new ReleaseRequestChangesDto(
          null, null, null, List.of(), false, "Nothing has been folded yet");
    }
    CommitService.MergeDiffBase diffBase = commits.resolveDiffBase(repoId, row.mergedSha);
    if (!diffBase.present()) {
      return new ReleaseRequestChangesDto(
          row.mergedSha,
          null,
          null,
          List.of(),
          false,
          "The fold is no longer in the repository's history");
    }
    List<CommitFileChangeDto> files =
        labelGitlinks(row, commits.listChanges(repoId, row.mergedSha, diffBase.base()).files());
    if (files.isEmpty()) {
      return new ReleaseRequestChangesDto(
          row.mergedSha,
          diffBase.base(),
          diffBase.baseTag(),
          List.of(),
          false,
          "The fold changed nothing over what the previous release shipped");
    }
    if (files.size() > MAX_CHANGED_FILES) {
      return new ReleaseRequestChangesDto(
          row.mergedSha,
          diffBase.base(),
          diffBase.baseTag(),
          List.copyOf(files.subList(0, MAX_CHANGED_FILES)),
          true,
          "This release touches "
              + files.size()
              + " files; the first "
              + MAX_CHANGED_FILES
              + " are listed");
    }
    return new ReleaseRequestChangesDto(
        row.mergedSha, diffBase.base(), diffBase.baseTag(), files, false, null);
  }

  /**
   * The unified diff of one {@code path} in this request's fold, against the same base {@link
   * #foldChanges} lists. A request with nothing folded yet, and a fold the repository no longer
   * holds, answer the empty patch rather than an error — the same posture as the list, expressed in
   * the shape this read has ({@link CommitFileDiffDto} carries no sentence, and an empty patch is
   * already what the viewer renders as "no textual change to show").
   *
   * <p>A patch over {@link #MAX_DIFF_CHARS} answers its change type with no text, for the same
   * reason.
   */
  public CommitFileDiffDto foldFileDiff(String repoId, String requestId, String path) {
    ReleaseRequest row = requireRequestOf(repoId, requestId);
    if (row.mergedSha == null) {
      return new CommitFileDiffDto(path, "MODIFIED", "");
    }
    CommitService.MergeDiffBase diffBase = commits.resolveDiffBase(repoId, row.mergedSha);
    if (!diffBase.present()) {
      return new CommitFileDiffDto(path, "MODIFIED", "");
    }
    CommitFileDiffDto diff = commits.getFileDiff(repoId, row.mergedSha, diffBase.base(), path);
    if (diff.diff() != null && diff.diff().length() > MAX_DIFF_CHARS) {
      return new CommitFileDiffDto(diff.path(), diff.changeType(), "");
    }
    return diff;
  }

  // ---------------------------------------------------------------------------------------------
  // The submodules a fold moves
  // ---------------------------------------------------------------------------------------------

  /**
   * Every {@code 160000} entry in {@code files}, labelled with the repository it resolves to and the
   * two pins it moves between. Entries that are not gitlinks come back untouched.
   *
   * <p><b>This pass never touches a child repository.</b> Everything it needs is in the wrapper's
   * own fold: the pins came off the raw diff, and the names come from one read of {@code
   * .gitmodules} <em>at the fold</em> — the manifest as the release under review declares it, not as
   * {@code main} declares it today, which is what makes a release that adds or moves a submodule
   * label its own entry correctly. That read happens <b>once</b> for the whole list, and only when
   * the list actually holds a gitlink, so an ordinary component release pays nothing for it. The
   * remaining per-entry cost is one row lookup. A twenty-seven-submodule estate fold therefore
   * labels every row with no clone, no fetch and no {@code cat-file} against any sibling; expanding
   * one row into its commits is {@link #foldSubmoduleChanges}, which is deliberately the expensive
   * read and is asked for one path at a time.
   *
   * <p>A missing manifest is an ordinary answer rather than a failure, the same reading
   * {@link WrapperReconcileService}'s "an empty {@code .gitmodules} is not a manifest" rule already
   * takes: every gitlink is then labelled with its pins and a sentence saying the fold declares
   * none.
   */
  private List<CommitFileChangeDto> labelGitlinks(
      ReleaseRequest row, List<CommitFileChangeDto> files) {
    if (files.stream().noneMatch(CommitFileChangeDto::touchesGitlink)) {
      return files;
    }
    Map<String, WrapperGitmodules.Entry> manifest = manifestAt(row.repoId, row.mergedSha);
    List<CommitFileChangeDto> labelled = new ArrayList<>(files.size());
    for (CommitFileChangeDto file : files) {
      if (!file.touchesGitlink()) {
        labelled.add(file);
        continue;
      }
      WrapperGitmodules.Entry entry = manifest.get(file.path());
      String name = entry == null ? null : submoduleName(entry);
      String repositoryId =
          name == null
              ? null
              : repositoryService
                  .findByProjectAndName(row.projectId, name)
                  .map(repo -> repo.id)
                  .orElse(null);
      String detail;
      if (entry == null) {
        detail = "The fold does not declare this path as a submodule";
      } else if (name == null) {
        detail = "The fold's manifest gives this submodule no name to resolve";
      } else if (repositoryId == null) {
        detail = "This submodule is not a repository of this project";
      } else {
        detail = expandabilityOf(file);
      }
      labelled.add(
          file.withSubmodule(
              new SubmoduleRefDto(repositoryId, name, file.oldSha(), file.newSha(), detail)));
    }
    return List.copyOf(labelled);
  }

  /**
   * The wrapper's {@code .gitmodules} at {@code revision}, keyed by the path each entry declares.
   * Empty when the revision holds no manifest, when it holds an unreadable one, or when the read
   * itself failed — three different facts, none of them worth failing a change list over, and the
   * caller says "the fold declares no submodule at this path" for all three.
   */
  private Map<String, WrapperGitmodules.Entry> manifestAt(String repoId, String revision) {
    String content;
    try {
      content = commits.readBlob(repoId, revision, ".gitmodules");
    } catch (RuntimeException e) {
      LOG.warnf("Could not read .gitmodules at %s of %s: %s", revision, repoId, e.getMessage());
      return Map.of();
    }
    if (content == null || content.isBlank()) {
      return Map.of();
    }
    Map<String, WrapperGitmodules.Entry> byPath = new LinkedHashMap<>();
    for (WrapperGitmodules.Entry entry : WrapperGitmodules.entries(content)) {
      if (entry.path() != null && !entry.path().isBlank()) {
        // First entry wins: two sections claiming one path is a malformed manifest, and picking the
        // later one would make the answer depend on file order for no stated reason.
        byPath.putIfAbsent(entry.path(), entry);
      }
    }
    return byPath;
  }

  /**
   * The sibling's addressable name: <b>the last segment of the entry's url</b>, with a trailing
   * {@code .git} stripped, falling back to the last segment of its path.
   *
   * <p>{@link WrapperReconcileService#view} reads the path tail, and for every entry in this estate
   * the two agree — the house grammar is {@code path = components/<component>/<name>} beside {@code
   * url = ../<name>.git}. The url is nonetheless the more honest source, because it is what git
   * itself resolves the sibling by: a path is where the checkout is mounted and a person may mount
   * one anywhere, while the url is the repository being named. Where they disagree, the url is
   * right. The path tail stays as the fallback for a malformed section that declares no url at all.
   */
  private String submoduleName(WrapperGitmodules.Entry entry) {
    String url = entry.url();
    if (url != null && !url.isBlank()) {
      String tail = url.substring(url.lastIndexOf('/') + 1).trim();
      if (tail.endsWith(".git")) {
        tail = tail.substring(0, tail.length() - ".git".length());
      }
      if (!tail.isBlank()) {
        return tail;
      }
    }
    String path = entry.path();
    if (path == null || path.isBlank()) {
      return null;
    }
    String tail = path.substring(path.lastIndexOf('/') + 1).trim();
    return tail.isBlank() ? null : tail;
  }

  /**
   * Null when this gitlink can be expanded into the sibling's own history, or the sentence saying
   * why not.
   *
   * <p>Only a <em>moved</em> gitlink has a range to show. An addition and a removal each name one
   * pin and no interval — "every commit up to here" and "every commit up to there" are not what
   * either release did — and a blob-to-gitlink swap is not a submodule change at all, it is a path
   * changing kind.
   */
  private String expandabilityOf(CommitFileChangeDto file) {
    boolean bothSides = "160000".equals(file.oldMode()) && "160000".equals(file.newMode());
    if (bothSides) {
      return null;
    }
    if ("160000".equals(file.newMode())) {
      return "Added by this release";
    }
    if ("160000".equals(file.oldMode())) {
      return "Removed by this release";
    }
    return "This path changes between a file and a submodule in this release";
  }

  /**
   * One gitlink of this request's fold, expanded into the sibling repository's own commits and
   * changed files.
   *
   * <p><b>The caller addresses a path and never a repository id, and that is the authorisation.</b>
   * The path is resolved by re-running the fold's own raw diff restricted to it: unless the fold
   * under review changes exactly that path, and changes it from a {@code 160000} to a {@code
   * 160000}, the read stops with a sentence. So the set of repositories reachable through this route
   * is exactly the set of submodules the request being reviewed actually moves — a caller who may
   * read the request may read what the request does, and nothing else. There is no second way for
   * {@code path} to select a repository and there must never be one; a parameter naming a repository
   * directly would make this route a general cross-repository read wearing a release request's
   * clothes.
   *
   * <p><b>Every step's failure is an answer.</b> Nothing folded yet, a fold the repository no longer
   * holds, a path the fold does not move, a path the manifest does not declare, a name no repository
   * of this project answers to, a pin the sibling's history does not contain, a sibling whose mirror
   * could not be read — each is a {@code detail} on a 200. The rule is not politeness: a wrapper
   * fold is twenty-seven of these reads and one unreachable sibling must not be able to fail the
   * other twenty-six.
   */
  public SubmoduleChangesDto foldSubmoduleChanges(String repoId, String requestId, String path) {
    SubmoduleTarget target = resolveSubmodule(repoId, requestId, path);
    if (!target.expandable()) {
      return target.asAnswer(List.of(), List.of(), false);
    }

    String detail = null;
    if (!commits.isAncestor(target.repositoryId(), target.oldSha(), target.newSha())) {
      detail =
          "The new pin is not a descendant of the old one; these are the commits it adds, not the"
              + " whole difference";
    }
    List<CommitDto> range =
        commits.listCommitRange(target.repositoryId(), target.oldSha(), target.newSha());
    if (range.isEmpty() && detail != null) {
      // Not a descendant AND nothing added: the pin went backwards, which is the specific thing
      // worth saying rather than the general one above.
      detail = "This release moves the pin back to " + shortSha(target.newSha());
    }

    List<CommitFileChangeDto> files =
        commits.listChanges(target.repositoryId(), target.newSha(), target.oldSha()).files();
    if (files.size() > MAX_CHANGED_FILES) {
      String capped =
          "This submodule release touches "
              + files.size()
              + " files; the first "
              + MAX_CHANGED_FILES
              + " are listed";
      return target.asAnswer(
          range,
          List.copyOf(files.subList(0, MAX_CHANGED_FILES)),
          true,
          detail == null ? capped : detail + ". " + capped);
    }
    return target.asAnswer(range, files, false, detail);
  }

  /**
   * The unified diff of one file <b>inside</b> a submodule this request's fold moves, against the
   * old pin.
   *
   * <p>Same resolution chain and same authorisation as {@link #foldSubmoduleChanges} — {@code path}
   * selects the submodule and {@code file} selects a path within it, so the two parameters cannot be
   * combined to reach a repository the fold does not pin. A chain that stops answers the empty patch
   * rather than an error, the posture {@link #foldFileDiff} already takes: {@link CommitFileDiffDto}
   * carries no sentence, and the viewer already renders an empty diff as "no textual change to
   * show". A patch over {@link #MAX_DIFF_CHARS} answers its change type with no text, as everywhere
   * else here.
   */
  public CommitFileDiffDto foldSubmoduleFileDiff(
      String repoId, String requestId, String path, String file) {
    SubmoduleTarget target = resolveSubmodule(repoId, requestId, path);
    if (!target.expandable()) {
      return new CommitFileDiffDto(file, "MODIFIED", "");
    }
    CommitFileDiffDto diff =
        commits.getFileDiff(target.repositoryId(), target.newSha(), target.oldSha(), file);
    if (diff.diff() != null && diff.diff().length() > MAX_DIFF_CHARS) {
      return new CommitFileDiffDto(diff.path(), diff.changeType(), "");
    }
    return diff;
  }

  /**
   * What the two submodule reads agree on before either of them asks the sibling anything: which
   * repository, which two pins, and — when the chain stopped — the sentence saying why.
   *
   * <p>{@code expandable} is exactly "detail is null": every step that sets a detail is a step that
   * stops. The two callers share this so the authorisation argument in {@link
   * #foldSubmoduleChanges} is made in one place and cannot hold for the list read while a second
   * spelling quietly loosens it for the diff read.
   */
  private record SubmoduleTarget(
      String path,
      String repositoryId,
      String name,
      String oldSha,
      String newSha,
      String detail) {

    boolean expandable() {
      return detail == null;
    }

    SubmoduleChangesDto asAnswer(
        List<CommitDto> range, List<CommitFileChangeDto> files, boolean truncated) {
      return asAnswer(range, files, truncated, detail);
    }

    SubmoduleChangesDto asAnswer(
        List<CommitDto> range,
        List<CommitFileChangeDto> files,
        boolean truncated,
        String withDetail) {
      return new SubmoduleChangesDto(
          path, repositoryId, name, oldSha, newSha, range, files, truncated, withDetail);
    }

    static SubmoduleTarget stopped(String path, String detail) {
      return new SubmoduleTarget(path, null, null, null, null, detail);
    }
  }

  /**
   * The resolution chain behind both submodule reads, in order, each step's failure a sentence. See
   * {@link #foldSubmoduleChanges} for why step three is also the authorisation check.
   */
  private SubmoduleTarget resolveSubmodule(String repoId, String requestId, String path) {
    // The one refusal that is a 400 rather than a sentence: a caller that named no path has not
    // addressed anything, so there is no submodule for a detail to be about. Both routes spell
    // @NotBlank, so this is the domain saying the same thing to a caller that did not come through
    // one — and a dash-leading value is refused here rather than reaching git as a flag.
    if (path == null || path.isBlank() || path.startsWith("-")) {
      throw new BadRequestException("Invalid submodule path: " + path);
    }
    ReleaseRequest row = requireRequestOf(repoId, requestId);
    if (row.mergedSha == null) {
      return SubmoduleTarget.stopped(path, "Nothing has been folded yet");
    }
    CommitService.MergeDiffBase diffBase = commits.resolveDiffBase(repoId, row.mergedSha);
    if (!diffBase.present()) {
      return SubmoduleTarget.stopped(path, "The fold is no longer in the repository's history");
    }

    // The fold's own diff, narrowed to this one path. A pathspec can match more than the string it
    // is (a directory matches its whole subtree), so the entry is matched back by equality: what
    // authorises this read is the fold changing THIS path, not the fold changing something under a
    // prefix of it.
    CommitFileChangeDto entry =
        commits.listChanges(repoId, row.mergedSha, diffBase.base(), path).files().stream()
            .filter(candidate -> path.equals(candidate.path()))
            .findFirst()
            .orElse(null);
    if (entry == null) {
      return SubmoduleTarget.stopped(path, "This release does not change this path");
    }
    if (!entry.touchesGitlink()) {
      return SubmoduleTarget.stopped(path, "This path is not a submodule in this release");
    }
    String expandability = expandabilityOf(entry);
    if (expandability != null) {
      // An added or removed gitlink still carries the pin it has, so the caller can show it.
      return new SubmoduleTarget(path, null, null, entry.oldSha(), entry.newSha(), expandability);
    }

    WrapperGitmodules.Entry declared = manifestAt(repoId, row.mergedSha).get(path);
    if (declared == null) {
      return SubmoduleTarget.stopped(path, "The fold does not declare this path as a submodule");
    }
    String name = submoduleName(declared);
    if (name == null) {
      return SubmoduleTarget.stopped(
          path, "The fold's manifest gives this submodule no name to resolve");
    }
    String childId =
        repositoryService
            .findByProjectAndName(row.projectId, name)
            .map(repo -> repo.id)
            .orElse(null);
    if (childId == null) {
      return new SubmoduleTarget(
          path, null, name, entry.oldSha(), entry.newSha(),
          "This submodule is not a repository of this project");
    }

    // The first and only reach into the sibling. A mirror clone or refresh that fails is this one
    // submodule's problem and nobody else's, so it is caught here rather than propagated — the row
    // reads "could not read" and the other twenty-six rows of a wrapper fold are unaffected.
    try {
      if (!commits.hasCommit(childId, entry.oldSha())) {
        return new SubmoduleTarget(
            path, childId, name, entry.oldSha(), entry.newSha(),
            shortSha(entry.oldSha()) + " is not in " + name + "'s history");
      }
      if (!commits.hasCommit(childId, entry.newSha())) {
        return new SubmoduleTarget(
            path, childId, name, entry.oldSha(), entry.newSha(),
            shortSha(entry.newSha()) + " is not in " + name + "'s history");
      }
    } catch (RuntimeException e) {
      LOG.warnf("Could not read the submodule %s (%s): %s", name, childId, e.getMessage());
      return new SubmoduleTarget(
          path, childId, name, entry.oldSha(), entry.newSha(), "Could not read " + name);
    }
    return new SubmoduleTarget(path, childId, name, entry.oldSha(), entry.newSha(), null);
  }

  /**
   * The request, scoped by repository as well as by id, so a request read through the wrong
   * repository's route is a 404 rather than somebody else's answer.
   */
  private ReleaseRequest requireRequestOf(String repoId, String requestId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                requests
                    .findByIdOptional(requestId)
                    .filter(candidate -> candidate.repoId.equals(repoId))
                    .orElseThrow(
                        () -> new NotFoundException("Release request not found: " + requestId)));
  }

  // ---------------------------------------------------------------------------------------------
  // The triggers
  // ---------------------------------------------------------------------------------------------

  /**
   * A branch moved: every open request of the repository that names it re-folds, whatever state it
   * was in — a PENDING request re-gates the new fold, a READY-but-unexecuted one must not land the
   * old one, a REJECTED one comes back to life because the fix it asked for is exactly what a new
   * push is, a FAILED one retries against reality, and a CONFLICTED one is cleared by a push that
   * makes the fold succeed. Called from the {@code SCMPublishCommit} consumption; a branch no open
   * request names is a no-op.
   *
   * <p><b>It is not the only path that folds a push any more</b> (qits-3606). For an automation's
   * own branch it was, and when the event was lost (qits-deployments-service-rr-308, 2026-12-09, a
   * lost {@code SCMPublishCommit}) the request waited on its automations while qits-maintenance
   * waited on the re-fold. The sweep's head check and a join naming the branch again now ask the git
   * host whether the fold contains the branch's head ({@link #refoldUnfoldedAutomationHeads}); this
   * remains the prompt path, and the only one for a person's branch.
   *
   * <p><b>Per request, never per branch.</b> A push to {@code main} participates in every open
   * request of the repository and each gets its own fold onto its own backing branch.
   *
   * <p><b>An automation's own branch moving under a fold in flight is deferred</b> (qits-1570): the
   * request keeps the fold its QA is building, or its approval names, and a re-fold is owed instead
   * ({@link #deferAutomationRefold}). Any other branch — a ticket's, an epic's, {@code main} —
   * re-folds at once whatever the request is doing, and that fold pays what was owed, since it reads
   * the automation branch's head too.
   *
   * <p><b>A push that rewrote a person's branch takes the automation branches carrying its old tip
   * with it</b> (qits-1971). An automation commit is parented on the fold it was made on, so its
   * branch contains every source tip of that fold; after a force-push or a rewind the old tip is no
   * longer in the source, and folding the automation branch would bring the dropped commits back as
   * the automation's own change. When {@code oldSha} is known, is not all zeros and the git host
   * answers that {@code sha} does not contain it, every automation source whose head contains
   * {@code oldSha} is dropped before the refold ({@link #dropAutomationSources}); qits-maintenance
   * then regenerates from the clean fold. A failed read is logged and read as not rewritten — the
   * behaviour before qits-1971, never worse.
   *
   * @param oldSha the branch's head before the push ({@code SCMPublishCommit.oldSha}); null or blank
   *     when unknown, which never drops anything
   */
  public void onBranchMoved(String repoId, String branch, String oldSha, String sha) {
    List<String> affected =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests.findUnreleasedByBranches(repoId, List.of(branch)).stream()
                        .map(row -> row.id)
                        .toList());
    // THE LEDGER'S PUSHED ROW (qits-1719), in a transaction of its own and never able to stop the
    // re-folds below: a branch no request carries yet holds its repository at PUSHED, so a branch
    // that is live elsewhere does not read LIVE everywhere.
    try {
      QuarkusTransaction.requiringNew()
          .run(() -> deliveries.pushed(repoId, branch, !affected.isEmpty()));
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not record that %s of %s was pushed", branch, repoId);
    }
    boolean rewritten = !affected.isEmpty() && rewrote(repoId, branch, oldSha, sha);
    for (String id : affected) {
      String why = "a push moved " + branch + " to " + shortSha(sha);
      if (isAutomationBranch(branch) && deferAutomationRefold(id, why)) {
        continue;
      }
      if (rewritten) {
        List<String> dropped = dropAutomationSourcesCarrying(repoId, id, branch, oldSha);
        if (!dropped.isEmpty()) {
          why = "a push rewrote " + branch + " to " + shortSha(sha) + "; dropped " + dropped;
        }
      }
      remerge(id, why);
    }
  }

  /** {@link #onBranchMoved(String, String, String, String)} with the old head unknown. */
  public void onBranchMoved(String repoId, String branch, String sha) {
    onBranchMoved(repoId, branch, null, sha);
  }

  /**
   * Whether the push of {@code branch} from {@code oldSha} to {@code sha} rewrote it (qits-1971):
   * true only when the git host answers that {@code sha} does not contain {@code oldSha}. An
   * automation's own branch, an unknown or all-zero old head (a new branch), a push that did not
   * move, no git host and a failed read all answer false.
   */
  private boolean rewrote(String repoId, String branch, String oldSha, String sha) {
    if (isAutomationBranch(branch)
        || oldSha == null
        || oldSha.isBlank()
        || oldSha.chars().allMatch(c -> c == '0')
        || oldSha.equals(sha)
        || !gitHosts.isResolvable()) {
      return false;
    }
    ReleaseGitHost.Answer<Boolean> answer;
    try {
      answer = gitHosts.get().contains(repoId, oldSha, sha);
    } catch (RuntimeException e) {
      answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
    }
    if (!answer.ok() || answer.value() == null) {
      LOG.warnf(
          "Whether the push of %s of %s to %s contains its old head %s could not be read; read as"
              + " a fast-forward: %s",
          branch, repoId, shortSha(sha), shortSha(oldSha), answer.detail());
      return false;
    }
    return !answer.value();
  }

  /**
   * The rewrite case of qits-1764's drop (qits-1971): the automation sources of request {@code id}
   * whose heads contain {@code oldSha}, the tip a push just rewrote {@code branch} away from, are
   * deleted, and their names answered. The git host is asked outside any transaction; an automation
   * head that does not contain the old tip, or whose containment cannot be read, stays.
   */
  private List<String> dropAutomationSourcesCarrying(
      String repoId, String id, String branch, String oldSha) {
    List<String> automations =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    sources.listByRequest(id).stream()
                        .filter(
                            source ->
                                source.kind == ReleaseRequestSource.Kind.BRANCH
                                    && isAutomationBranch(source.name))
                        .map(source -> source.name)
                        .toList());
    Set<String> carrying = new LinkedHashSet<>();
    ReleaseGitHost gitHost = gitHosts.get();
    for (String automation : automations) {
      ReleaseGitHost.Answer<Boolean> answer;
      try {
        answer = gitHost.contains(repoId, oldSha, "refs/heads/" + automation);
      } catch (RuntimeException e) {
        answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
      }
      if (!answer.ok() || answer.value() == null) {
        LOG.warnf(
            "Whether %s of %s carries %s, the old head of the rewritten %s, could not be read; it"
                + " stays: %s",
            automation, repoId, shortSha(oldSha), branch, answer.detail());
      } else if (answer.value()) {
        carrying.add(automation);
      }
    }
    if (carrying.isEmpty()) {
      return List.of();
    }
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                requests
                    .findByIdOptional(id)
                    .filter(row -> ReleaseRequestRepository.UNRELEASED.contains(row.state))
                    .map(
                        row -> {
                          List<String> dropped = dropAutomationSources(row, carrying::contains);
                          if (!dropped.isEmpty()) {
                            row.updatedAt = Instant.now();
                            LOG.infof(
                                "Release request %s: a push rewrote %s away from %s; automation"
                                    + " branches dropped: %s",
                                row.qualifiedId, branch, shortSha(oldSha), dropped);
                          }
                          return dropped;
                        })
                    .orElse(List.of()));
  }

  /**
   * The automations' own branches — qits-maintenance's {@code AutomationService.BRANCH_PREFIX},
   * spelled here as {@link AutomationRefresh} already spells it rather than depended on: a commit
   * there is an automation regenerating something the request releases, never a person's work.
   */
  static boolean isAutomationBranch(String branch) {
    String bare =
        branch.startsWith("refs/heads/") ? branch.substring("refs/heads/".length()) : branch;
    return bare.startsWith(AutomationRefresh.AUTOMATION_BRANCHES);
  }

  /**
   * <b>Owe the re-fold an automation's commit asks for, rather than make it, while the current fold
   * is in flight</b> (qits-1570) — and answer whether it was deferred. Under the row lock {@link
   * #evaluate} takes, so the in-flight question and the stamp are one decision against the gate's own
   * writes.
   *
   * <p>Why the fold is left alone: a re-fold replacing the sha cancels the QA building it, restarts
   * the pre-run and lapses an approval (a decision names a {@code mergedSha}). qits-maintenance
   * commits onto a request's automation branch once per member release, so in a release wave every
   * green fold was re-folded before anybody could approve it — qits-qits-rr-190 went green five
   * times, qits-projects-service-rr-342 had 8 of 12 gate runs cancelled. What the commit carries is
   * not lost: the branch is a source, so the owed re-fold — or any other fold first — reads its head;
   * and where the request goes READY and its owed re-fold is forgiven, the release finds the
   * branch's head outside the tagged fold and hands the branch on to the next request rather than
   * deleting it (qits-3592), because a dependency bump is a one-shot commit nothing regenerates.
   *
   * <p><b>Several moves during one run coalesce</b>: the first one's instant stays and the newest
   * one's sentence replaces the reason, so one re-fold pays them all. A request that is not in flight
   * is not deferred and the caller re-folds as it always did.
   */
  private boolean deferAutomationRefold(String id, String why) {
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () -> {
                ReleaseRequest row =
                    requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
                if (row == null || !foldInFlight(row)) {
                  return false;
                }
                if (awaitingPush(row) || foldUnreachable(row)) {
                  // A FRESH SOURCE IS AWAITED (qits-1751): the fold in flight is replaced the
                  // moment its push lands anyway, and coalescing would overwrite the marker that
                  // lets the sweep knock for it. Re-fold now, as before qits-1570. The same for a
                  // re-fold the git host could not make (qits-1850): the fold in flight already
                  // lacks what that one carried.
                  return false;
                }
                boolean first = row.refoldOwedAt == null;
                if (first) {
                  row.refoldOwedAt = Instant.now();
                }
                row.refoldOwedReason = why;
                LOG.infof(
                    "Release request %s keeps its fold %s while %s: %s; the re-fold is owed%s",
                    row.qualifiedId,
                    shortSha(row.mergedSha),
                    CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null)
                            .isPresent()
                        ? "it is green and waits"
                        : "its QA runs",
                    why,
                    first ? "" : " (coalesced with an earlier move)");
                return true;
              });
    } catch (RuntimeException e) {
      // Could not tell: re-fold, as before qits-1570. A wrong deferral would ship a fold missing a
      // commit until something else re-folded it; a wrong re-fold costs one QA run.
      LOG.warnf(e, "Could not decide whether release request %s may defer its re-fold", id);
      return false;
    }
  }

  /**
   * <b>The fold to announce {@code preRun=DONE} again, or null</b> (qits-3184) — asked by {@link
   * #evaluate} inside its transaction, under the row lock, for a request the CI gate holds with no
   * verdict of its own at its fold. A fold qualifies when QA was announced at it ({@code
   * qa_announced_sha}), longer than {@link #qaReannounceAfter} ago ({@code qa_announced_at}), and
   * qits-ci answers that nothing is queued or running at that commit. The announcement is evidently
   * gone — published and settled by a qits-ci that could not read the repository's files, or never
   * published at all — and a qits-ci that has been deployed since may build it now.
   *
   * <p>The stamp moves to now in the same write, so the next re-announcement is one more interval
   * away however often the sweep passes and however many evaluations race: they serialise on the
   * lock. A probe that could not answer (qits-ci restarting, the ordinary case during its own
   * deploy) re-announces nothing — the run may be queued there — and is asked again on the next
   * pass. A row announced before {@code qa_announced_at} existed is stamped here and counted from
   * now rather than re-announced at once.
   */
  private Folded reannouncement(ReleaseRequest row) {
    if (row.mergedSha == null || !row.mergedSha.equals(row.qaAnnouncedSha)) {
      return null;
    }
    Instant now = Instant.now();
    if (row.qaAnnouncedAt == null) {
      row.qaAnnouncedAt = now;
      return null;
    }
    if (now.isBefore(row.qaAnnouncedAt.plus(qaReannounceAfter))) {
      return null;
    }
    ActiveBuilds probe = activeBuilds.isResolvable() ? activeBuilds.get() : null;
    Optional<Integer> asked =
        probe == null ? Optional.empty() : probe.activeFor(row.repoId, row.mergedSha);
    Integer active = asked == null ? null : asked.orElse(null);
    if (active == null || active > 0) {
      LOG.debugf(
          "Release request %s: QA for %s has no verdict after %s, but qits-ci %s; not announced"
              + " again",
          row.id,
          shortSha(row.mergedSha),
          java.time.Duration.between(row.qaAnnouncedAt, now),
          active == null ? "could not be asked about active runs" : "has " + active + " active");
      return null;
    }
    LOG.infof(
        "Release request %s (%s): QA for %s was announced %s ago and nothing has built it — no"
            + " verdict of its own and no run queued or running in qits-ci; announcing preRun=DONE"
            + " again",
        row.id,
        row.qualifiedId,
        shortSha(row.mergedSha),
        java.time.Duration.between(row.qaAnnouncedAt, now).withNanos(0));
    row.qaAnnouncedAt = now;
    return new Folded(
        row.id,
        row.qualifiedId,
        row.projectId,
        row.repoId,
        row.repoName,
        row.backingBranch(),
        row.mergedSha,
        null,
        now,
        effectivePriorityOf(row.id).name());
  }

  /**
   * Whether this request's current fold is IN FLIGHT (qits-1570) — the state an automation's
   * re-fold would throw away: PENDING, folded, its pre-run done at {@code mergedSha} and QA asked for
   * there ({@code qa_announced_sha}), and either no verdict of its own yet (QA is building it) or a
   * green one (the fold passed QA and waits on what is left — its approval, a second run of its own,
   * an earlier release finalizing). A red verdict is not in flight: the request rejects on it and the
   * owed re-fold re-arms it. Read inside the caller's transaction, by the same helpers {@link
   * #evaluate} decides with ({@link #automationsPassed}, {@link CiVerdicts#newestOwn}), so the two
   * cannot disagree about which fold is being gated.
   */
  private boolean foldInFlight(ReleaseRequest row) {
    if (row.state != ReleaseRequest.State.PENDING
        || row.mergedSha == null
        || !row.mergedSha.equals(row.qaAnnouncedSha)) {
      return false;
    }
    if (automationsApply(row.repoId) && !automationsPassed(row)) {
      // The pre-run reads not done at the fold any more (a restart forgot the note, a re-read found
      // it moving): nothing about this fold is settled enough to keep, so the move re-folds.
      return false;
    }
    return CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null)
        .map(CiVerdicts::success)
        .orElse(true);
  }

  /**
   * <b>Pay an owed re-fold once the fold it was deferred for is no longer in flight</b> (qits-1570)
   * — answering whether a re-fold was made. Called at the tail of {@link #evaluate} for a request
   * that owed one when the evaluation began (so a red verdict, a decline and gate 3's interrupt pay
   * it on the spot) and by {@link #sweep} as the backstop for everything else.
   *
   * <p>A request that went READY, or left the unreleased states, owes nothing: its release ships the
   * fold that was gated, and the automation branch that moved past it is handed on to the next
   * request by the release ({@link #movedPastTheTag}, qits-3592) rather than re-planned. A
   * READY request can only owe an automation's re-fold (qits-1852): one the git host could not make,
   * or one awaiting a fresh source's push, holds a request PENDING in {@link #evaluate}, and a READY
   * request that comes to owe one is moved back to PENDING by {@link #apply}, where this pays it.
   * The marker is not cleared here but by the fold's write half ({@link #apply}), so a fold that
   * could not be made leaves it owed for the next sweep.
   */
  private boolean payOwedRefold(String id) {
    String owed;
    try {
      owed =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    ReleaseRequest row = requests.findByIdOptional(id).orElse(null);
                    if (row == null
                        || row.refoldOwedAt == null
                        || row.state == ReleaseRequest.State.READY
                        || !ReleaseRequestRepository.UNRELEASED.contains(row.state)
                        // A fold the git host could not make (qits-1850) is knocked for again
                        // only once the backoff since the last attempt has passed.
                        || (foldUnreachable(row)
                            && Instant.now()
                                .isBefore(row.refoldOwedAt.plus(unreachableRefoldBackoff)))
                        // A fresh source awaited (qits-1751) is knocked for over a fold in
                        // flight: the fold that pays it is the one that carries the new source.
                        // So is a fold the git host could not make (qits-1850), for its reason.
                        || (!awaitingPush(row) && !foldUnreachable(row) && foldInFlight(row))) {
                      return null;
                    }
                    return row.refoldOwedReason == null
                        ? "an automation branch moved"
                        : row.refoldOwedReason;
                  });
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not read whether release request %s owes a re-fold", id);
      return false;
    }
    if (owed == null) {
      return false;
    }
    LOG.infof("Release request %s pays its owed re-fold: %s", id, owed);
    remerge(id, "an owed re-fold: " + owed);
    return true;
  }

  /**
   * <b>Re-fold a request whose automation branch has a head its fold lacks</b> (qits-3606) — and
   * answer whether it did. A push onto {@code maintenance/automations/<kind>/<request>} re-folds the
   * request only through {@link #onBranchMoved}, off {@code SCMPublishCommit}; when that event is
   * lost nothing else re-folds it. On 2026-12-09 it was, and qits-deployments-service-rr-308 stood
   * three hours on fold 4b75ec2a with its dependency-bump branch at 509a4b1e: this service said
   * "Waiting for automations" (the note's dependency-bump entry COMMITTED), and qits-maintenance held
   * its run for the re-fold that never came. So the git host is asked, per automation branch,
   * whether the fold contains the branch's head as it stands — by <b>ref</b>, as {@link
   * #movedPastTheTag} asks it: {@link ReleaseGitHost#containment} with {@code refs/heads/<branch>}
   * as the commit resolves the head at the git host and answers it beside the verdict, so no head
   * recorded here is needed.
   *
   * <p>Two callers. <b>The sweep</b> ({@code joined} null) asks only for an active PENDING request
   * with a fold, no owed re-fold and no fold in flight, that <b>holds on its automations</b> — they
   * apply and have not passed at the fold, which is the one state in which the far side waits on
   * this side's re-fold — and only once the fold is {@link #headCheckInterval} old and was not asked
   * about within it. The fold's age is {@code armedAt}, not {@code updatedAt}: {@code armedAt} is
   * stamped by every move onto a new {@code mergedSha} ({@link #rearm}) and otherwise only by a
   * reopen at the same fold, so it is never older than the fold, while {@code updatedAt} moves with
   * every new detail sentence and would keep a waiting request forever young. <b>A join</b> of an
   * automation branch that is already a source ({@code joined} the branch) asks about that branch
   * alone, past both guards and whatever the automations say: qits-maintenance joins after every
   * committed run of its own branch, so the join is an explicit ask and the natural place to heal.
   *
   * <p>The git host is asked outside any transaction. <b>Nothing here throws, and an answer that
   * cannot be read changes nothing</b>: no git host, a failed or empty answer and an exception are a
   * debug line, and the next interval (or the next join) asks again. Only a plain "not contained"
   * re-folds, through {@link #remerge}, whose fold reads every source's head.
   *
   * @param joined the automation branch a join named again, or null for the sweep's check
   */
  private boolean refoldUnfoldedAutomationHeads(String id, String joined) {
    record Check(String repoId, String qualifiedId, String mergedSha, List<String> branches) {}
    Instant now = Instant.now();
    boolean guarded = joined == null;
    boolean timed = guarded && headCheckInterval != null && headCheckInterval.isPositive();
    if (timed) {
      Instant last = headCheckedAt.get(id);
      if (last != null && now.isBefore(last.plus(headCheckInterval))) {
        return false;
      }
    }
    Check check;
    try {
      check =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    ReleaseRequest row = requests.findByIdOptional(id).orElse(null);
                    if (row == null
                        || row.state != ReleaseRequest.State.PENDING
                        || row.queuedBehind != null
                        || row.mergedSha == null
                        || row.refoldOwedAt != null
                        || foldInFlight(row)) {
                      return null;
                    }
                    if (guarded
                        && (!automationsApply(row.repoId)
                            || automationsPassed(row)
                            || (timed
                                && row.armedAt != null
                                && now.isBefore(row.armedAt.plus(headCheckInterval))))) {
                      return null;
                    }
                    List<String> branches =
                        sources.listByRequest(row.id).stream()
                            .filter(source -> source.kind == ReleaseRequestSource.Kind.BRANCH)
                            .map(source -> source.name)
                            .filter(ReleaseRequests::isAutomationBranch)
                            .filter(name -> joined == null || name.equals(joined))
                            .toList();
                    return branches.isEmpty()
                        ? null
                        : new Check(row.repoId, row.qualifiedId, row.mergedSha, branches);
                  });
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read whether release request %s needs its heads checked", id);
      return false;
    }
    if (check == null) {
      return false;
    }
    if (timed) {
      headCheckedAt.put(id, now);
    }
    if (!gitHosts.isResolvable()) {
      LOG.debugf(
          "Release request %s: no git host to ask about its automation heads", check.qualifiedId());
      return false;
    }
    ReleaseGitHost gitHost = gitHosts.get();
    for (String branch : check.branches()) {
      ReleaseGitHost.Answer<ReleaseGitHost.Containment> answer;
      try {
        answer = gitHost.containment(check.repoId(), "refs/heads/" + branch, check.mergedSha());
      } catch (RuntimeException e) {
        answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
      }
      if (answer == null || !answer.ok() || answer.value() == null) {
        LOG.debugf(
            "Release request %s: whether fold %s carries the head of %s could not be read: %s",
            check.qualifiedId(),
            shortSha(check.mergedSha()),
            branch,
            answer == null ? "no answer" : answer.detail());
        continue;
      }
      if (answer.value().contained()) {
        continue;
      }
      String why =
          branch
              + " is at "
              + shortSha(answer.value().commit())
              + ", which fold "
              + shortSha(check.mergedSha())
              + " lacks; its push was not folded";
      LOG.infof("Release request %s re-folds: %s", check.qualifiedId(), why);
      try {
        remerge(id, why);
      } catch (RuntimeException e) {
        LOG.warnf(e, "Release request %s: the re-fold for %s failed", check.qualifiedId(), branch);
      }
      return true;
    }
    return false;
  }

  /**
   * A branch is gone, so it participates in nothing: it is dropped from every open request naming
   * it. A request left with nothing but the repository's default branch is <b>withdrawn</b> — there
   * is no work in it any more and the row would otherwise stand open forever (three did,
   * 2026-09-01) — and every other affected request simply re-folds without it. A withdrawn request
   * also asks qits-ci to cancel its runs: this is the exact case {@link #cancel}'s javadoc names —
   * a run still building the branch that was just deleted, about to fail {@code CLONE_FAILED} for a
   * reason that has nothing to do with the code under test.
   *
   * <p><b>A release's own deletions are not news here.</b> qits-githost announces the branches a
   * release consumed like any other deletion, but {@link #execute} asks for them only once the
   * request is RELEASED, and RELEASED is outside {@code findUnreleasedByBranches} — so they match
   * nothing, and a release can never be withdrawn or re-folded by the branches it consumed.
   *
   * <p><b>An open request's own backing branch is folded again</b> (qits-1167). A fold that equals
   * {@code main}'s head — every main-only request, and any request whose sources {@code main}
   * already contains — puts the backing branch at a commit {@code main} holds, so a merged-branch
   * sweep reads it as done and deletes it. The request still needs it: the pre-run automations and
   * QA fetch it, and the release commits onto it. The re-fold creates it again at the same sha, so
   * nothing re-arms and nothing is announced twice.
   *
   * <p><b>A withdrawal is told to the work item that waited on it</b> (qits-1671). Before, the
   * request's own thread said "Withdrawn: the branch was deleted" and nobody else heard: qits-1675
   * waited on {@code qits-qits-rr-226} after the request was gone. Now, beside the cancel and the
   * gate ticket, each work item a source of the request named — read before the deleted source was
   * dropped, so the deleted branch is among them — gets one comment through {@link
   * ReleaseRequestWithdrawalComments}, saying which request, which branch, and whether its last fold
   * added anything to the default branch: asked of the git host as lineage ({@link
   * ReleaseGitHost#contains}), never assumed, so a fold nobody could ask about is UNKNOWN and is
   * never told "nothing was lost". The comment changes no item's status, and nothing it does — a
   * failed ask, a missing port, a port that throws — can throw out of here.
   *
   * <p><b>The deleted tip is the better question</b> (qits-1869). {@code sha} is where the branch
   * stood at the deletion — {@code SCMDeleteBranch}'s {@code sha}; null or blank when unknown. It is
   * recorded on the branch's ledger rows ({@link BranchDeliveries#deletedAt}), after the WITHDRAWN
   * writes, so a row that ended earlier and is only deleted now gets it too; and when known, the
   * withdrawal's verdict asks whether the default branch contains the tip rather than the fold —
   * the fold merges every source of the request and is not this branch's work alone.
   */
  public void onBranchDeleted(String repoId, String branch, String sha) {
    String ownBranch =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests
                        .findByBackingBranch(repoId, branch)
                        .filter(row -> ReleaseRequestRepository.UNRELEASED.contains(row.state))
                        .map(row -> row.id)
                        .orElse(null));
    if (ownBranch != null) {
      LOG.infof(
          "The backing branch %s of open release request %s was deleted; folding again to"
              + " recreate it",
          branch, ownBranch);
      remerge(ownBranch, "its backing branch " + branch + " was deleted");
      return;
    }
    String tip = sha == null || sha.isBlank() ? null : sha;
    // Asked outside the transaction, once per repository: main is the same for every request.
    boolean keepAutomations = mainContainsDeletedTip(repoId, branch, tip);
    List<Affected> affected =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<Affected> touched = new ArrayList<>();
                  String main = mainOf(repoId);
                  // A branch that never got past PUSHED leaves the ledger; one a request carried
                  // keeps its row, and is WITHDRAWN from that request below (qits-1719).
                  deliveries.deleted(repoId, branch);
                  for (ReleaseRequest open : requests.findUnreleasedByBranches(repoId, List.of(branch))) {
                    // Read before the drop: the item to tell is named by the source being deleted.
                    List<String> before =
                        sources.listByRequest(open.id).stream()
                            .filter(source -> source.kind == ReleaseRequestSource.Kind.BRANCH)
                            .map(source -> source.name)
                            .toList();
                    sources
                        .find(open.id, ReleaseRequestSource.Kind.BRANCH, branch)
                        .ifPresent(sources::delete);
                    deliveries.withdrawn(open, List.of(branch));
                    if (!isAutomationBranch(branch) && !keepAutomations) {
                      // A person's source is gone, so the automation branches go too
                      // (qits-1764): each sits on the old fold, which carries the deleted
                      // branch, so the refold would take it back in. They regenerate from the
                      // new fold. Not when main already contains the deleted tip (qits-2096):
                      // the branch brought nothing beyond main, so there is nothing to keep out,
                      // and dropping lost qits-qits-rr-406's estate pins. Before the emptiness
                      // check, so a request the drop leaves at main alone is withdrawn.
                      List<String> dropped = dropAutomationSources(open);
                      if (!dropped.isEmpty()) {
                        LOG.infof(
                            "Release request %s: %s was deleted; automation branches dropped: %s",
                            open.qualifiedId, branch, dropped);
                      }
                    }
                    List<ReleaseRequestSource> left = sources.listByRequest(open.id);
                    boolean empty =
                        left.isEmpty()
                            || left.stream().allMatch(s -> s.name.equals(main));
                    if (empty) {
                      states.move(open, ReleaseRequest.State.WITHDRAWN);
                      open.detail = "Withdrawn: its source branch " + branch + " was deleted";
                      open.retryable = false;
                      open.updatedAt = Instant.now();
                      deliveries.withdrawn(open);
                      LOG.infof(
                          "Release request %s withdrawn: branch %s of %s was deleted",
                          open.id, branch, repoId);
                    } else {
                      open.updatedAt = Instant.now();
                    }
                    touched.add(
                        new Affected(
                            open.id,
                            empty,
                            open.gateTicketId,
                            open.repoName,
                            open.qualifiedId != null ? open.qualifiedId : open.id,
                            open.projectId,
                            open.mergedSha,
                            before,
                            main,
                            tip));
                  }
                  // After the WITHDRAWN writes, which clear it: the tip stays on every row left.
                  deliveries.deletedAt(repoId, branch, tip);
                  return touched;
                });
    for (Affected row : affected) {
      if (row.withdrawn()) {
        cancel(repoId, row.id(), "was withdrawn: its branch " + branch + " was deleted");
        closeGateTicket(
            row.id(),
            row.gateTicketId(),
            row.repoName(),
            UnattendedGateTickets.Ending.WITHDRAWN,
            "its branch `" + branch + "` was deleted");
        tellWithdrawn(repoId, branch, row);
        activateQueuedBehind(row.id());
      } else {
        remerge(row.id(), "the source branch " + branch + " was deleted");
      }
    }
  }

  /**
   * Whether the default branch of {@code repoId} already contains {@code tip}, the deleted head of
   * the person's source {@code branch} (qits-2096): then {@link #onBranchDeleted} keeps the open
   * requests' automation sources, since the old fold carries nothing of the branch that main does
   * not. Asked outside any transaction, and only when some open request names the branch. An
   * automation's own branch, an unknown tip, no git host, a failed read and a "no" all answer
   * false, which keeps qits-1764's drop.
   */
  private boolean mainContainsDeletedTip(String repoId, String branch, String tip) {
    if (tip == null || isAutomationBranch(branch) || !gitHosts.isResolvable()) {
      return false;
    }
    String main =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests.findUnreleasedByBranches(repoId, List.of(branch)).isEmpty()
                        ? null
                        : mainOf(repoId));
    if (main == null) {
      return false;
    }
    ReleaseGitHost.Answer<Boolean> answer;
    try {
      answer = gitHosts.get().contains(repoId, tip, "refs/heads/" + main);
    } catch (RuntimeException e) {
      answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
    }
    if (!answer.ok() || answer.value() == null) {
      LOG.warnf(
          "Whether %s of %s contains %s, the deleted head of %s, could not be read; its open"
              + " requests drop their automation branches: %s",
          main, repoId, shortSha(tip), branch, answer.detail());
      return false;
    }
    return answer.value();
  }

  /** {@link #onBranchDeleted(String, String, String)} with the deleted tip unknown. */
  public void onBranchDeleted(String repoId, String branch) {
    onBranchDeleted(repoId, branch, null);
  }

  /**
   * One open request {@link #onBranchDeleted} touched, read inside its transaction: whether it was
   * withdrawn, and what the withdrawal is told with (qits-1671) — the sources it had before the
   * deletion, its last fold, the default branch it was left with and the deleted branch's tip,
   * null when unknown (qits-1869).
   */
  private record Affected(
      String id,
      boolean withdrawn,
      String gateTicketId,
      String repoName,
      String qualifiedId,
      String projectId,
      String mergedSha,
      List<String> branchesBefore,
      String defaultBranch,
      String deletedSha) {}

  /**
   * Tells the work items of a request {@link #onBranchDeleted} withdrew (qits-1671), after the
   * withdrawal committed. The verdict is asked only when somebody will hear it. <b>Never throws</b>:
   * the withdrawal is done whatever this does, so a port that broke its own never-throw contract is
   * a WARN here.
   */
  private void tellWithdrawn(String repoId, String branch, Affected row) {
    boolean wrapper = wrapperEndings.isResolvable() && approvalPolicy.isEstateWrapper(repoId);
    if (!withdrawalComments.isResolvable() && !wrapper) {
      return;
    }
    // One lineage answer for both listeners: the comment's verdict and the ticket's ending.
    ReleaseRequestWithdrawalComments.Lost lost = lostBy(repoId, row);
    try {
      if (withdrawalComments.isResolvable()) {
        withdrawalComments
            .get()
            .withdrawn(
                new ReleaseRequestWithdrawalComments.Withdrawn(
                    row.id(),
                    row.qualifiedId(),
                    repoId,
                    row.repoName(),
                    row.projectId(),
                    branch,
                    row.branchesBefore(),
                    row.defaultBranch(),
                    lost));
      }
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not tell the work items of release request %s that it was withdrawn",
          row.qualifiedId());
    }
    // qits-150: a wrapper branch deleted with nothing left to add to main ended its delivery, the
    // empty wrapper's rule. Only NOTHING closes the ticket; UNRELEASED and UNKNOWN never do.
    if (wrapper && lost == ReleaseRequestWithdrawalComments.Lost.NOTHING) {
      try {
        wrapperEndings
            .get()
            .ended(
                new WrapperBranchEndings.Ended(
                    row.projectId(),
                    repoId,
                    branch,
                    row.id(),
                    row.qualifiedId(),
                    null,
                    WrapperBranchEndings.Ending.DELETED_MERGED,
                    row.deletedSha()));
      } catch (RuntimeException e) {
        // The port says it must not throw; the reconcile reads the same facts again.
        LOG.warnf(e, "Could not close the ticket of deleted wrapper branch %s", branch);
      }
    }
  }

  /**
   * What the withdrawn request's last fold added to the default branch (qits-1671): NOTHING when the
   * git host says the default branch contains it, UNRELEASED when it says it does not, and UNKNOWN
   * when there is no fold or no answer — "could not ask" is never "nothing was lost".
   *
   * <p>With the deleted branch's tip known (qits-1869) the question is the tip, never the fold: the
   * tip is the branch's own work, while the fold merges every source and may be a commit no ref
   * keeps. Its answer is final — a NO or a failed ask is not retried against the fold.
   */
  private ReleaseRequestWithdrawalComments.Lost lostBy(String repoId, Affected row) {
    String asked = row.deletedSha() != null ? row.deletedSha() : row.mergedSha();
    String what = row.deletedSha() != null ? "the deleted tip" : "its fold";
    if (asked == null || !gitHosts.isResolvable()) {
      return ReleaseRequestWithdrawalComments.Lost.UNKNOWN;
    }
    ReleaseGitHost.Answer<Boolean> answer;
    try {
      answer = gitHosts.get().contains(repoId, asked, "refs/heads/" + row.defaultBranch());
    } catch (RuntimeException e) {
      answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
    }
    if (!answer.ok() || answer.value() == null) {
      LOG.warnf(
          "Release request %s was withdrawn; whether %s contains %s %s could not be read: %s",
          row.qualifiedId(), row.defaultBranch(), what, shortSha(asked), answer.detail());
      return ReleaseRequestWithdrawalComments.Lost.UNKNOWN;
    }
    return answer.value()
        ? ReleaseRequestWithdrawalComments.Lost.NOTHING
        : ReleaseRequestWithdrawalComments.Lost.UNRELEASED;
  }

  /**
   * {@code main} now stands at {@code mainSha}, so every pending tag it contains LEAVES the implicit
   * source set — whoever put it there. Called by {@link ReleaseFinalization} once the git host has
   * applied a post-deployment merge, and off {@code SCMPublishCommit} for a push to the default
   * branch; every open request of the repository then re-folds without what left.
   *
   * <p><b>This is the only writer of {@code merged_at}, and it asks rather than assumes.</b> It used
   * to stamp exactly the tag finalization had just merged, which left every tag that reached {@code
   * main} some other way pending for ever: an OBSOLETE request's tag rides its successor there, and
   * no merge of <em>that</em> tag ever happens, so ten dead tags stood in every fold of one
   * repository (2026-09-29). The question is lineage, so lineage answers it: {@link
   * ReleaseGitHost#contains}, per pending row, abandoned ones included.
   *
   * <p><b>Finalization's own merge reaches this twice, and that is harmless.</b> {@link
   * ReleaseFinalization} calls it directly the moment its merge lands, so that finishing a release
   * does not depend on the bus; qits-githost also announces that merge as an {@code
   * SCMPublishCommit} on {@code main}, and the head listener calls it again off the event. Whichever
   * arrives second finds the rows already stamped — {@code listPending} no longer returns them, and
   * the stamp re-checks {@code mergedAt} under its own transaction anyway — so it finalizes nothing,
   * re-folds nothing and costs at most a few containment reads.
   *
   * <p><b>"Could not ask" is never "no", and neither stamps.</b> A failed answer leaves the row
   * pending with a WARN, and the next movement of {@code main} asks again; an owed merge whose own
   * check failed stays owed, so the sweep re-merges it (answering {@code unchanged}) and asks again
   * too. The asks run outside any transaction — they are HTTP — and the stamp re-checks {@code
   * mergedAt} inside its own, so two callers racing over one sha stamp once.
   *
   * <p><b>Content-idempotent, and that is the point.</b> A tag on {@code main} is already contained
   * in the fold through {@code main} itself, so dropping it changes nothing the git host can see: the
   * merge answers {@code unchanged}, no request is re-armed and no event is dispatched. One re-fold
   * per call, however many tags left, and none when nothing did.
   *
   * <p><b>And this is where a request FINISHES</b> (ticket b27384a3). Its tag reaching {@code main}
   * is the last thing that happens to a release, so a RELEASED request whose tag is stamped here
   * moves to {@link ReleaseRequest.State#FINALIZED} and leaves the open set. Two things follow:
   *
   * <ul>
   *   <li><b>The runs are cancelled last, not at the release.</b> They were cancelled when the tag
   *       was cut too — the backing branch is deleted there and a run on it is doomed — but a
   *       request that stayed open could have had a run queued against it since. This is the last
   *       moment anything could, so it is the honest place for the final ask, and it is the same
   *       best-effort {@link #cancel} every other caller makes.
   *   <li><b>A request in any other state is left exactly as it is.</b> An OBSOLETE one whose tag
   *       reached {@code main} inside its successor is not resurrected into FINALIZED: it was
   *       superseded, that is the record, and the successor is what finished. Only its row leaves
   *       the implicit set.
   * </ul>
   *
   * <p><b>A wrapper's {@code main} moving re-reads its project's configuration</b> (qits-767): when
   * {@code repoId} is a project's wrapper (archetype {@code PROJECT}), {@link
   * WrapperReconcileService#reconcileProjectConfig(String)} is handed to a thread of its own after
   * the tag work — never inside the caller's transaction, which for the head listener is the event
   * funnel's — and best effort: a failure there is logged and never reaches this method.
   * {@code main} only moves with finalized content, so this reads the <em>released</em> wrapper.
   *
   * <p><b>And what a list shows about the repository is re-read behind it</b> (qits-1201). Its gate
   * set ({@link ReleaseGates#mainMoved}) and the approval content of every fold still before its tag
   * ({@link ApprovalContentRecorder#mainMoved}) both read {@code main}, so both are read again on a
   * pool of their own — never on this thread, and never by the next list read, which keeps showing
   * what is stored until the new readings land. Until qits-1201 this only forgot them, and the next
   * list paid for the reads on its own thread.
   */
  public void onMainMoved(String repoId, String mainSha) {
    // The gate configuration is read from main: whatever moved it — a finalization merge or a hand
    // push — the remembered gate set predates the move. Forget it and read it again in the
    // background, so a display shows the stored set until the new one lands and never reads the git
    // host itself (qits-1201).
    gates.mainMoved(repoId);
    // So does the stored answer to the approval question's content half: it diffs each fold against
    // main (the merge base, and whether the fold adds anything to it). Every open fold of the
    // repository is re-read in the background; the stored reasons show until each is rewritten.
    contentRecorder.mainMoved(repoId);
    try {
      settleTagsOnMain(repoId, mainSha);
    } finally {
      try {
        wrapperConfigWorker.execute(() -> reconcileWrapperConfig(repoId));
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not hand %s's project.yml re-read to its worker", repoId);
      }
    }
  }

  /**
   * The wrapper half of {@link #onMainMoved}: re-reads {@code .config/qits/project.yml} when {@code
   * repoId} is a project's wrapper, and does nothing for any other repository. Never throws.
   */
  private void reconcileWrapperConfig(String repoId) {
    String projectId;
    try {
      projectId =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      repositories
                          .findByIdOptional(repoId)
                          .filter(repo -> repo.archetype == RepositoryArchetype.PROJECT)
                          .filter(repo -> repo.project != null)
                          .map(repo -> repo.project.id)
                          .orElse(null));
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not tell whether %s is a project's wrapper; its project.yml is not re-read", repoId);
      return;
    }
    if (projectId == null) {
      return;
    }
    try {
      wrapperReconcile.reconcileProjectConfig(projectId);
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Re-reading the project configuration of %s after its wrapper %s moved failed; the next"
              + " move or boot reads it again",
          projectId,
          repoId);
    }
  }

  private void settleTagsOnMain(String repoId, String mainSha) {
    ReleaseGitHost gitHost = gitHosts.isResolvable() ? gitHosts.get() : null;
    if (gitHost == null) {
      LOG.infof(
          "No git host is configured; cannot ask which pending tags of %s main at %s contains",
          repoId, shortSha(mainSha));
      return;
    }
    record Pending(String rowId, String tagName, String releasedSha) {}
    List<Pending> pending =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    pendingTags.listPending(repoId).stream()
                        .map(row -> new Pending(row.id, row.tagName, row.releasedSha))
                        .toList());
    List<Pending> contained = new ArrayList<>();
    for (Pending row : pending) {
      ReleaseGitHost.Answer<Boolean> answer;
      try {
        answer = gitHost.contains(repoId, row.releasedSha(), mainSha);
      } catch (RuntimeException e) {
        // The port says it must not throw; a throw is a port bug and is "could not ask", never "no".
        answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
      }
      if (!answer.ok()) {
        LOG.warnf(
            "Could not ask whether main of %s at %s contains the released tag %s; it stays an"
                + " implicit source until main moves again: %s",
            repoId, shortSha(mainSha), row.tagName(), answer.detail());
      } else if (Boolean.TRUE.equals(answer.value())) {
        contained.add(row);
      }
    }
    if (contained.isEmpty()) {
      return;
    }
    record Finalized(String requestId, String tagName, String gateTicketId, String repoName) {}
    List<String> stamped = new ArrayList<>();
    List<Finalized> finalized = new ArrayList<>();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Instant now = Instant.now();
              for (Pending candidate : contained) {
                ReleasedTagPendingMerge row =
                    pendingTags.findByIdOptional(candidate.rowId()).orElse(null);
                if (row == null || row.mergedAt != null) {
                  continue;
                }
                row.mergedAt = now;
                stamped.add(row.tagName);
                if (row.releaseRequestId == null) {
                  continue;
                }
                requests
                    .findByIdOptional(row.releaseRequestId)
                    .filter(request -> request.state == ReleaseRequest.State.RELEASED)
                    .ifPresent(
                        request -> {
                          states.move(request, ReleaseRequest.State.FINALIZED);
                          request.detail = null;
                          request.retryable = false;
                          request.updatedAt = now;
                          // FINALIZED is live for both kinds of repository: a service finalizes
                          // only once its deployment reported the version live, a library at its
                          // release (qits-1719).
                          deliveries.live(request);
                          finalized.add(
                              new Finalized(
                                  request.id,
                                  row.tagName,
                                  request.gateTicketId,
                                  request.repoName));
                        });
              }
            });
    for (Finalized done : finalized) {
      automationLedger.forget(done.requestId());
      LOG.infof("Release request %s is finalized: %s reached main", done.requestId(), done.tagName());
      cancel(repoId, done.requestId(), "is finalized: " + done.tagName() + " reached main");
      closeGateTicket(
          done.requestId(),
          done.gateTicketId(),
          done.repoName(),
          UnattendedGateTickets.Ending.FINALIZED,
          done.tagName());
    }
    if (stamped.isEmpty()) {
      return;
    }
    remergeOpenOf(
        repoId,
        null,
        (stamped.size() == 1 ? "the released tag " : "the released tags ")
            + String.join(", ", stamped)
            + " reached main");
  }

  /**
   * Whether {@code branch} is the repository's default branch — the question a push has to answer
   * before it can be news about {@code main}. The git host names a branch bare; a {@code
   * refs/heads/} spelling is read as the same branch rather than as a different one.
   */
  public boolean isMainBranch(String repoId, String branch) {
    if (branch == null) {
      return false;
    }
    String bare = branch.startsWith("refs/heads/") ? branch.substring("refs/heads/".length()) : branch;
    return QuarkusTransaction.requiringNew().call(() -> mainOf(repoId)).equals(bare);
  }

  /**
   * A verdict landed for {@code (repoId, commitSha)} — re-evaluate what it may settle. Called by
   * the bus consumption right after the ledger write; the evaluation opens transactions of its own,
   * so the claim never spans this datasource.
   *
   * <p><b>The commit is a MERGED sha</b>, which is what makes this read a filter rather than a fan-
   * out: {@code findPendingByCommit} matches requests whose current fold <em>is</em> that commit, so
   * a verdict for a superseded merge names no request and settles nothing. {@link #evaluate(String,
   * String)} re-checks the same equality inside its transaction, because the fold can move between
   * the two.
   *
   * <p><b>A verdict can also UN-reject, and that is ticket qits-309's half of this method.</b> A
   * {@code qits ci retry} re-fires a run at the same fold, so its verdict is the answer to a
   * rejection rather than news about a new one — and since the fold never moved there is no push to
   * re-arm the request with, which is why such a request used to sit REJECTED for ever with a green
   * build behind it. {@code supersededRunIds} is what makes that safe to act on: it is the lineage
   * the ledger just cleared, so a REJECTED request is reconsidered only where the run that rejected
   * it is in that set. A person's decline names no run and is left exactly where it was, which is
   * what {@code ReleaseRequestFlowTest} pins from both sides.
   *
   * <p><b>And a newer green of the request's OWN answers it too</b> (qits-1266): the CI gate is
   * decided by the request's newest own run ({@link CiVerdicts}), so a green QA run on its backing
   * branch that finished after the red — a phase rerun, or a retry whose lineage never reached this
   * service — is the gate's answer whether or not the ledger superseded the red. Leaving the request
   * REJECTED there would have the gate read PASSED beside a rejection, the disagreement qits-1266
   * exists to end. A green of anyone else's (main, another request) answers nothing, and a decline
   * names no run and is never found here.
   *
   * @param supersededRunIds the runs this verdict superseded, as {@link BuildStatusLedger#record}
   *     answered it. Empty for every ordinary build, which is almost all of them, and then this
   *     method is exactly what it was.
   */
  public void onVerdict(String repoId, String commitSha, Set<String> supersededRunIds) {
    List<String> pending =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests.findPendingByCommit(repoId, commitSha).stream()
                        .map(row -> row.id)
                        .toList());
    pending.forEach(id -> evaluate(id, commitSha));
    List<ReleaseRequest> rejected =
        QuarkusTransaction.requiringNew()
            .call(() -> List.copyOf(requests.findRejectedByCommit(repoId, commitSha)));
    for (ReleaseRequest row : rejected) {
      if (supersededRunIds.contains(row.rejectingRunId)) {
        reconsider(row.id, commitSha, "the run that rejected it was retried");
      } else if (answeredByNewerOwnGreen(row)) {
        reconsider(row.id, commitSha, "a newer run of its own passed");
      }
    }
  }

  /**
   * Whether a CI rejection has been answered by the request's own newest run at the same fold
   * coming back green (qits-1266) — read the way {@link #evaluate} reads the gate, so the reopen
   * and the gate it reopens into cannot disagree. Only a rejection that names a run qualifies: a
   * decline and an automation or fold rejection carry none.
   */
  private boolean answeredByNewerOwnGreen(ReleaseRequest row) {
    if (row.rejectingRunId == null || row.mergedSha == null || row.rejectingGate != null) {
      return false;
    }
    // Its own transaction: the verdict path runs under the bus claim's, on another datasource.
    List<CommitBuildStatusDto> verdicts =
        QuarkusTransaction.requiringNew().call(() -> ledger.verdictsOf(row.repoId, row.mergedSha));
    return CiVerdicts.newestOwn(verdicts, row, null)
        .filter(newest -> CiVerdicts.success(newest) && !newest.runId().equals(row.rejectingRunId))
        .isPresent();
  }

  /**
   * A QA run of a request's own was queued or started — reopen its CI rejection while that run
   * builds the very fold the red judged (qits-1731). Called by the {@code BuildStatusChanged}
   * consumption for a {@code RELEASE_REQUEST}-phase frame in {@code QUEUED} or {@code RUNNING},
   * <b>after</b> the mirror write, in a transaction of its own: the caller runs under the bus claim's
   * transaction on the eventstream datasource, {@link #onVerdict}'s arrangement and for its reason.
   *
   * <p><b>Why at the start and not only at the verdict.</b> A {@code qits ci retry} of the rejecting
   * run used to leave the request REJECTED for the whole of the retry, publishing nothing, until the
   * new verdict reopened and re-decided it 1.3 s apart (qits-projects-service-rr-385: retry {@code
   * 20082d84} queued at 06:40:49, PENDING announced 06:43:02). Every {@code qits wait
   * release-request} armed during the retry therefore fired on the stale REJECTED at once. Reopening
   * here announces {@code ReleaseRequestStateChanged} PENDING when the run is queued, through {@link
   * ReleaseRequestStates#move} after this transaction commits — the same move, the same announcement
   * and the same branch-delivery resume {@link #reconsider} makes.
   *
   * <p><b>The request is the one the mirror correlated the run to</b> ({@link
   * ReleasePipelineRuns#requestOf}), so a frame's {@code releaseRequestId} wins where it carries one
   * and the backing-branch correlation answers where it does not — read back rather than derived a
   * second time, so the mirror and this reopen cannot name two different requests for one run.
   *
   * <p><b>What reopens, under the row lock:</b> REJECTED; a CI rejection — {@code rejectingGate}
   * null and {@code rejectingRunId} set, which leaves a decline (no run), a fold failure and an
   * automation rejection (a gate, no run) exactly where they are; and {@link
   * ReleasePipelineRuns#buildingAgain} finding a run other than the rejecting one, building {@code
   * mergedSha}, newer than the red. That last read is the SAME predicate {@link #evaluate} holds the
   * red on, so a reopen is never undone by the next sweep tick; it also makes a start frame at a
   * superseded fold, a stale frame delivered after its run's terminal one, and a redelivery (the row
   * is PENDING by then) all no-ops.
   *
   * <p><b>It is not a re-arm</b>, {@link #reconsider}'s rule: the sha, the version and the approvals
   * stay; the rejection's run and gate go, the detail names the run building, {@code armedAt} is
   * stamped. And it does <b>not</b> evaluate: nothing new is known about the fold yet, and the run's
   * verdict ({@link #onVerdict} → {@code findPendingByCommit}) is what decides it.
   */
  public void onOwnRunStarted(String repoId, String runId) {
    if (repoId == null || runId == null) {
      return;
    }
    String reopened =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  String id = pipelineRuns.requestOf(runId).orElse(null);
                  if (id == null) {
                    return null;
                  }
                  ReleaseRequest row =
                      requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
                  if (row == null
                      || !repoId.equals(row.repoId)
                      || row.state != ReleaseRequest.State.REJECTED
                      || row.rejectingGate != null
                      || row.rejectingRunId == null
                      || row.rejectingRunId.equals(runId)
                      || row.mergedSha == null) {
                    return null;
                  }
                  Instant redAt = verdictInstantOf(row.repoId, row.mergedSha, row.rejectingRunId);
                  ReleasePipelineRun again =
                      pipelineRuns
                          .buildingAgain(row.id, row.mergedSha, row.rejectingRunId, redAt)
                          .orElse(null);
                  if (again == null) {
                    return null;
                  }
                  LOG.infof(
                      "Release request %s is reopened at %s: run %s is building it again after"
                          + " run %s rejected it",
                      id, shortSha(row.mergedSha), again.runId, row.rejectingRunId);
                  states.move(row, ReleaseRequest.State.PENDING);
                  row.rejectingRunId = null;
                  row.rejectingGate = null;
                  row.detail = buildingAgainDetail(again.runId);
                  row.updatedAt = Instant.now();
                  row.armedAt = row.updatedAt;
                  return id;
                });
    if (reopened != null) {
      // A PENDING request with a QA run going is an upstream building (gate 3, epic qits-897), which
      // a REJECTED one was not: its downstream requests read that, so they are asked again.
      downstreamReevaluation.upstreamMoved(reopened);
    }
  }

  /** The sentence a request held by a run building its fold again carries (qits-1731). */
  static String buildingAgainDetail(String runId) {
    return "Run " + runId + " is building this fold again";
  }

  /** The instant the ledger holds for one run's verdict at a fold, or null where it holds none. */
  private Instant verdictInstantOf(String repoId, String sha, String runId) {
    return ledger.verdictsOf(repoId, sha).stream()
        .filter(verdict -> runId.equals(verdict.runId()))
        .map(CommitBuildStatusDto::finishedAt)
        .filter(java.util.Objects::nonNull)
        .findFirst()
        .orElse(null);
  }

  /**
   * Put a REJECTED request back in front of its gates <b>at the fold it already has</b>, and
   * evaluate it there.
   *
   * <p><b>This is not a re-arm and must never become one.</b> {@link #rearm} is the one place a
   * request changes sha — it restarts the window, drops the version and says what folded — and
   * nothing about a retried run changes what would be released: the sources are the same, the merge
   * is the same, {@code mergedSha} is the same commit qits-ci has just built again. Moving the sha
   * here would invalidate the approval somebody has already given at this fold and re-announce a
   * fold nothing re-folded. So the state goes back to PENDING, the rejection's run and sentence go,
   * and {@code armedAt} is stamped: the request is in front of its gates again from now, and a
   * second PENDING stall at this fold is timed and keyed from the reopen (qits-1694,
   * {@code desktriggers/RequestStalledSource}). {@code armedAt} gates nothing since the settle window
   * went, so stamping it re-arms nothing: the sha, the version and the approval are untouched.
   *
   * <p><b>The state is flipped BEFORE {@link #evaluate} rather than by relaxing its guard</b>, and
   * that is the design decision behind this method existing at all. {@code evaluate} is a function
   * of a PENDING row — every arm of it assumes nothing has judged this fold yet — and admitting
   * REJECTED to it would put the question "is this rejection answerable?" inside the gate machine,
   * where the answer would have to be re-decided on every sweep tick and on every unrelated
   * evaluation. Deciding it once, here, keeps the gate's own precondition exactly as it was, and
   * keeps the whole of the discrimination in the two callers that have the evidence for it.
   *
   * <p>The sentence is dropped rather than rewritten: what it said was which run rejected this fold,
   * and that run has been superseded. What holds the request now, if anything does, is
   * {@code evaluate}'s to say in the very next breath.
   *
   * <p><b>Since qits-1731 this is the BACKSTOP and not the first answer to a retry.</b> The retry's
   * own start frame reopens the request the moment qits-ci queues the run ({@link
   * #onOwnRunStarted}), and {@code evaluate} holds the red while that run builds; this method is
   * still what reopens a rejection whose start frame was missed (consumed late, or never), from the
   * verdict path and from the sweep, exactly as before.
   */
  private void reconsider(String id, String verdictSha, String why) {
    boolean reopened =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row =
                      requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
                  if (row == null
                      || row.state != ReleaseRequest.State.REJECTED
                      || row.rejectingRunId == null) {
                    return false;
                  }
                  LOG.infof(
                      "Release request %s is reconsidered at %s: %s (run %s)",
                      id, shortSha(row.mergedSha), why, row.rejectingRunId);
                  states.move(row, ReleaseRequest.State.PENDING);
                  row.rejectingRunId = null;
                  row.rejectingGate = null;
                  row.detail = null;
                  row.updatedAt = Instant.now();
                  row.armedAt = row.updatedAt;
                  return true;
                });
    if (reopened) {
      evaluate(id, verdictSha);
    }
  }

  /**
   * Put a request the <b>automations</b> rejected back in front of its gates at the fold it already
   * has (qits-1199) — {@link #reconsider}'s twin, and for its reasons not a re-arm: same fold, same
   * approval. {@code armedAt} is stamped as there (qits-1694), so a stall after the reopen is its
   * own. The caller evaluates afterwards.
   *
   * <p>Only a REJECTED row whose {@link ReleaseRequest#rejectingGate} is the automations gate, under
   * the row lock, and only on evidence about that cause: the note at the fold is no longer FAILED
   * (FRESH, or PENDING because a re-run is in flight) or a person waived the fold. An UNKNOWN note,
   * or none, is no news and the rejection stands. A red build and a decline carry no rejecting gate,
   * so nothing here can reopen either — which is what makes a waiver on one a no-op.
   *
   * @return whether the request was reopened
   */
  private boolean reopenAutomationRejection(String id, String why) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              ReleaseRequest row =
                  requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
              if (row == null
                  || row.state != ReleaseRequest.State.REJECTED
                  || !AutomationsGate.KIND.equals(row.rejectingGate)
                  || row.mergedSha == null) {
                return false;
              }
              AutomationLedger.State noted =
                  automationLedger
                      .noteFor(row.id)
                      .filter(note -> row.mergedSha.equals(note.foldSha()))
                      .map(AutomationLedger.Note::state)
                      .orElse(null);
              boolean answered =
                  noted == AutomationLedger.State.FRESH
                      || noted == AutomationLedger.State.PENDING
                      || waivers.latestFor(row.id, row.mergedSha).isPresent();
              if (!answered) {
                return false;
              }
              LOG.infof(
                  "Release request %s is reconsidered at %s: %s",
                  id, shortSha(row.mergedSha), why);
              states.move(row, ReleaseRequest.State.PENDING);
              row.rejectingGate = null;
              row.rejectingRunId = null;
              row.detail = null;
              row.updatedAt = Instant.now();
              row.armedAt = row.updatedAt;
              return true;
            });
  }

  /**
   * The safety net under the event-driven path: re-evaluates every request whose fold can still
   * move ({@link ReleaseRequestRepository#UNRELEASED}; a RELEASED one is open but has no gate left
   * in front of its tag, and {@code ReleaseFinalization.sweep} is the belt under what it does owe). It is what turns
   * "could not ask qits-ci" and "the verdict has not landed yet" into delays instead of stalls, what
   * retries a FAILED execution — a <b>retryable</b> one only — and what re-folds a request whose
   * very first merge could not be made because the git host was unreachable.
   *
   * <p><b>It is also the only thing that will ever release a request whose verdict arrived while
   * this service was down.</b> The gate now passes on a verdict and nothing else, so a missed
   * consumption is a request that sits PENDING until something asks again — which is this.
   *
   * <p><b>A REJECTED request is visited now, and it is visited to ask ONE question</b> (ticket
   * qits-309): whether the run that rejected it still stands in the ledger. A {@code qits ci retry}
   * supersedes that run at the same fold, and since the fold never moved there is no push coming to
   * re-arm the request with — so without this arm a green retry would leave the request rejected
   * whenever the verdict's own path did not reach it. It is not a re-evaluation of every rejection:
   * a rejection nothing superseded is answered by a push exactly as it always was, and a rejection a
   * person made names no run and is never touched here. A rejection the <b>automations</b> made
   * (qits-1199) is the second question: its automations are re-read at the fold, and a note no
   * longer FAILED, or a waiver, reopens it ({@link #reopenAutomationRejection}).
   *
   * <p><b>It is the backstop under an owed re-fold</b> (qits-1570): a request whose automation branch
   * moved while its fold was in flight, and whose fold is in flight no more, is re-folded here if
   * nothing else has done it yet — once, since the fold that lands clears the marker. A READY request
   * owes nothing: an automation's owed re-fold is forgiven at READY, and the two that are not ({@link
   * #FOLD_UNREACHABLE}, {@link #AWAITING_PUSH}) never stand on a READY row (qits-1852: {@link
   * #evaluate} holds it PENDING, and {@link #apply} moves a READY one back). A re-fold the git host
   * could not make is owed the same way (qits-1850, {@link #FOLD_UNREACHABLE}) and paid here once
   * {@link #unreachableRefoldBackoff} has passed since the failed attempt.
   *
   * <p><b>It is the backstop under a lost push of an automation branch</b> (qits-3606). A PENDING
   * fold holding on its automations — they apply and have not passed at it — that is at least
   * {@link #headCheckInterval} old and was not head-checked within it asks the git host whether it
   * contains each automation branch's head, and re-folds when one is missing ({@link
   * #refoldUnfoldedAutomationHeads}). Before it a request re-folded here only with no fold or a
   * re-fold owed, so qits-deployments-service-rr-308 stood three hours on fold 4b75ec2a, its
   * dependency-bump branch at 509a4b1e, after the push's {@code SCMPublishCommit} was lost
   * (2026-12-09).
   *
   * <p>A CONFLICTED request is deliberately <b>not</b> re-folded here. A conflict is a fact about
   * content that answers the same on every knock, and knocking anyway is the unbounded-loop defect
   * this file already paid for once (measured 2026-09-01). Something has to change first, and the
   * things that change it are all triggers of their own. A request the <b>fold</b> REJECTED — a
   * source the git host does not have (qits-1221, {@code rejecting_gate = fold}) — is left alone for
   * the same reason: neither re-folded nor re-read, and answered by the push that re-creates it.
   * A source missing inside its grace is not rejected at all (qits-1751): the request stays where it
   * was, owing a re-fold ({@link #AWAITING_PUSH}), and this pass knocks for it — as the first fold
   * where none was made yet, else as the owed re-fold — until the push lands or the grace runs out
   * and the knock rejects.
   *
   * <p><b>A queued request is skipped, and a stale queue is activated first</b> (epic qits-1580): a
   * request queued behind the active one is neither folded nor evaluated while that one is
   * unreleased, and one whose active request has ended without activating it is activated and
   * folded here — the backstop under {@link #activateQueuedBehind}.
   */
  public void sweep() {
    // THE BACKSTOP UNDER THE ACTIVATION (epic qits-1580): a queue whose active request has ended and
    // that nothing activated is activated and folded first, so the pass below sees it as active.
    activateStaleQueues();
    List<ReleaseRequest> open =
        QuarkusTransaction.requiringNew().call(() -> List.copyOf(requests.listUnreleased()));
    // The head check's throttle remembers only requests still open (qits-3606).
    Set<String> openIds = open.stream().map(row -> row.id).collect(Collectors.toSet());
    headCheckedAt.keySet().retainAll(openIds);
    for (ReleaseRequest row : open) {
      if (row.queuedBehind != null) {
        // A queued request is neither folded nor evaluated: it waits (epic qits-1580).
        continue;
      }
      // A request the fold REJECTED (qits-1221) is not knocked again either, CONFLICTED's reason: a
      // source the git host does not have answers the same every time, and a push re-folds it.
      if (row.state != ReleaseRequest.State.CONFLICTED
          && !FoldFailure.rejected(row)
          && row.mergedSha == null) {
        remerge(row.id, "the first fold had not been made yet");
        continue;
      }
      // THE BACKSTOP UNDER AN OWED RE-FOLD (qits-1570). An automation branch that moved while the
      // fold was in flight is paid by the evaluation that ends the flight — a red verdict, a
      // decline, gate 3's interrupt — and this is what pays it when the flight ended any other way
      // (a restart forgot the pre-run's note, a fold that could not be made, a verdict path that
      // never ran). The fold that pays it evaluates the request itself.
      if (row.refoldOwedAt != null && payOwedRefold(row.id)) {
        continue;
      }
      // THE BACKSTOP UNDER A LOST PUSH (qits-3606). A fold holding on its automations whose
      // automation branch has a head the fold lacks was re-folded by nothing once the push's
      // SCMPublishCommit went missing; the git host is asked here, throttled, and the fold that
      // carries the head evaluates the request itself.
      if (row.state == ReleaseRequest.State.PENDING
          && row.mergedSha != null
          && row.refoldOwedAt == null
          && refoldUnfoldedAutomationHeads(row.id, null)) {
        continue;
      }
      switch (row.state) {
        case PENDING -> evaluate(row.id);
        case READY -> enqueueExecution(row.id);
        case FAILED -> {
          if (row.retryable) {
            enqueueExecution(row.id);
          }
        }
        case REJECTED -> {
          // THE BELT UNDER THE RETRY PATH, and the only reason REJECTED is not still `default`.
          // A rejection is answered by a push, which re-arms — with one exception: a `qits ci retry`
          // re-fires the rejecting run at this very fold, and the verdict that lands is what takes
          // the rejection back. The event path does that already; this is what does it when the
          // event path could not, which is every reason the sweep exists for the others (this
          // service was down, the claim rolled back, the request was mid-flight when the verdict
          // arrived).
          //
          // The question asked is the ledger's and nothing is re-derived: the run this request
          // names is either still standing there or it has been superseded, and absent means
          // superseded because a retry is the only thing that ever deletes a row. A human decline
          // names no run at all, so it is not asked about and can never be re-opened here — which
          // is the same discrimination the event path makes, made from the other end.
          if (FoldFailure.KIND.equals(row.rejectingGate)) {
            // THE FOLD'S REJECTION (qits-1221) names no run and no automation: nothing at this
            // fold can answer it, only a push of the missing source, which re-folds it on its own.
          } else if (AutomationsGate.KIND.equals(row.rejectingGate)) {
            // AN AUTOMATION'S REJECTION (qits-1199) is answered at this fold by a re-run, which
            // the re-read below learns, or by a waiver. A push re-arms it through the fold, as any.
            refreshAutomations(row.id, null);
            if (reopenAutomationRejection(row.id, "its automations are no longer failed")) {
              evaluate(row.id);
            }
          } else if (row.rejectingRunId != null && !ledger.stands(row.rejectingRunId)) {
            reconsider(row.id, row.mergedSha, "the run that rejected it no longer stands");
          } else if (answeredByNewerOwnGreen(row)) {
            // A NEWER GREEN OF ITS OWN (qits-1266): the gate is the newest own run's, so a green
            // that finished after the rejecting red answers it with or without a supersession.
            reconsider(row.id, row.mergedSha, "a newer run of its own passed");
          }
        }
        default -> {}
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The fold
  // ---------------------------------------------------------------------------------------------

  /**
   * A fold that produced something new, carried out of its transaction so the announcement is made
   * after it — never inside, the rule {@code RepositoryRenamedAnnouncer} states. Null stands for
   * "nothing to announce", which is every other outcome.
   */
  private record Folded(
      String releaseRequestId,
      String releaseRequestQualifiedId,
      String projectId,
      String repoId,
      String repoName,
      String backingBranch,
      String mergedSha,
      String supersededSha,
      Instant changedAt,
      String priority) {}

  /**
   * Fold one request's sources onto its backing branch, and act on what came back. Package-private
   * so the suite can drive a single fold without a trigger.
   *
   * <p>The git-host call is made <b>outside</b> every transaction, the shape the door call already
   * takes: the read that assembles the sources and the write that applies the answer are two short
   * transactions with an HTTP round trip between them.
   *
   * <p><b>Exactly one fold, and every pin is the git host's to decide.</b> Two sources bumping one
   * {@code <….version>} in a pom, or one dependency in a package.json, is a text conflict only the
   * git host holds the chunks of, so the fold goes out with {@code versionPins} and the far side
   * decides those itself, newer wins. Two sources pinning one submodule at two releases of the same
   * sibling is the same shape one level down, and since qits-958 the fold also goes out with {@code
   * gitlinkPins}: the git host picks the later release where it contains the other and writes the
   * {@code Resolved-Gitlink} trailers into the merge commit itself. There is no second fold and no
   * decision made on this side — the git host holds the conflict, the siblings' tags and their
   * lineage in one place, so it is the one place that decides.
   *
   * <p>Both kinds of decision come back with the outcome and are logged at INFO, one trailer line
   * each. Not on the request's detail: the gate pass that follows every fold rewrites that sentence
   * at once, so it would be a record nobody ever reads. What the git host could not decide comes
   * back in the 409; a gitlink conflict it examined and declined carries a {@code declined} sentence
   * saying why, and those sentences are appended to the CONFLICT arm's detail by {@link #apply}, so
   * the person the conflict now belongs to reads why no machine took it.
   */
  void remerge(String id, String why) {
    record Ask(
        String repoId,
        String projectId,
        String repoName,
        List<String> refs,
        List<ReleaseRequestSource> named,
        String main,
        String qualifiedId,
        String backingBranch,
        boolean stillOpen) {}
    Ask ask =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row = requests.findByIdOptional(id).orElse(null);
                  if (row == null || !ReleaseRequestRepository.UNRELEASED.contains(row.state)) {
                    return new Ask(null, null, null, List.of(), List.of(), null, null, null, false);
                  }
                  if (row.queuedBehind != null) {
                    // A QUEUED REQUEST FOLDS NOTHING (epic qits-1580): no fold, so no automations,
                    // no announcement and no QA, and a push to one of its branches costs nothing.
                    // Its activation folds it.
                    LOG.debugf(
                        "Release request %s is queued behind %s; not folding (%s)",
                        row.qualifiedId, row.queuedBehind, why);
                    return new Ask(null, null, null, List.of(), List.of(), null, null, null, false);
                  }
                  // The project is read here, inside the one read transaction, because the fold
                  // itself is made outside every transaction.
                  String projectId =
                      repositories
                          .findByIdOptional(row.repoId)
                          .map(
                              repository ->
                                  repository.project == null ? null : repository.project.id)
                          .orElse(null);
                  // The name rides along for the git host alone, which announces the fold like a
                  // push and is told the address pair because it stores none.
                  List<ReleaseRequestSource> named = sources.listByRequest(id);
                  return new Ask(
                      row.repoId,
                      projectId,
                      row.repoName,
                      refsOf(named, implicitFor(row.repoId)),
                      named,
                      mainOf(row.repoId),
                      row.qualifiedId,
                      row.backingBranch(),
                      true);
                });
    if (!ask.stillOpen()) {
      return;
    }
    String target = "refs/heads/" + ask.backingBranch();
    if (!mergers.isResolvable()) {
      note(id, "No git host is configured; the sources for this request cannot be folded");
      return;
    }
    String message =
        "Release request " + ask.qualifiedId() + ": " + describe(id, ask.repoId(), ask.named(), ask.main());
    BackingBranchMerger.Outcome outcome =
        fold(id, ask.repoId(), ask.projectId(), ask.repoName(), target, ask.refs(), message);
    String attempted = null;
    if (outcome.result() == BackingBranchMerger.Result.CONFLICT) {
      // What the git host's gitlink rule said about the conflicts it declined, if anything. Nothing
      // here re-folds on it: a conflict answers the same on every knock.
      String declined =
          outcome.conflicts().stream()
              .map(BackingBranchMerger.Conflict::declined)
              .filter(sentence -> sentence != null && !sentence.isBlank())
              .distinct()
              .collect(Collectors.joining("; "));
      attempted = declined.isEmpty() ? null : declined;
    }
    if (outcome.folded() && !outcome.resolvedGitlinks().isEmpty()) {
      LOG.infof(
          "Release request %s: qits-githost decided %d submodule pin(s) in the fold:\n%s",
          id,
          outcome.resolvedGitlinks().size(),
          outcome.resolvedGitlinks().stream()
              .map(BackingBranchMerger.ResolvedGitlink::trailer)
              .collect(Collectors.joining("\n")));
    }
    if (outcome.folded() && !outcome.resolvedVersions().isEmpty()) {
      LOG.infof(
          "Release request %s: qits-githost decided %d version pin(s) in the fold:\n%s",
          id,
          outcome.resolvedVersions().size(),
          outcome.resolvedVersions().stream()
              .map(BackingBranchMerger.ResolvedVersion::trailer)
              .collect(Collectors.joining("\n")));
    }
    Folded folded = apply(id, target, why, outcome, attempted);
    if (folded != null) {
      // The fold has committed: read what it changes in the background and write it onto the row,
      // so a list shows it without reading git itself (qits-1201). Never blocks, never throws.
      contentRecorder.enqueue(folded.repoId(), folded.mergedSha());
      if (folded.supersededSha() != null) {
        // A fold that REPLACED a sha, not the first one: whatever qits-ci is still running for this
        // request is grinding on content nobody will accept. See cancel() for why this is best
        // effort and why it is scoped to this request alone.
        cancel(
            folded.repoId(),
            folded.releaseRequestId(),
            "was superseded by a re-fold onto " + shortSha(folded.mergedSha()));
      }
      // THE PRE-RUN COMES FIRST (qits-1133). The automations are asked BEFORE anything is announced,
      // because the announcement is what starts QA in qits-ci and an automation that still has a
      // commit to make re-folds the request and cancels that build — fd25eb6e started four release
      // builds for one change that way. So a fold whose pre-run is still moving is announced
      // preRun=PENDING (qits-ci builds nothing for it) and evaluate() announces preRun=DONE, once
      // per sha, the moment every applicable automation is fresh or waived. A fold whose pre-run is
      // already settled — none applies, or the far side answered FRESH on the spot — is not
      // announced here at all: evaluate(), called just below, makes its one DONE announcement.
      refreshAutomations(folded.releaseRequestId(), folded.supersededSha());
      if (preRunPending(folded)) {
        announce(folded, ReleaseRequestAnnouncer.PRE_RUN_PENDING);
      }
    }
    if (outcome.folded()) {
      evaluate(id);
    }
  }

  /**
   * <b>What this fold is about</b> (qits-1673): the derived text the merge message carries. The
   * release commit, its tag and the desk's approval line derive the same words from the same
   * sources when they need them ({@link #textOf}); nothing stores the text.
   *
   * <p>A {@code maintenance/*} source is labelled by its head commit's subject, and this is where
   * that is read: from the git host, once per such source per fold, outside every transaction, and
   * stored on the source row ({@link ReleaseRequestSource#label}) so that a read never asks the git
   * host. A branch the host cannot read keeps the label it had — or none, which reads as the branch
   * name. Never throws: a label is not worth a fold.
   */
  private String describe(
      String id, String repoId, List<ReleaseRequestSource> named, String main) {
    Map<String, String> read = new HashMap<>();
    if (gitHosts.isResolvable()) {
      for (ReleaseRequestSource source : named) {
        if (!ReleaseRequestItems.labelledByCommit(source.name)) {
          continue;
        }
        try {
          ReleaseGitHost.Answer<ReleaseGitHost.BranchTip> tip =
              gitHosts.get().tip(repoId, source.name);
          String subject =
              tip.ok() && tip.value() != null
                  ? ReleaseRequestItems.maintenanceLabelOf(tip.value().message())
                  : null;
          if (subject != null) {
            read.put(source.id, subject);
            source.label = subject;
          }
        } catch (RuntimeException e) {
          LOG.debugf(e, "Could not read the head of %s for release request %s", source.name, id);
        }
      }
    }
    String text = ReleaseRequestItems.text(items.items(named, main));
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                read.forEach(
                    (sourceId, subject) ->
                        sources
                            .findByIdOptional(sourceId)
                            .filter(row -> !subject.equals(row.label))
                            .ifPresent(row -> row.label = subject));
              });
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not record what release request %s is about", id);
    }
    return text;
  }

  /**
   * <b>What request {@code id} is about, now</b> (qits-1673): its items' text ({@link
   * ReleaseRequestItems#text}) derived from the sources it carries at this moment, with the labels
   * the last fold stored on its {@code maintenance/*} sources. The release commit and its tag, and
   * the desk's approval line, read it here. Reads the request in a short transaction of its own and
   * the work items outside it, so it is called outside every transaction; null for a request that
   * does not exist.
   */
  public String textOf(String id) {
    record Read(List<ReleaseRequestSource> named, String main) {}
    Read read =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row = requests.findByIdOptional(id).orElse(null);
                  return row == null
                      ? null
                      : new Read(sources.listByRequest(row.id), mainOf(row.repoId));
                });
    return read == null ? null : ReleaseRequestItems.text(items.items(read.named(), read.main()));
  }

  /**
   * One call to the merge port, with the port's must-not-throw contract belted, and always with
   * {@code versionPins} and {@code gitlinkPins} — see {@link #remerge}. One call site: every pin
   * decision is the git host's, made during this call, so nothing here ever folds a second time
   * and no directive is ever sent.
   *
   * <p><b>Every fold is a rebuild</b> (user decision 2026-10-09): the git host builds it from
   * {@code main} and the request's sources alone and moves {@code release/<id>} onto it with a
   * lease, so the previous fold is never a parent. Folding onto the previous fold made every source
   * move one more two-parent merge on the branch — 23 of them and 51 commits on
   * {@code main..release/<id>} on request dd113f4c — and kept a source's old commits in the fold after
   * the source was force-pushed. The parents of the merge are the effective refs in {@link
   * #refsOf} order. Nothing on this side assumed the old fold is an ancestor of the new one: the gate
   * is keyed on the sha, {@link FoldChanges#pathsBetween} is a tree diff, and a moved fold already
   * cancels the runs it superseded.
   *
   * <p><b>One is the ceiling.</b> A conflict is applied as it stands, with no retry behind it. That
   * matters more than it looks: {@link #sweep()} deliberately does not re-fold a CONFLICTED request
   * — a conflict answers the same on every knock, and knocking anyway is the unbounded-retry defect
   * this aggregate already paid for once (cf91a63, measured 2026-09-01).
   */
  private BackingBranchMerger.Outcome fold(
      String id,
      String repoId,
      String projectId,
      String repoName,
      String target,
      List<String> refs,
      String message) {
    try {
      return mergers
          .get()
          .merge(repoId, projectId, repoName, target, refs, message, List.of(), true, true, true);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not lose the request.
      LOG.warnf(e, "The backing-branch merger threw for release request %s", id);
      return BackingBranchMerger.Outcome.unreachable("merger error: " + e.getMessage());
    }
  }

  /**
   * <b>The arming seam of the automations gate.</b> A fold that produced something new is a request
   * that has just been armed onto content nobody has looked at, and for every repository that content
   * may need regenerating before it can ship — a wrapper's gitlink pins older than what its members
   * released, a landing page's screenshot references older than its rendering. This is where
   * qits-maintenance is asked, on every fold of every repository (epic qits-978).
   *
   * <p><b>One seam covers both triggers, which is why it is here and not at two call sites.</b>
   * {@link #request} folds on creation and that first fold produces a {@link Folded}; every re-arm
   * goes through {@link #apply}'s merged arm, which produces one too. So "the request was created"
   * and "the request was re-armed" are the same event seen from this line, and a third trigger added
   * later gets the refresh for free as long as it re-folds — which is the only way a request's
   * content ever changes. The superseded sha travels along, so the far side can tell what the fold
   * changed and carry an outcome over a re-fold an automation's own commit caused.
   *
   * <p>It runs <b>before</b> {@link #evaluate} does, so the very first gate pass after a fold already
   * has an answer to read: a repository no automation applies to releases on the same pass it always
   * did, rather than holding once for a fact that was already true.
   *
   * <p>Outside every transaction, its own try/catch, never able to fail a fold — {@link #cancel}'s
   * posture beside it, and for the same reason: the merge has already landed, and no enrichment of a
   * landed fold may undo it. The refresh promises not to throw; this is the belt.
   */
  private void refreshAutomations(String requestId, String previousFoldSha) {
    try {
      automationRefresh.refresh(requestId, previousFoldSha);
    } catch (RuntimeException e) {
      // It says it must not throw; a throw is a bug in it and must not cost the fold. The request
      // then holds, because absence of a note is the hold.
      LOG.warnf(e, "Could not refresh the automations of release request %s", requestId);
    }
  }

  /**
   * Whether the automations gate holds {@code repoId}'s requests: wherever qits-maintenance is
   * configured to answer, and for the estate wrapper always — with no port a wrapper holds, as the
   * estate gate always did, while an ordinary repository releases as it did before automations
   * existed. Must be asked inside a transaction (the wrapper reading is a row lookup).
   */
  private boolean automationsApply(String repoId) {
    return automationRefresh.configured() || approvalPolicy.isEstateWrapper(repoId);
  }

  /**
   * Whether this fold of this request has passed the automations gate: a FRESH note about exactly
   * this sha, or a person's waiver of exactly this sha. Inside the caller's transaction.
   */
  private boolean automationsPassed(ReleaseRequest row) {
    return automationLedger.fresh(row.id, row.mergedSha)
        || waivers.latestFor(row.id, row.mergedSha).isPresent();
  }

  /**
   * Whether the note about exactly this fold is FAILED with <b>nothing still in flight</b> — no kind
   * REQUESTED, RUNNING or COMMITTED (qits-1199). That is a rejection; a failure beside a kind still
   * moving is a hold, because what is moving may yet re-fold the request.
   */
  private boolean automationsFailedAndSettled(ReleaseRequest row) {
    return automationLedger
        .noteFor(row.id)
        .filter(note -> row.mergedSha.equals(note.foldSha()))
        .filter(note -> note.state() == AutomationLedger.State.FAILED)
        .filter(
            note ->
                note.automations().stream()
                    .noneMatch(
                        entry ->
                            "REQUESTED".equals(entry.state())
                                || "RUNNING".equals(entry.state())
                                || "COMMITTED".equals(entry.state())))
        .isPresent();
  }

  /**
   * Ask qits-ci to stop this request's in-flight QA runs, because they can no longer settle
   * anything: the fold they were started for was superseded, or the request itself has concluded
   * (RELEASED, WITHDRAWN, or finalized with nothing left running).
   *
   * <p><b>Best effort, and never able to fail a fold, a release or a withdrawal.</b> The gate is
   * correlated by sha — a verdict naming a merge this request has already moved past, or one whose
   * request has already concluded, matches nothing and settles nothing — so the cancellation buys a
   * build agent and closes the window a stale run could otherwise land a verdict in (a CI recipe
   * checking out a branch the release already deleted fails {@code CLONE_FAILED} rather than
   * silently, but a run that started before the delete and finishes after it is exactly the race
   * this closes) rather than deciding correctness. An unreachable qits-ci, a refusal and no
   * implementation at all are one answer: carry on. That is also why every call site makes it
   * <b>after</b> its own write transaction and outside every transaction, beside the announcement.
   *
   * <p><b>Scoped to this request and never to the repository.</b> A repository has at most one
   * unreleased request (see {@link #request}), but it can still have another one open beside it — a
   * RELEASED request waiting on its publish run, or one of the several a repository accumulated
   * before that rule reached every archetype — and that request's runs are none of this one's
   * business. The per-repository rule that one build runs at a time lives in qits-ci's accept
   * path, not here: this cancels by request id and nothing wider.
   *
   * <p><b>Only the request's QA runs, and never the tag's own publish run, at every call site.</b>
   * This asks for {@link QaRunCancellations#cancelQaRunsOf} (qits-ci's {@code RELEASE_REQUEST}
   * phase). A publish run carries the same {@code releaseRequestId}, but it belongs to a tag that was
   * really cut, not to this request's lifecycle. Two call sites can meet one in flight: RELEASED,
   * whose tag push may have queued it first (qits-1264), and {@link #endSuperseded}, because a
   * RELEASED request stays open until its tag reaches {@code main} and a red one is superseded
   * whatever its publish run is doing — a deployment can fail while the run is still going, and a
   * failed run can be retried (qits-733, qits-1471). Everywhere else there is no publish run, so
   * QA-only is the same set and the rule needs no exceptions. {@link
   * QaRunCancellations#cancelRunsOf} is not called from here.
   */
  private void cancel(String repoId, String requestId, String reason) {
    cancel(repoId, requestId, reason, null);
  }

  /**
   * {@link #cancel(String, String, String)} with the word qits-ci records on each run it cancels
   * ({@code wireReason}, e.g. {@link QaRunCancellations#HELD_BY_PRE_RUN_GATE}); null sends none, which
   * is every call site since gate 3's interrupt (qits-909) was removed (qits-3008).
   */
  private void cancel(String repoId, String requestId, String reason, String wireReason) {
    if (!cancellations.isResolvable()) {
      return;
    }
    try {
      LOG.debugf(
          "Release request %s %s; asking qits-ci to cancel its QA runs", requestId, reason);
      if (wireReason == null) {
        cancellations.get().cancelQaRunsOf(repoId, requestId);
      } else {
        cancellations.get().cancelQaRunsOf(repoId, requestId, wireReason);
      }
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not cost the fold.
      LOG.warnf(e, "Could not ask qits-ci to cancel the runs of release request %s", requestId);
    }
  }

  /**
   * The write half of a fold: the row is re-read, so a request settled mid-call is left alone.
   *
   * @param attempted why the git host declined the gitlink conflicts it examined — the conflicts'
   *     {@code declined} sentences, joined — or null where it declined none. It is appended to the CONFLICT arm's own sentence and to nothing else —
   *     <b>the state machine keeps exactly one CONFLICT arm</b>, because a second one would be a
   *     second place the conflicted state is written and the two would drift.
   */
  private Folded apply(
      String id,
      String target,
      String why,
      BackingBranchMerger.Outcome outcome,
      String attempted) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              // UNDER THE ROW LOCK evaluate() takes (qits-1133). This transaction always writes the
              // row, and an unlocked read let it write back what it had read over a stamp evaluate()
              // committed in between: qa_announced_sha went back behind the fold and the next
              // evaluation announced preRun=DONE a second time for one sha (request b4dc3310,
              // 2026-10-10). One row, one short transaction, no HTTP inside: no lock order to keep.
              ReleaseRequest row =
                  requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
              if (row == null || !ReleaseRequestRepository.UNRELEASED.contains(row.state)) {
                return null;
              }
              Instant now = Instant.now();
              row.updatedAt = now;
              if (row.refoldOwedAt != null
                  && outcome.result() != BackingBranchMerger.Result.UNREACHABLE) {
                // AN OWED RE-FOLD IS PAID BY EVERY FOLD THAT WAS MADE (qits-1570), whatever caused
                // it: the git host read every source's head, the moved automation branch's
                // included, so whatever this fold answered — a new sha, the same one, a conflict, a
                // missing source — is the answer the owed one would have had. Only a fold that could
                // not be made at all leaves it owed, for the sweep to pay.
                LOG.infof(
                    "Release request %s: the re-fold it owed (%s) is made by this one (%s)",
                    id, row.refoldOwedReason, why);
                row.refoldOwedAt = null;
                row.refoldOwedReason = null;
              }
              if (outcome.folded() && FoldFailure.rejected(row)) {
                // THE FOLD REJECTED IT AND NOW FOLDS (qits-1221): the missing source exists again —
                // a push re-created it — or left the request. Either way the rejection's cause is
                // gone. A fold onto the sha the request already had is reopened at that fold, like
                // reconsider(): same approval, nothing new to build, armedAt stamped so a stall from
                // here is its own (qits-1694). Anything else is
                // the ordinary re-arm onto new content, which the default arm below would make for
                // any request; it is made here so the UNCHANGED arm cannot leave the row REJECTED.
                String superseded = row.mergedSha;
                row.conflictDetail = null;
                if (outcome.sha().equals(superseded)) {
                  LOG.infof(
                      "Release request %s folds again at %s (%s); the fold rejection is lifted",
                      id, shortSha(superseded), why);
                  states.move(row, ReleaseRequest.State.PENDING);
                  row.rejectingGate = null;
                  row.rejectingRunId = null;
                  row.detail = "The sources fold again (" + why + ")";
                  row.armedAt = Instant.now();
                  return null;
                }
                row.mergedSha = outcome.sha();
                rearm(row, why);
                return new Folded(
                    row.id,
                    row.qualifiedId,
                    row.projectId,
                    row.repoId,
                    row.repoName,
                    row.backingBranch(),
                    row.mergedSha,
                    superseded,
                    now,
                    effectivePriorityOf(row.id).name());
              }
              switch (outcome.result()) {
                case MISSING_SOURCE -> {
                  // A SOURCE THE GIT HOST DOES NOT HAVE (qits-1221) is not a fact about the moment:
                  // it answers the same on every knock until that ref exists again, so holding the
                  // request PENDING — what the UNREACHABLE arm below does — left it "in progress"
                  // for ever with gates still waiting (qits-projects-service-rr-261). It REJECTS,
                  // naming the fold as the cause, like a failed automation does (qits-1199). A push
                  // of the missing branch re-folds it through onBranchMoved and the fold that lands
                  // lifts the rejection (above); the sweep does not knock again. No unattended-gate
                  // ticket: the sentence names the ref, and only a push or a person can answer it.
                  // (That is the rejection past the grace; a fresh source is waited for, below.)
                  // Every branch it carries is FAILED with failure FOLD, keyed by the missing ref
                  // (qits-1725): the agent waiting on its branch hears it, once per missing ref.
                  //
                  // EXCEPT A SOURCE ADDED MOMENTS AGO (qits-1751): an agent commits, its daemon
                  // pushes seconds later, and a create made in between folded before the ref
                  // existed — rejected, a FOLD notice owed, then lifted by the push while the
                  // outbox still told the agent its branch was missing. Inside missingSourceGrace
                  // of the source's addedAt the missing ref is a push on its way: no move, no FAILED
                  // step, no rejecting gate — only the sentence, and a re-fold owed under
                  // AWAITING_PUSH that the sweep pays even over a fold in flight. The push folds it
                  // through onBranchMoved; a knock past the grace rejects as below. (Owed here,
                  // after the top of apply cleared any marker: this fold paid the old one.)
                  ReleaseRequestSource fresh = freshSourceNamed(row.id, outcome.detail(), now);
                  if (fresh != null) {
                    LOG.infof(
                        "Release request %s: %s is not on the git host yet; %s was added at %s,"
                            + " so its push is waited for (%s)",
                        row.qualifiedId, outcome.detail(), fresh.name, fresh.addedAt, why);
                    // A READY REQUEST GOES BACK TO PENDING FOR IT (qits-1852): it passed its gates
                    // at a fold that lacks this source, and payOwedRefold skips READY, so left READY
                    // the worker would ship that fold with the source named and absent. PENDING,
                    // evaluate()'s last hold keeps it there until the fold carrying the source
                    // lands. The fold is unchanged, so nothing else is re-armed: its verdict and
                    // approval still stand for the case where the re-fold lands at the same sha.
                    demoteReady(row, now);
                    row.detail =
                        "The sources could not be folded yet: "
                            + outcome.detail()
                            + " is not on the git host; waiting for its push";
                    row.refoldOwedAt = now;
                    row.refoldOwedReason = AWAITING_PUSH + outcome.detail();
                    return null;
                  }
                  states.move(row, ReleaseRequest.State.REJECTED);
                  deliveries.failed(
                      row,
                      BranchDeliveries.Failure.FOLD,
                      null,
                      FoldAttempt.ofMissingSource(outcome.detail()));
                  row.rejectingGate = FoldFailure.KIND;
                  row.rejectingRunId = null;
                  row.retryable = false;
                  row.conflictDetail = null;
                  row.detail =
                      "The sources could not be folded: "
                          + outcome.detail()
                          + " does not exist on the git host";
                  return null;
                }
                case CONFLICT -> {
                  states.move(row, ReleaseRequest.State.CONFLICTED);
                  // Keyed by the conflicting heads at their tips (qits-1725): mergedSha stays at the
                  // last fold that landed, so it cannot tell this conflict from the one before. The
                  // conflicts ride the step so only the branches they name as a head are told.
                  deliveries.conflicted(row, outcome.conflicts());
                  row.detail =
                      "The sources could not be folded ("
                          + why
                          + "): "
                          + outcome.conflicts().stream()
                              .map(BackingBranchMerger.Conflict::path)
                              .distinct()
                              .collect(Collectors.joining(", "))
                          + (attempted == null ? "" : " — " + attempted);
                  row.conflictDetail = conflictJson(target, outcome.conflicts());
                  row.retryable = false;
                  return null;
                }
                case UNREACHABLE -> {
                  // A fact about the moment, not about the request: the state is left where it was
                  // and the sweep folds again — which, for a request that already had a fold, it
                  // never did (qits-1850): the sweep re-folds only a request with no fold or one
                  // owing a re-fold, so qits-projects-service-rr-427 sat PENDING on its old fold for
                  // hours while qits-githost answered every re-fold 500, and the next evaluation
                  // overwrote this sentence with "Waiting for automations". A PENDING request with
                  // a fold now OWES the re-fold, stamped now so the sweep's knock is backed off from
                  // this attempt (unreachableRefoldBackoff), and the sentence stands until a fold
                  // lands (waiting() leaves it). Not a CONFLICTED request — a conflict is answered by
                  // a push, never a knock — nor a REJECTED one, and not one awaiting a fresh
                  // source's push (qits-1751), whose own marker the sweep already knocks for.
                  //
                  // A READY REQUEST OWES IT TOO, AND GOES BACK TO PENDING FOR IT (qits-1852). The
                  // re-fold was asked for — a join, a push — because the fold it passed its gates at
                  // lacks something; left READY (payOwedRefold skips READY) the worker shipped that
                  // fold with the joined branch named and absent. PENDING, evaluate()'s last hold
                  // keeps it there until the owed re-fold lands and re-arms it.
                  row.detail = "The sources could not be folded: " + outcome.detail();
                  if ((row.state == ReleaseRequest.State.PENDING
                          || row.state == ReleaseRequest.State.READY)
                      && row.mergedSha != null
                      && !awaitingPush(row)) {
                    demoteReady(row, now);
                    LOG.infof(
                        "Release request %s keeps its fold %s; the git host could not fold (%s): %s;"
                            + " the sweep knocks again in %s",
                        row.qualifiedId,
                        shortSha(row.mergedSha),
                        why,
                        outcome.detail(),
                        unreachableRefoldBackoff);
                    row.refoldOwedAt = now;
                    row.refoldOwedReason = FOLD_UNREACHABLE + outcome.detail();
                  }
                  return null;
                }
                case UNCHANGED -> {
                  boolean wasConflicted = row.state == ReleaseRequest.State.CONFLICTED;
                  if (!wasConflicted && !outcome.sha().equals(row.mergedSha)) {
                    // AN UNCHANGED FOLD AT A NEW SHA IS A LOST ANSWER (qits-1565). The git host
                    // answers unchanged when the TARGET's tip already is the fold, and that tip is
                    // whatever the last fold it made left there — including one whose answer never
                    // came back (the call failed UNREACHABLE after the ref had already moved). The
                    // sha recorded here is then stale, and dropping this one kept it stale for ever:
                    // nothing re-armed, and the automations were asked about a fold the branch had
                    // left, so every run they started was superseded before it began. It is a move
                    // like any other, so it is recorded and re-armed like one.
                    LOG.infof(
                        "Release request %s: the fold answers unchanged at %s but %s is recorded;"
                            + " an earlier fold's answer was evidently lost, so the branch's tip is"
                            + " recorded now (%s)",
                        id, shortSha(outcome.sha()), shortSha(row.mergedSha), why);
                    return moveOnto(row, outcome.sha(), why, now);
                  }
                  row.conflictDetail = null;
                  if (!wasConflicted) {
                    return null;
                  }
                  // The fold is possible again and the tip is the answer, but it is the SAME tip —
                  // nothing new to build. Back to PENDING against what is already there. The sha
                  // is recorded before the move: the move JOINs the CONFLICTED branches again at
                  // the fold the request is at, and that is this one (qits-1719).
                  row.mergedSha = outcome.sha();
                  states.move(row, ReleaseRequest.State.PENDING);
                  row.detail = "The conflict is resolved; the fold is unchanged";
                  if (CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null)
                      .isPresent()) {
                    // A run OF THIS REQUEST has already answered for this exact sha (qits-1266:
                    // a main build or another request's run at the same commit is no answer the
                    // gate would read, so it must not stand in for the announcement either — the
                    // request would wait for ever on a QA run nobody asked for), so evaluate() —
                    // which
                    // remerge calls the moment this returns — reads it, and announcing would ask
                    // for a second build of content already built. Same-datasource read, so it
                    // costs this transaction nothing. The QA stamp says the same thing to the
                    // pre-run's DONE announcement, which would otherwise ask for that second build.
                    row.qaAnnouncedSha = row.mergedSha;
                    return null;
                  }
                  // Nothing has EVER built this sha and nothing will: a request that went
                  // CONFLICTED on creation never armed a run, and since the vacuous settle-window
                  // pass went (2026-09-04) no verdict is no release, for ever. "Clears it and
                  // dispatches" is the promise, and this is the half of it that was missing —
                  // superseded is null because nothing moved, so no run is cancelled either.
                  return new Folded(
                      row.id,
                      row.qualifiedId,
                      row.projectId,
                      row.repoId,
                      row.repoName,
                      row.backingBranch(),
                      row.mergedSha,
                      null,
                      now,
                      effectivePriorityOf(row.id).name());
                }
                default -> {
                  if (outcome.sha().equals(row.mergedSha)) {
                    row.conflictDetail = null;
                    return null;
                  }
                  return moveOnto(row, outcome.sha(), why, now);
                }
              }
            });
  }

  /**
   * {@link #apply}'s move: the request's fold is now {@code sha}, a different one from what it
   * recorded, so the gates are re-armed onto it and the {@link Folded} carries the sha it
   * superseded. The default arm's path, and the UNCHANGED arm's when the tip it answers is not the
   * one recorded (qits-1565).
   */
  private Folded moveOnto(ReleaseRequest row, String sha, String why, Instant now) {
    String superseded = row.mergedSha;
    row.mergedSha = sha;
    row.conflictDetail = null;
    rearm(row, why);
    return new Folded(
        row.id,
        row.qualifiedId,
        row.projectId,
        row.repoId,
        row.repoName,
        row.backingBranch(),
        row.mergedSha,
        superseded,
        now,
        effectivePriorityOf(row.id).name());
  }

  /**
   * <b>A READY request whose re-fold could not be made goes back to PENDING</b> (qits-1852), the
   * one move {@link #apply} makes for an owed re-fold: the fold it passed its gates at lacks a
   * source it names, so the worker must not ship it, and {@link #execute} releases only a READY or
   * FAILED row. Nothing else is re-armed, because the fold did not move — the QA stamp, the verdict
   * and an approval still name it, so a re-fold landing at the same sha goes READY again on them —
   * and {@code armedAt} is stamped, as the fold rejection's reopen at the same sha stamps it, so a
   * stall from here is its own (qits-1694). Any other state is left as it is.
   */
  private void demoteReady(ReleaseRequest row, Instant now) {
    if (row.state != ReleaseRequest.State.READY) {
      return;
    }
    LOG.infof(
        "Release request %s was READY at %s and goes back to PENDING: its re-fold is owed",
        row.qualifiedId, shortSha(row.mergedSha));
    states.move(row, ReleaseRequest.State.PENDING);
    row.armedAt = now;
  }

  /**
   * Say why a PENDING request is still pending, <b>only when the sentence changed</b>. The sweep
   * re-evaluates every open request every 30 seconds and a request can wait for a whole pipeline,
   * so stamping {@code updatedAt} on every tick would keep re-sorting the board (which is ordered by
   * it) and write a row per request per tick for no news at all.
   *
   * <p>A request owing a re-fold "now" — the git host could not make it ({@link #FOLD_UNREACHABLE},
   * qits-1850) or a fresh source's push is awaited ({@link #AWAITING_PUSH}, qits-1852) — keeps the
   * sentence its fold's write half left: that, not the gate in front of it, is why it waits.
   */
  private static void waiting(ReleaseRequest row, String detail) {
    if (detail.equals(row.detail)) {
      return;
    }
    if (foldUnreachable(row)) {
      // THE FOLD FAILED AND IS OWED AGAIN (qits-1850): the request is held on its old fold
      // because the git host could not make the new one, and that — the apply's "The sources
      // could not be folded: …" — is what the reader needs, not the gate it waits on at a fold
      // it is about to leave. The fold that lands clears the marker and re-arms the sentence.
      return;
    }
    if (awaitingPush(row)) {
      // A FRESH SOURCE IS AWAITED, AND SAYING SO IS THE HOLD'S REASON (qits-1852): the apply's "The
      // sources could not be folded yet: … waiting for its push" is why evaluate() keeps this
      // request PENDING whatever its gates read at the old fold, so it stands for the same reason
      // the unreachable sentence does. The fold that carries the source clears the marker.
      return;
    }
    row.detail = detail;
    row.updatedAt = Instant.now();
  }

  /** The one place a request changes sha: gates invalidated, PENDING again, the window restarted. */
  private void rearm(ReleaseRequest open, String why) {
    states.move(open, ReleaseRequest.State.PENDING);
    open.detail = "Re-armed onto " + shortSha(open.mergedSha) + " (" + why + ")";
    open.version = null;
    open.retryable = false;
    // The fold moved, so a run that rejected the old one judged content this request no longer has.
    // Leaving the id would let a retry of a long-dead run answer a rejection about a different sha
    // — and the ledger's rows for the old fold are kept, so the run really can come back.
    open.rejectingRunId = null;
    open.rejectingGate = null;
    open.armedAt = Instant.now();
    open.updatedAt = open.armedAt;
  }

  /**
   * Whether a fold that just landed still has a pre-run to wait for: the automations gate holds
   * this repository and has not passed at exactly this sha. Its own short transaction (the wrapper
   * reading is a row lookup), after the refresh has had its say. A request that moved on, or settled,
   * in between is not pending here — whatever happens to it next is announced by that path.
   */
  private boolean preRunPending(Folded folded) {
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () -> {
                ReleaseRequest row = requests.findByIdOptional(folded.releaseRequestId()).orElse(null);
                return row != null
                    && row.state == ReleaseRequest.State.PENDING
                    && folded.mergedSha().equals(row.mergedSha)
                    && ((automationsApply(row.repoId) && !automationsPassed(row))
                        // Gate 3 (epic qits-897): an upstream still building holds QA too, so a
                        // fresh fold it holds is announced PENDING and qits-ci builds nothing.
                        || upstreamHold(row) != null);
              });
    } catch (RuntimeException e) {
      // Could not tell: say PENDING. The worst it costs is that qits-ci waits for the DONE the
      // evaluation is about to make, whereas a wrong DONE here would start a build of a fold an
      // automation may yet rewrite.
      LOG.warnf(e, "Could not read the pre-run of release request %s", folded.releaseRequestId());
      return true;
    }
  }

  /**
   * Fire and forget, outside every transaction and never able to fail a fold.
   *
   * @return false only when the announcer THREW — the one failure this side can see. No
   *     implementation at all is true: there is nothing to announce to and nothing a retry would
   *     change, so a caller must not take it as a reason to try again.
   */
  private boolean announce(Folded folded, String preRun) {
    if (!announcers.isResolvable()) {
      return true;
    }
    try {
      announcers
          .get()
          .onReleaseRequestChanged(
              folded.projectId(),
              folded.repoId(),
              folded.repoName(),
              folded.releaseRequestId(),
              folded.releaseRequestQualifiedId(),
              folded.backingBranch(),
              folded.mergedSha(),
              folded.changedAt(),
              folded.priority(),
              downstreamOf(folded),
              preRun);
      return true;
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not announce the change to release request %s", folded.releaseRequestId());
      return false;
    }
  }

  /**
   * A preRun=DONE announcement that threw: give the stamp back, so the next evaluation — the
   * 30-second sweep at the latest — announces it again. A COMPARE-AND-SET in its own transaction:
   * the stamp is reset to what it was before only while it still names this sha, so a newer fold's
   * stamp, or a concurrent evaluation that already re-announced and re-stamped, is never undone.
   */
  private void unstampQaAnnouncement(String requestId, String sha, String previous) {
    try {
      int reset =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      requests.update(
                          "qaAnnouncedSha = ?1 where id = ?2 and qaAnnouncedSha = ?3",
                          previous,
                          requestId,
                          sha));
      LOG.warnf(
          "Release request %s: the preRun=DONE announcement for %s failed; %s",
          requestId,
          shortSha(sha),
          reset == 1
              ? "the stamp is cleared and the next sweep announces it again"
              : "the stamp had already moved on, so nothing was cleared");
    } catch (RuntimeException e) {
      LOG.errorf(
          e,
          "Release request %s: the preRun=DONE announcement for %s failed and its stamp could not be"
              + " cleared; QA for that fold is not asked for until it re-folds",
          requestId,
          shortSha(sha));
    }
  }

  /**
   * What is built on top of this repository, for the announcement to carry — asked here rather than
   * inside the fold's transaction, beside the run cancellation and for that call's reasons: it is an
   * HTTP round trip into another context, made after the merge has already landed.
   *
   * <p><b>Null is a first-class answer and is not the same as an empty list.</b> No implementation,
   * a port that answered empty ("could not ask") and a port that threw all produce null, which the
   * event turns into an absent key — exactly the shape every announcement made before this field had
   * — and the consumer reads as "unknown". An empty list means the question was asked and this
   * repository is a leaf, which is real information and travels as such.
   *
   * <p>Its own try/catch rather than the announcement's, so a port bug costs the enrichment and never
   * the event: the announcement is the thing that makes qits-ci build the fold at all, and it must go
   * out whatever the closure lookup did.
   */
  private List<String> downstreamOf(Folded folded) {
    if (!downstreamComponents.isResolvable()) {
      return null;
    }
    try {
      List<String> closure =
          downstreamComponents
              .get()
              .downstreamOf(folded.repoId(), folded.repoName())
              .orElse(null);
      // Gate 3 reads the same answer (epic qits-897): one call serves the event and the gate.
      upstreamClosures.record(folded.repoId(), closure);
      return closure;
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not cost the announcement.
      LOG.warnf(
          e,
          "Could not read what is downstream of %s for release request %s",
          folded.repoId(),
          folded.releaseRequestId());
      return null;
    }
  }

  /** Re-fold every still-unreleased request of a repository, optionally skipping one. */
  private void remergeOpenOf(String repoId, String skipId, String why) {
    List<String> ids =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests.listUnreleasedByRepo(repoId).stream()
                        .map(row -> row.id)
                        .filter(id -> !id.equals(skipId))
                        .toList());
    ids.forEach(id -> remerge(id, why));
  }

  // ---------------------------------------------------------------------------------------------
  // The gate and the execution
  // ---------------------------------------------------------------------------------------------

  /**
   * The red run the gate would reject {@code row} on, read as the gate reads it (qits-1920): the
   * newest verdict of the request's own at its fold, when that is not a success and no newer QA run
   * of its own is building the fold again. Null otherwise — which is nearly every evaluation. It
   * decides nothing: the gate transaction reads it all again under the row lock, and only names
   * what {@link #findingsOf} found where it rejects on this same run.
   */
  private String redRunToReject(ReleaseRequest row) {
    CommitBuildStatusDto newest =
        CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null).orElse(null);
    if (newest == null || CiVerdicts.success(newest) || newest.runId() == null) {
      return null;
    }
    return pipelineRuns
            .buildingAgain(row.id, row.mergedSha, newest.runId(), newest.finishedAt())
            .isPresent()
        ? null
        : newest.runId();
  }

  /**
   * What {@code runId}'s QA reports found (qits-1920, widened by qits-1940): the outputs it found
   * stale and the operations no golden master covers, asked of qits-ci outside any transaction in
   * one read. Every non-answer is {@link CiRunLineage.RunFindings#NONE} — no port, a port that broke
   * its no-throw contract — so the rejection reads exactly as it did before.
   */
  CiRunLineage.RunFindings findingsOf(String runId) {
    if (ciRuns == null || !ciRuns.isResolvable()) {
      return CiRunLineage.RunFindings.NONE;
    }
    try {
      CiRunLineage.RunFindings findings = ciRuns.get().findings(runId);
      return findings == null ? CiRunLineage.RunFindings.NONE : findings;
    } catch (RuntimeException e) {
      LOG.warnf("Could not read what run %s's reports found; its rejection names nothing more: %s",
          runId, e.toString());
      return CiRunLineage.RunFindings.NONE;
    }
  }

  /**
   * {@link StaleOutputs#note} and {@link UncoveredOperations#note} joined with {@code ; }, either
   * alone where the other is null, and null where both are.
   */
  static String findingsNote(ReleaseRequest row, CiRunLineage.RunFindings findings) {
    String stale = StaleOutputs.note(row.projectId, row.repoName, findings.staleKinds());
    String uncovered = UncoveredOperations.note(findings.uncovered());
    if (stale == null) {
      return uncovered;
    }
    return uncovered == null ? stale : stale + "; " + uncovered;
  }

  /** Package-private so the suite can drive one evaluation without the worker or the sweep. */
  void evaluate(String id) {
    evaluate(id, null);
  }

  /**
   * Re-decide one request's gate.
   *
   * <p><b>The correlation key is the merged sha, and it is checked twice.</b> {@code verdictSha} is
   * the commit a verdict just landed for, or null when nothing in particular prompted this (the
   * sweep, a fold). A verdict naming anything other than the request's <b>current</b> {@code
   * mergedSha} settles nothing and returns here: it is an answer about a fold this request has moved
   * past, and the run that produced it was started for content nobody will accept any more. The
   * ledger rows for it are <b>kept</b> — they are the record of what was built and are read again if
   * that sha ever comes back — and this is also why a re-fold asks qits-ci to cancel the runs it
   * superseded: the gate is already safe without the cancellation, which is why the cancellation is
   * allowed to fail.
   *
   * <p>The verdicts read below are then read <em>at</em> {@code mergedSha} for the same reason, so a
   * request whose fold moved between the two reads is simply evaluated against the newer one.
   *
   * <p><b>Every gate passing is not yet READY while an earlier release is in flight</b> (qits-1471).
   * FINALIZATION is the green light, not the tag: a RELEASED, unfinalized sibling that is not red
   * ({@link #releasedSiblingsOf}) holds the request PENDING, with a detail naming that sibling, at
   * the very last step — after the pre-run, QA and approval have all been asked, so nothing about
   * the request itself is left to wait for once the sibling finishes. What releases it is the
   * sibling's tag reaching {@code main}: {@link #settleTagsOnMain} re-folds every unreleased request
   * of the repository and the fold evaluates it again, and the {@link #sweep} re-evaluates every
   * PENDING row besides. A sibling that goes red stops holding on the next evaluation, and the
   * release that follows supersedes it ({@link #supersedeRedSiblings}).
   */
  void evaluate(String id, String verdictSha) {
    // A QA VERDICT THE LEDGER NEVER HEARD (qits-3609): a QA run of this request's own that the run
    // mirror holds as finished at the current fold, with no ledger row, is recorded from the mirror
    // before the gate reads the ledger. Its own transactions, outside the row lock, never throws;
    // nearly always two indexed reads and nothing recorded. See LostVerdicts.
    lostVerdicts.recover(id);
    // A FRESH NOTE IS CONFIRMED BEFORE IT ANNOUNCES QA (qits-1249) — one status read, here and not
    // under the row lock below, because it is an HTTP round trip into qits-maintenance. Only for a
    // fold whose QA has not been announced yet; see confirmAutomationsBeforeQa.
    confirmAutomationsBeforeQa(id, verdictSha);
    // THE RELEASES THIS REQUEST WAITS BEHIND (qits-1471), read before the gate transaction opens and
    // never under its row lock: whether a sibling's deployment failed is an HTTP read into
    // qits-deployments. Only for a PENDING request with a fold, which is the only one the gate below
    // can move to READY; for every other row it is one indexed read and nothing more.
    // The same read names the red run the gate below would reject on, if any (qits-1920): what that
    // run found stale is an HTTP read into qits-ci, so it is asked here, and the gate transaction
    // only appends what came back — and only where it rejects on that very run.
    String[] gated =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests
                        .findByIdOptional(id)
                        .filter(row -> row.state == ReleaseRequest.State.PENDING)
                        .filter(row -> row.mergedSha != null)
                        .filter(row -> row.queuedBehind == null)
                        .map(
                            row ->
                                new String[] {
                                  row.repoId,
                                  verdictSha == null || verdictSha.equals(row.mergedSha)
                                      ? redRunToReject(row)
                                      : null
                                })
                        .orElse(null));
    String gatedRepo = gated == null ? null : gated[0];
    String redRunRead = gated == null ? null : gated[1];
    CiRunLineage.RunFindings findings =
        redRunRead == null ? CiRunLineage.RunFindings.NONE : findingsOf(redRunRead);
    List<ReleasedSibling> releasesInFlight =
        gatedRepo == null ? List.of() : inFlightReleasesOf(gatedRepo, id);
    // Filled INSIDE the gate transaction and acted on outside it: a ticket write is another module's
    // database and belongs nowhere near the transaction that decides a gate. Null on every
    // evaluation that does not reject an unattended request, which is nearly all of them.
    AtomicReference<UnattendedGateTickets.Rejection> unattended = new AtomicReference<>();
    // Carried out of the transaction the same way and for the same reason: the answer to "was it the
    // automations gate that held this?" is decided inside, and what it triggers is an HTTP round trip
    // into qits-maintenance that belongs nowhere near the transaction that decided a gate.
    AtomicReference<Boolean> automationsHeld = new AtomicReference<>(false);
    // The fold whose pre-run this evaluation found done for the first time, carried out to be
    // announced preRun=DONE after the commit that stamped qa_announced_sha; null on nearly every pass.
    AtomicReference<Folded> qaAnnouncement = new AtomicReference<>();
    // What the stamp held before this evaluation moved it, so a failed publish can give it back.
    AtomicReference<String> previousQaStamp = new AtomicReference<>();
    // The estate wrapper's empty fold this evaluation withdrew (qits-1273), carried out so that the
    // withdrawal's side effects run after the commit; null on nearly every pass.
    AtomicReference<EmptyWrapperWithdrawal> emptyWrapper = new AtomicReference<>();
    // Whether this evaluation REJECTED the request — with READY, a move its downstream requests'
    // gate 3 reads (epic qits-897), so they are evaluated again after the commit.
    AtomicReference<Boolean> rejected = new AtomicReference<>(false);
    // Whether the request owed a re-fold when this evaluation began (qits-1570): an evaluation is
    // what ends a fold's flight — a red verdict, a decline — so it is also what
    // pays the re-fold an automation's commit was kept waiting for, after its commit.
    AtomicReference<Boolean> owedRefold = new AtomicReference<>(false);
    boolean ready =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // UNDER A ROW LOCK, and that is what keeps a red gate to one ticket. A verdict
                  // is heard on the bus and again by the sweep, and two evaluations of one PENDING
                  // request used to both read PENDING, both reject and both file — two tickets for
                  // one failure, each remembering itself as the dedupe key. With the lock the second
                  // waits for the first to commit and then reads REJECTED, which is not PENDING, so
                  // it returns here without building a second Rejection.
                  ReleaseRequest row =
                      requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
                  if (row == null || row.state != ReleaseRequest.State.PENDING) {
                    return false;
                  }
                  if (row.queuedBehind != null) {
                    // A QUEUED REQUEST RUNS NO GATE (epic qits-1580): it waits for the active
                    // request ahead of it, and its activation folds and evaluates it.
                    return false;
                  }
                  if (row.mergedSha == null) {
                    // Nothing has been folded yet: there is no content to have an opinion about.
                    return false;
                  }
                  owedRefold.set(row.refoldOwedAt != null);
                  if (verdictSha != null && !verdictSha.equals(row.mergedSha)) {
                    LOG.debugf(
                        "Release request %s ignores a verdict for %s; it is gating %s now",
                        id, shortSha(verdictSha), shortSha(row.mergedSha));
                    return false;
                  }
                  // A RE-FOLD LEAVES THE OLD FOLD'S REQUIREMENTS BEHIND (epic qits-1038): every one
                  // announced at another fold of this request and not yet void is announced VOID,
                  // once, after this transaction commits.
                  approvalNotices.voidLeftBehind(row);
                  // THE PRE-RUN, AND IT IS ASKED FIRST (qits-1133). Every release-request automation
                  // that applies to this repository (dependency bumps, estate pins, the entity
                  // diagram, screenshot baselines, …) has to be fresh for THIS fold; the ledger holds
                  // a POSITIVE record that it is, and no record is a hold. A person's waiver of this
                  // exact fold is the one other way through. It comes before the build gate because
                  // QA is not even asked for until it passes: a fold an automation is about to
                  // rewrite is not worth building, so qits-ci is told preRun=PENDING and builds
                  // nothing, and a verdict at a sha whose pre-run is not done answers a run that, as
                  // far as this request is concerned, does not exist. It comes before the approval
                  // gate for the reason it always did — a person approves a specific fold, and asking
                  // them to sign off content an automation is about to rewrite would invalidate their
                  // answer the moment the commit lands. A FAILED automation with nothing at the fold
                  // still in flight REJECTS (qits-1199), like a red CI run: a push re-arms it, a
                  // re-run that comes back fresh or a waiver reopens it at this fold. The note is
                  // NOT forgotten — the gate and the automations rows read their FAILED off it — and
                  // the unattended-gate ticket is filed as for a red CI run (qits-1561): a robot's
                  // request a failed automation stopped has nobody watching it either.
                  if (automationsApply(row.repoId) && !automationsPassed(row)) {
                    if (automationsFailedAndSettled(row)) {
                      states.move(row, ReleaseRequest.State.REJECTED);
                      rejected.set(true);
                      row.rejectingGate = AutomationsGate.KIND;
                      row.rejectingRunId = null;
                      row.detail = automationDetail(row);
                      if (isUnattended(row) && row.projectId != null) {
                        unattended.set(
                            new UnattendedGateTickets.Rejection(
                                row.id,
                                row.qualifiedId,
                                row.projectId,
                                row.repoId,
                                row.repoName,
                                sources.listByRequest(row.id).stream().map(s -> s.name).toList(),
                                row.mergedSha,
                                newestAutomationRun(row),
                                "FAILED",
                                row.detail,
                                AutomationsGate.KIND,
                                participants.principalsOf(row.id),
                                row.gateTicketId));
                      }
                      row.updatedAt = Instant.now();
                      deliveries.failed(
                          row, BranchDeliveries.Failure.AUTOMATION, newestAutomationRun(row));
                      return false;
                    }
                    waiting(row, automationDetail(row));
                    automationsHeld.set(true);
                    return false;
                  }
                  // THE ESTATE WRAPPER'S EMPTY FOLD, asked before QA is (qits-1273). The pre-run has
                  // passed, so the estate pins are fresh at this fold; a fold that still adds nothing
                  // to main is main's own head, already tagged and built, and QA would build it again
                  // and a release would tag it twice (qits-qits-rr-146, rr-148). While a member
                  // release of the project is in flight the request is the vessel its pins land on,
                  // so it is HELD; with none in flight it carries nothing and is WITHDRAWN. A fold
                  // that cannot be read is not known to be empty and goes on as before. Ordinary
                  // repositories keep qits-760: an empty fold is held for a person further down.
                  if (approvalPolicy.isEstateWrapper(row.repoId)
                      && approvalPolicy.knownToAddNothingToMain(row.repoId, row.mergedSha)) {
                    List<String> inFlight = membersInFlight(row);
                    if (!inFlight.isEmpty()) {
                      waiting(
                          row,
                          "The fold adds nothing to main; waiting for member releases "
                              + String.join(", ", inFlight));
                      return false;
                    }
                    states.move(row, ReleaseRequest.State.WITHDRAWN);
                    // The detail BEFORE the branches step WITHDRAWN: the ledger's listeners read it
                    // in this transaction to tell an empty withdrawal from any other, and only
                    // this one closes the tickets whose wrapper branches it carried (qits-150).
                    row.detail = EMPTY_WRAPPER_WITHDRAWN;
                    deliveries.withdrawn(row);
                    row.retryable = false;
                    row.updatedAt = Instant.now();
                    LOG.infof(
                        "Release request %s withdrawn: its fold %s adds nothing to main and no"
                            + " member release is in flight",
                        row.id, shortSha(row.mergedSha));
                    Set<String> named = new LinkedHashSet<>();
                    sources.listByRequest(row.id).forEach(source -> named.add(source.name));
                    named.remove(mainOf(row.repoId));
                    emptyWrapper.set(
                        new EmptyWrapperWithdrawal(
                            row.id, row.repoId, row.repoName, row.gateTicketId, List.copyOf(named)));
                    return false;
                  }
                  // GATE 3, AN UPSTREAM STILL RELEASING (epic qits-897), asked once the pre-run has
                  // passed and before QA is: while a request upstream of this one is building — a QA
                  // run going at its fold, READY, or publishing — this fold is not announced DONE, so
                  // qits-ci builds nothing for it. Held PENDING with the upstream named; the
                  // upstream moving re-evaluates this request (DownstreamReevaluation) and the sweep
                  // re-asks besides.
                  // NO MORE INTERRUPT (qits-3008). A fold ALREADY announced DONE keeps its QA run
                  // however many upstreams start building after it was asked for. The interrupt
                  // (qits-909) cancelled that run with HELD_BY_PRE_RUN_GATE so the fold would be
                  // built once, against the upstream about to release — but that release can no
                  // longer change a fold in flight: qits-maintenance does not re-plan the bump of a
                  // request whose QA runs (qits-3008), and an automation branch moving during QA is
                  // owed, never made, and forgiven at READY (qits-1570). So the cancel bought
                  // nothing and cost a run that was nearly done (qits-workspaces-service-rr-399:
                  // 38 minutes in, all unit tests green). The upstream's bump goes to the next
                  // request. Such a fold goes on to the CI gate and waits for its run's verdict,
                  // which is also how the request's read draws it (gateView reads a hold only on a
                  // fold not announced).
                  // HELD ONLY BY ITS INTERRUPTERS (qits-1872), for folds interrupted before this
                  // change: the interrupt recorded, beside its stamp, the upstream requests that held
                  // at that moment, and until the fold is announced again only those hold it —
                  // upstreamHold reads the rule from the gate, so the read, preRunPending and this
                  // arm agree. Once none of its interrupters holds, the stamp arm below announces
                  // DONE at the same sha. A row interrupted before that column existed names nobody
                  // and is not held at all.
                  UpstreamHold upstreamHeld = upstreamHold(row);
                  if (upstreamHeld != null && row.mergedSha.equals(row.qaAnnouncedSha)) {
                    LOG.debugf(
                        "Release request %s: QA for %s was asked for already; it keeps running"
                            + " although an upstream is building (%s)",
                        row.id, shortSha(row.mergedSha), upstreamHeld.detail());
                  } else if (upstreamHeld != null) {
                    waiting(row, upstreamHeld.detail());
                    return false;
                  }
                  // THE PRE-RUN IS DONE AT THIS FOLD, so its QA may start — announced preRun=DONE AT
                  // MOST ONCE PER SHA. The stamp is written here, under the row lock and in the
                  // transaction that decided it, and the event is published after the commit: a sweep,
                  // a verdict and a waiver racing each other serialise on the lock and only the first
                  // finds the column behind mergedSha. A restart forgets the ledger and not this
                  // column, so it neither double-announces nor forgets to announce. (The window
                  // left is a process dying between this commit and the publish — or the bus
                  // swallowing a publish it could neither deliver nor write to its outbox, which
                  // QitsEventBus logs and does not throw — and it loses that announcement rather
                  // than duplicating it, the direction the at-most-once rule chooses; a push or a
                  // re-run re-folds and announces again.) A publish that
                  // THROWS is not that window: the stamp is given back by compare-and-set after it,
                  // and the next sweep announces again — see unstampQaAnnouncement.
                  if (!row.mergedSha.equals(row.qaAnnouncedSha)) {
                    previousQaStamp.set(row.qaAnnouncedSha);
                    row.qaAnnouncedSha = row.mergedSha;
                    row.qaAnnouncedAt = Instant.now();
                    qaAnnouncement.set(
                        new Folded(
                            row.id,
                            row.qualifiedId,
                            row.projectId,
                            row.repoId,
                            row.repoName,
                            row.backingBranch(),
                            row.mergedSha,
                            null,
                            // NOW, not row.armedAt: this announces the pre-run passing, which can
                            // be minutes after the fold. An event stamped with the fold's time
                            // lands below a consumer's catch-up watermark and is never swept
                            // (qits-1177).
                            Instant.now(),
                            effectivePriorityOf(row.id).name()));
                  }
                  // THE GATE SET, and everything below is a member of it. Read from the repository's
                  // main through the git host — one call, throttled per repository, and in this
                  // transaction for ActiveBuilds' own reason one arm down: it is a read that decides
                  // the gate and has nothing to write.
                  // The fold may add the CI gate (qits-3130): qits-ci composes QA from the fold.
                  ReleaseGates.GateSet gateSet = gates.resolveForFold(row.repoId, row.mergedSha);
                  if (!gateSet.known()) {
                    // NOT releasable and NOT rejected: nothing refused this request, this service
                    // could not find out what its rules are. Releasing here would ship something
                    // nobody gated, and rejecting would blame the request for an outage.
                    waiting(row, gateSet.detail());
                    return false;
                  }
                  // THE CI GATE'S EVIDENCE: this request's own runs at this fold, and the NEWEST of
                  // them is the answer (qits-1266) — CiVerdicts, the same reading the gate's display
                  // makes, so the two cannot disagree. A main build or another request's automation
                  // on the same commit neither rejects this request nor vouches for it, and a newer
                  // green of its own replaces an older red (and the reverse). No released tag is
                  // passed: before the tag only QA runs on the backing branch can be its own.
                  // A RED OF ITS OWN REJECTS WHATEVER THE GATE SET SAYS (qits-3130). Its newest own
                  // run is read even where no CI gate is configured: a QA run qits-ci composed for
                  // this very fold that came back red is a verdict about it, and no reading of the
                  // configuration may wave it through. Only the VOUCH below needs the CI gate.
                  CommitBuildStatusDto newest =
                      CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null)
                          .orElse(null);
                  CommitBuildStatusDto red =
                      newest != null && !CiVerdicts.success(newest) ? newest : null;
                  // A RED THAT IS BEING ANSWERED IS HELD, NOT ACTED ON (qits-1731). A newer QA run
                  // of this request's own, queued or running at this very fold — a `qits ci retry`
                  // of the red, a phase rerun — is about to replace the red as the newest own
                  // verdict, so rejecting now would only be taken back by that verdict. This is what
                  // keeps the sweep from re-rejecting a request onOwnRunStarted reopened on a red
                  // ledger row that still stands; the run's verdict decides it through onVerdict, and
                  // a run cancelled with nothing after it lifts the hold with its terminal frame.
                  ReleasePipelineRun buildingAgain =
                      red == null
                          ? null
                          : pipelineRuns
                              .buildingAgain(row.id, row.mergedSha, red.runId(), red.finishedAt())
                              .orElse(null);
                  if (buildingAgain != null) {
                    waiting(row, buildingAgainDetail(buildingAgain.runId));
                    return false;
                  }
                  if (red != null) {
                    states.move(row, ReleaseRequest.State.REJECTED);
                    rejected.set(true);
                    // The run is recorded as a KEY beside the sentence, not only inside it: a retry
                    // of exactly this run is what may take the rejection back, and reading an id
                    // back out of prose is a parser standing in for a column. See
                    // ReleaseRequest.rejectingRunId, and note the decline arm below deliberately
                    // leaves it null — that is the whole discrimination.
                    row.rejectingRunId = red.runId();
                    row.rejectingGate = null;
                    // What the run's reports found, read before this transaction (qits-1920), and
                    // only where it was read for this very run: the request's detail, its gate
                    // ticket and the branch's fyi all name the stale kinds and how to regenerate
                    // them, and the operations no golden master covers (qits-1940).
                    String staleNote =
                        redRunRead != null && redRunRead.equals(red.runId())
                            ? findingsNote(row, findings)
                            : null;
                    deliveries.failed(row, BranchDeliveries.Failure.CI, red.runId(), null, staleNote);
                    row.detail =
                        "Run "
                            + red.runId()
                            + " finished "
                            + red.status()
                            + " for "
                            + row.mergedSha
                            + (staleNote == null ? "" : "; " + staleNote);
                    row.updatedAt = Instant.now();
                    if (isUnattended(row) && row.projectId != null) {
                      unattended.set(
                          new UnattendedGateTickets.Rejection(
                              row.id,
                              row.qualifiedId,
                              row.projectId,
                              row.repoId,
                              row.repoName,
                              sources.listByRequest(row.id).stream().map(s -> s.name).toList(),
                              row.mergedSha,
                              red.runId(),
                              red.status(),
                              row.detail,
                              null,
                              participants.principalsOf(row.id),
                              row.gateTicketId));
                    }
                    return false;
                  }
                  if (gateSet.requires(ReleaseGates.Kind.CI)) {
                    boolean vouched = CiVerdicts.success(newest);
                    if (!vouched) {
                      // THE CI GATE. Nothing has vouched for this fold, so it does not pass — not
                      // after a window, not because CI looks idle, not ever until a run says
                      // SUCCESS for this exact commit. The sweep asks again; a repository that
                      // declares a pipeline and whose pipeline never materializes stays PENDING,
                      // which is the correct answer and not a stall. A repository that declares
                      // NONE is not here at all — no verdict is coming for it and holding it for
                      // one is the wait this epic removed.
                      // ...but a fold that QA was asked for and NOTHING ever built is asked for again
                      // (qits-3184): no verdict of its own, announced longer ago than
                      // qa-reannounce-after, and nothing queued or running in qits-ci. It never
                      // passes the gate — only the run it starts can do that.
                      if (newest == null && qaAnnouncement.get() == null) {
                        Folded again = reannouncement(row);
                        if (again != null) {
                          qaAnnouncement.set(again);
                        }
                      }
                      waiting(row, "Waiting for a CI verdict for " + shortSha(row.mergedSha));
                      return false;
                    }
                    ActiveBuilds probe = activeBuilds.isResolvable() ? activeBuilds.get() : null;
                    Optional<Integer> asked =
                        probe == null
                            ? Optional.empty()
                            : probe.activeFor(row.repoId, row.mergedSha);
                    Integer active = asked == null ? null : asked.orElse(null);
                    if (active != null && active > 0) {
                      // Vouched, but qits-ci still has runs on this very fold: a second pipeline
                      // can still come back red. It narrows the CI gate and never satisfies one,
                      // which is why it is inside this arm: a repository with no CI gate has
                      // nothing for a probe to narrow.
                      waiting(
                          row,
                          active + " CI run(s) are still in flight for " + shortSha(row.mergedSha));
                      return false;
                    }
                    if (active == null && probe != null && probe.configured()) {
                      // A PROBE THAT IS THERE AND COULD NOT ANSWER HOLDS (qits-760). The vouch
                      // above used to be any green run ever recorded at this sha — on a fold that
                      // reproduces an already-released commit, the PREVIOUS release's publish run,
                      // days old. Since qits-1266 it is a run of this request's own, but a second
                      // run of its own may still be building, and the probe is what sees it.
                      // Measured 2026-10-07:
                      // qits-ci restarted for its own deploy, the probe failed for the seconds it
                      // was down, the sweep read that as "nothing in flight", and qits-edge-service
                      // 44385ca2 released at 18:55:12 on a four-day-old publish verdict while its
                      // QA run 42f7e30c was mid-step; the run was re-run on qits-ci's boot against
                      // the backing branch the release had just deleted and came back FAILED,
                      // leaving a published, deployed request behind a red CI gate. Unconfigured
                      // (no ci-url on this tier) still does not hold — nothing will ever answer
                      // there — but an outage is a fact about the moment, and the sweep asks again.
                      waiting(
                          row,
                          "Could not ask qits-ci whether runs are still in flight for "
                              + shortSha(row.mergedSha));
                      return false;
                    }
                  }
                  // THE APPROVAL GATE, asked last and STANDING ALONE. Last is a convenience and not
                  // an order: a red verdict has already rejected, so nobody is asked to sign off a
                  // fold CI has failed. What it no longer sits BEHIND is a build — a repository
                  // with no CI gate arrives here having waited on nothing, which is the whole point
                  // of a set. Same transaction, same thread — this is two reads of tables this
                  // service owns, and approving is itself a re-evaluation trigger, so a door that
                  // records a decision calls evaluate() after its write and the request settles
                  // here on the next pass.
                  // THE REQUIREMENTS (epic qits-1038): the fold is held while any of them is open,
                  // and rejected by a decline from an approver who qualified for one. Reaching here
                  // is what OPENS them on the bus — the automations have passed, so the fold is
                  // final — and each state is announced once, after this transaction commits.
                  List<ApprovalRequirement> requirements = approvalPolicy.requirementsFor(row);
                  if (!requirements.isEmpty()) {
                    ApprovalStanding standing =
                        ApprovalStanding.of(
                            requirements,
                            approvals.atFold(row.id, row.mergedSha),
                            Set.copyOf(ApprovalNotices.authorsOf(sources.listByRequest(row.id))),
                            approvalRoles::rolesOf);
                    approvalNotices.reconcile(row, requirements, standing, true);
                    ReleaseRequestApproval declined = standing.decline();
                    if (declined != null) {
                      states.move(row, ReleaseRequest.State.REJECTED);
                      rejected.set(true);
                      // NO rejecting run, and the null is load-bearing rather than incidental: it
                      // is what stops a CI verdict from ever undoing a person's no. A decline is
                      // answered by a push or by the same approver changing their mind, and no run
                      // that could be retried had anything to do with it.
                      row.rejectingRunId = null;
                      row.rejectingGate = null;
                      row.detail = declinedDetail(declined);
                      row.updatedAt = Instant.now();
                      // NO unattended-gate ticket, and that is the whole difference from a red
                      // build: somebody just said no, so somebody is demonstrably watching.
                      return false;
                    }
                    if (!standing.open().isEmpty()) {
                      // No approval at THIS fold satisfies them. A decision about a superseded one
                      // is the same answer: the re-arm carries the invalidation.
                      waiting(row, waitingForApproval(row.mergedSha, standing.open()));
                      return false;
                    }
                    // Every requirement satisfied: fall through, exactly as a green verdict does.
                  }
                  // THE RELEASE IN FLIGHT, asked after EVERY gate and standing in front of READY
                  // alone (qits-1471). An earlier release of this repository that is still
                  // publishing or deploying has not finalized, and finalization — not the tag — is
                  // the green light: releasing past it used to obsolete it, so it never reached main.
                  // Held PENDING with the sibling named; its tag reaching main re-folds and
                  // re-evaluates this request (settleTagsOnMain), and the sweep re-asks besides. A
                  // red sibling is not in the list: it holds nothing, and the release supersedes it.
                  if (!releasesInFlight.isEmpty()) {
                    waiting(row, waitingFor(releasesInFlight));
                    return false;
                  }
                  // THE FOLD LACKS A SOURCE IT NAMES, AND THAT HOLDS IT LAST (qits-1852). Every gate
                  // above judged the fold the request HAS, and a request owing a re-fold "now" knows
                  // that fold is not the one it asks for: the git host could not make the newer one
                  // (FOLD_UNREACHABLE, qits-1850 — a branch joined while it answered 500) or a fresh
                  // source is not on it yet (AWAITING_PUSH, qits-1751). Going READY here released
                  // the old fold with the joined branch named on the release and absent from the
                  // tag. So it stays PENDING on the sentence its fold's write half left (waiting()
                  // keeps it), and the re-fold the sweep pays — or the push, or any fold that lands
                  // — re-arms it onto a fold that carries the source, gated afresh. An automation's
                  // owed re-fold (qits-1570) is not one of these and is still forgiven below.
                  if (awaitingPush(row) || foldUnreachable(row)) {
                    waiting(row, owedRefoldDetail(row));
                    return false;
                  }
                  states.move(row, ReleaseRequest.State.READY);
                  row.detail = null;
                  if (row.refoldOwedAt != null) {
                    // THE OWED RE-FOLD IS FORGIVEN, NOT PAID (qits-1570), and only an automation's
                    // reaches here (qits-1852): a re-fold owed because the git host could not make
                    // it, or because a fresh source's push is awaited, held the request just above.
                    // What is left is the automation branch that moved while the fold was in
                    // flight: the release ships the fold that was gated and approved, and whatever
                    // the automation branch moved to after it is not lost — the release finds its
                    // head outside the tagged fold and hands the branch on to the next request
                    // (movedPastTheTag, qits-3592), since a dependency bump is a one-shot commit
                    // nothing re-plans. Re-folding now would throw away exactly what this request
                    // waited for.
                    LOG.infof(
                        "Release request %s goes READY at %s; the re-fold it owed (%s) is dropped",
                        row.qualifiedId, shortSha(row.mergedSha), row.refoldOwedReason);
                    row.refoldOwedAt = null;
                    row.refoldOwedReason = null;
                  }
                  // Every gate passed, so whatever run once rejected this fold is history: the
                  // column is cleared wherever the request leaves REJECTED, and this is one of the
                  // three places it does.
                  row.rejectingRunId = null;
                  row.rejectingGate = null;
                  row.updatedAt = Instant.now();
                  return true;
                });
    if (emptyWrapper.get() != null) {
      withdrawnEmpty(emptyWrapper.get());
      activateQueuedBehind(id);
    }
    Folded done = qaAnnouncement.get();
    if (done != null && !announce(done, ReleaseRequestAnnouncer.PRE_RUN_DONE)) {
      unstampQaAnnouncement(done.releaseRequestId(), done.mergedSha(), previousQaStamp.get());
    }
    if (unattended.get() != null) {
      fileUnattendedGateTicket(unattended.get());
    }
    if (Boolean.TRUE.equals(automationsHeld.get())) {
      // THE RETRY AND THE RE-READ, and they are the whole of what makes a qits-maintenance outage
      // self-healing and a red automation run visible. A request whose ask could not be made asks
      // again; one waiting on a run re-reads where it stands, so a run that went red is learned
      // rather than waited out. That is the existing thirty-second sweep doing it — no new schedule,
      // no new mechanism, and nothing to remember to start after a restart, since a restart empties
      // the ledger and every open request comes back through this line.
      refreshAutomations(id, null);
    }
    if (ready || Boolean.TRUE.equals(rejected.get())) {
      // Gate 3's trigger (epic qits-897): a request that went READY is building, one that went
      // REJECTED is not, and its downstream requests read both. Best effort, after the commit.
      downstreamReevaluation.upstreamMoved(id);
    }
    if (ready) {
      enqueueExecution(id);
    } else if (Boolean.TRUE.equals(owedRefold.get())) {
      // THE OWED RE-FOLD (qits-1570), paid where this evaluation ended the flight it was deferred
      // for — rejected on a red verdict or a decline, or QA un-announced by gate 3's interrupt
      // (whose cancel above has already gone out). Still in flight, it waits; payOwedRefold asks.
      payOwedRefold(id);
    }
  }

  /**
   * Gate 3's hold (epic qits-897): where it holds this fold, the gate's detail and the ids of the
   * upstream requests holding it; else null. Asked on a deciding path, so a closure not on record
   * may be asked for ({@code mayAsk=true}).
   *
   * <p>Only a fold not yet answered is held: PENDING, no QA verdict of its own at the fold, outside
   * the estate wrapper — whether or not it was already announced {@code preRun=DONE}. An announced
   * one keeps its QA run, which {@link #evaluate} tells apart by the stamp (qits-3008: there is no
   * interrupt any more); one interrupted before that and not announced again is held only by the
   * upstreams that interrupted it (qits-1872), the rule {@link UpstreamInFlightGate#answer(List, ReleaseRequest)} reports.
   * UNKNOWN never holds, and neither does a failure to read: the gate postpones, it never protects
   * content.
   */
  private UpstreamHold upstreamHold(ReleaseRequest row) {
    if (row.state != ReleaseRequest.State.PENDING || row.mergedSha == null) {
      return null;
    }
    try {
      if (approvalPolicy.isEstateWrapper(row.repoId)
          || CiVerdicts.newestOwn(ledger.verdictsOf(row.repoId, row.mergedSha), row, null)
              .isPresent()) {
        return null;
      }
      List<GateSubject.Upstream> upstream = upstreamRequests.activeFor(row, true);
      GateEvaluation said = UpstreamInFlightGate.answer(upstream, row);
      return UpstreamInFlightGate.holds(said)
          ? new UpstreamHold(said.detail(), UpstreamInFlightGate.holdingIds(upstream))
          : null;
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not read what is upstream of release request %s; not holding it", row.id);
      return null;
    }
  }

  /**
   * Gate 3 holding a fold: its detail, and the ids of the upstream requests holding it — what the
   * interrupt records (qits-1872).
   */
  private record UpstreamHold(String detail, List<String> holding) {}

  /** The detail of an estate wrapper's request withdrawn for carrying nothing (qits-1273). */
  public static final String EMPTY_WRAPPER_WITHDRAWN =
      "Withdrawn: the fold adds nothing to main and the estate pins are fresh";

  /**
   * What stands in for a version when the sources of a request withdrawn for carrying nothing are
   * handed to cleanup: there is no release, so no sha either, and the far side's history reads
   * "nothing left to release (withdrawn)".
   */
  static final String WITHDRAWN_NOTHING_TO_RELEASE = "withdrawn";

  /**
   * How long a member's finalization still counts as in flight for the estate wrapper's empty-fold
   * hold. A member's finalize moves its {@code main}, and only then does qits-maintenance re-plan the
   * open wrapper requests' estate pins ({@code UpstreamReplan}); until that re-plan reaches the
   * ledger, the wrapper's pre-run still reads FRESH at a fold that is about to get the member's pin.
   * Withdrawing in that window would drop the vessel the pin was coming to.
   */
  static final java.time.Duration MEMBER_FINALIZED_GRACE = java.time.Duration.ofMinutes(10);

  /** An estate wrapper's request withdrawn inside {@link #evaluate} for carrying nothing. */
  private record EmptyWrapperWithdrawal(
      String id, String repoId, String repoName, String gateTicketId, List<String> namedSources) {}

  /**
   * The member releases an estate wrapper's request may still be the vessel for, by qualified id:
   * every request of the same project in another repository that is {@link
   * ReleaseRequestRepository#OPEN open} (RELEASED included — its tag has still to reach {@code
   * main}), then any that finalized within {@link #MEMBER_FINALIZED_GRACE}. Inside the caller's
   * transaction. A request with no project has no members.
   */
  private List<String> membersInFlight(ReleaseRequest row) {
    if (row.projectId == null) {
      return List.of();
    }
    List<String> inFlight = new ArrayList<>(openElsewhere(row.projectId, row.repoId));
    requests
        .listFinalizedElsewhereSince(
            row.projectId, row.repoId, Instant.now().minus(MEMBER_FINALIZED_GRACE))
        .forEach(member -> inFlight.add(member.qualifiedId + " (finalized, pins re-planning)"));
    return inFlight;
  }

  private List<String> openElsewhere(String projectId, String repoId) {
    return requests.listByProject(projectId, ReleaseRequestRepository.OPEN).stream()
        .filter(open -> !open.repoId.equals(repoId))
        .map(open -> open.qualifiedId)
        .toList();
  }

  /**
   * {@link #withdraw}'s side effects for a request {@link #evaluate} withdrew for carrying nothing,
   * after the commit — and what a release would have done for its sources: they are handed to
   * cleanup, because no release will ever mark the agents on them OBSOLETE now. Each call out is
   * best effort and none of them can undo the withdrawal.
   */
  private void withdrawnEmpty(EmptyWrapperWithdrawal withdrawn) {
    automationLedger.forget(withdrawn.id());
    cancel(withdrawn.repoId(), withdrawn.id(), "was withdrawn: its fold adds nothing to main");
    closeGateTicket(
        withdrawn.id(),
        withdrawn.gateTicketId(),
        withdrawn.repoName(),
        UnattendedGateTickets.Ending.WITHDRAWN,
        EMPTY_WRAPPER_WITHDRAWN);
    if (!releasedBranchWorkspaces.isResolvable()) {
      return;
    }
    try {
      ReleasedBranchWorkspaces workspaces = releasedBranchWorkspaces.get();
      for (String branch : withdrawn.namedSources()) {
        workspaces.branchReleased(withdrawn.repoId(), branch, WITHDRAWN_NOTHING_TO_RELEASE, null);
      }
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not touch the withdrawal.
      LOG.warnf(
          e, "Could not hand the sources of withdrawn request %s to cleanup", withdrawn.id());
    }
  }

  /**
   * <b>Confirm a FRESH pre-run with one status read before QA is announced at its fold</b>
   * (qits-1249) — {@link AutomationRefresh#confirm}, asked only where the evaluation that follows
   * would stamp {@code qa_announced_sha} on the strength of that note.
   *
   * <p>The pre-run is decided over two sweeps: the one that holds re-reads a PENDING note at its
   * tail and records it FRESH, and the next one passes the gate on it, up to thirty seconds later. In
   * between, qits-maintenance can open a new run of an automation at the same fold — an upstream
   * re-plan when a dependency releases — and a FRESH note was never asked about again, so QA was
   * announced and then cancelled seconds later when that automation's commit joined. The far side's
   * status read lists the kind REQUESTED or RUNNING once the run exists; this is the asking.
   *
   * <p><b>Who pays for it</b>: a PENDING, folded request the automations gate holds, whose note is
   * FRESH at exactly {@code mergedSha}, with no waiver of that fold (a person's waiver passes the
   * gate whatever the automations say, so a read would decide nothing) and whose {@code
   * qa_announced_sha} is behind the fold. Once QA is announced at the fold this asks nothing, so a
   * request in QA or waiting on its approval costs no more than it did. A verdict about another
   * fold asks nothing either: the evaluation returns on it without reading the gate.
   *
   * <p>The facts are read in a short transaction of their own and the read is made outside every
   * transaction, never under the evaluation's row lock. Never throws: a failure is a WARN and the
   * evaluation goes on as it did before qits-1249, on the note as recorded.
   */
  private void confirmAutomationsBeforeQa(String id, String verdictSha) {
    try {
      boolean unannouncedFresh =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    ReleaseRequest row = requests.findByIdOptional(id).orElse(null);
                    return row != null
                        && row.state == ReleaseRequest.State.PENDING
                        && row.mergedSha != null
                        && (verdictSha == null || verdictSha.equals(row.mergedSha))
                        && !row.mergedSha.equals(row.qaAnnouncedSha)
                        && automationLedger.fresh(row.id, row.mergedSha)
                        && waivers.latestFor(row.id, row.mergedSha).isEmpty()
                        && automationsApply(row.repoId);
                  });
      if (unannouncedFresh) {
        automationRefresh.confirm(id);
      }
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Release request %s: could not confirm its automations before QA; evaluating on the note"
              + " as recorded",
          id);
    }
  }

  /**
   * The run a branch's AUTOMATION failure names (qits-1719): the newest run of the newest failed
   * automation in the note for {@code row}'s fold, as {@link #automationDetail} reads that note —
   * or of any automation there when no failed one names a run. Null without a note at the fold.
   */
  private String newestAutomationRun(ReleaseRequest row) {
    AutomationLedger.Note note =
        automationLedger
            .noteFor(row.id)
            .filter(held -> row.mergedSha != null && row.mergedSha.equals(held.foldSha()))
            .orElse(null);
    if (note == null) {
      return null;
    }
    String failed = null;
    String any = null;
    for (AutomationLedger.Automation automation : note.automations()) {
      String run = automation.newestRunId();
      if (run == null) {
        continue;
      }
      any = run;
      if ("FAILED".equals(automation.state())) {
        failed = run;
      }
    }
    return failed != null ? failed : any;
  }

  /**
   * What a request held by the automations gate says about itself — and it distinguishes the cases
   * the ledger can tell apart, because they are different sentences to whoever is reading.
   *
   * <p>A pending note is the platform doing something: a run is requested or in flight, or a commit
   * is about to re-fold the request, so the right thing for a reader to do is wait, and the sentence
   * names the kinds and what each is doing. A failed one is a person's turn — push, re-run or waive.
   * An unknown one is two cases, and the note's detail tells them apart (qits-2571). With no detail
   * the far side did answer and some kind is still being decided — qits-maintenance answers UNKNOWN
   * for a kind whose settle ran past its budget — so it is the pending sentence again, that kind
   * "being settled". With a detail it is this service saying it could not establish the automations
   * at all — no qits-maintenance configured (only ever the wrapper), one that could not be reached,
   * an answer about another fold — and the sentence carries that reason. Collapsing those would
   * make an outage indistinguishable from work in progress, which is exactly what qits-2571 found:
   * a request listing its kinds RUNNING while its detail said they could not be established.
   *
   * <p>Routed through {@link #waiting} like every other holding sentence, so it is
   * idempotent-by-sentence: the sweep re-evaluates every open request every thirty seconds and
   * re-stamping {@code updatedAt} would re-sort the worklist on every tick for no news. That is why
   * no branch interpolates a time, a run id or a bump id.
   */
  private String automationDetail(ReleaseRequest row) {
    AutomationLedger.Note note =
        automationLedger
            .noteFor(row.id)
            .filter(held -> row.mergedSha.equals(held.foldSha()))
            .orElse(null);
    String sha = shortSha(row.mergedSha);
    if (note == null) {
      return "Waiting for automations at " + sha + ": not asked yet";
    }
    switch (note.state()) {
      case PENDING -> {
        return "Waiting for automations at " + sha + ": " + moving(note);
      }
      case FAILED -> {
        String failed =
            note.automations().stream()
                .filter(entry -> "FAILED".equals(entry.state()))
                .map(AutomationLedger.Automation::label)
                .collect(Collectors.joining(", "));
        return failed + " failed at " + sha + "; push, re-run, or waive this fold";
      }
      case FRESH -> {
        // Fresh and still held: the evaluation read the gate before this note was written. Next pass.
        return "Waiting for automations at " + sha;
      }
      case UNKNOWN -> {
        // No detail: the far side answered and some kind is still being decided — waiting, not an
        // outage (qits-2571). A detail is the reason this side recorded for having no answer.
        return note.detail() == null
            ? "Waiting for automations at " + sha + ": " + moving(note)
            : "The automations could not be established for " + sha + ": " + note.detail();
      }
      default -> {
        return "The automations could not be established for "
            + sha
            + (note.detail() == null ? "" : ": " + note.detail());
      }
    }
  }

  /** Every kind of a note that still holds something back, as {@link #doing} says it. */
  private static String moving(AutomationLedger.Note note) {
    return note.automations().stream()
        .filter(entry -> !AutomationLedger.holdsNothing(entry.state()))
        .map(entry -> entry.label() + " " + doing(entry.state()))
        .collect(Collectors.joining(", "));
  }

  /** One kind's state as the hold sentence says it. */
  private static String doing(String state) {
    return switch (state) {
      case "REQUESTED" -> "requested";
      case "RUNNING" -> "running";
      case "COMMITTED" -> "committed; the commit re-folds this request";
      case "SUPERSEDED" -> "superseded by a newer fold";
      case "WAITING" -> "waiting for the source automations";
      case "UNKNOWN" -> "being settled";
      default -> state.toLowerCase(java.util.Locale.ROOT);
    };
  }

  /**
   * Is this a request <b>nobody is waiting on</b>? The whole test is who took part (qits-1673): a
   * person or an agent watches their request, and a machine principal is the tail of an automated
   * night with no reader at the end of it. So a request is unattended only where it has
   * participants and <b>every one</b> of them is a machine — a maintenance bump an agent joined has
   * a reader, and its failure reaches the agent rather than a MAINTENANCE ticket.
   *
   * <p>A request with no participant at all is <b>not</b> unattended. It is an unattributed call,
   * made by something this service could not name, and inventing an owner for it either way is a
   * guess — so it keeps the behaviour it always had.
   *
   * <p>Package-visible because {@link AutomationRefresh} reads it at each trigger, where an
   * unattended request takes the pre-run of the kinds QA checks (qits-1919).
   */
  boolean isUnattended(ReleaseRequest row) {
    return isUnattended(participants.principalsOf(row.id));
  }

  /** {@link #isUnattended(ReleaseRequest)} over participants already in hand. */
  private boolean isUnattended(List<String> principals) {
    return !principals.isEmpty() && unattendedRequesters.containsAll(principals);
  }

  /**
   * Put the red gate in front of a person, and remember the ticket it went to.
   *
   * <p>Two things are load-bearing here and both are about not making it worse. The port is
   * <b>optional</b> — with no implementation the gate has still rejected and the API still says the
   * request is unattended, which is exactly what this platform did before — and the whole call is
   * wrapped, because a ticket store having a bad day must never turn into an exception on the bus
   * consumption or the sweep thread that decided the gate.
   *
   * <p>An empty answer leaves the stored link alone rather than clearing it: "could not file" and
   * "there is no ticket" are different facts, and clearing on the first would file a duplicate the
   * moment the store came back.
   */
  private void fileUnattendedGateTicket(UnattendedGateTickets.Rejection rejection) {
    if (!gateTickets.isResolvable()) {
      LOG.infof(
          "Release request %s was rejected with nobody watching it (%s); no ticket sink is"
              + " configured, so it is only on the request: %s",
          rejection.requestId(), rejection.participants(), rejection.detail());
      return;
    }
    String ticketId;
    try {
      ticketId = gateTickets.get().rejected(rejection).orElse(null);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not reach the gate.
      LOG.warnf(e, "Could not file the gate-failure ticket for release request %s",
          rejection.requestId());
      return;
    }
    if (ticketId == null || ticketId.equals(rejection.existingTicketId())) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                requests
                    .findByIdOptional(rejection.requestId())
                    .ifPresent(row -> row.gateTicketId = ticketId));
    LOG.infof(
        "Release request %s was rejected with nobody watching it; filed ticket %s",
        rejection.requestId(), ticketId);
  }

  /**
   * The request ended, so its gate ticket may close — asked of the port once the ending has
   * committed, and stamped on the request when the port says there is nothing more to do.
   *
   * <p>Every writer of an ending calls this, after its own transaction: {@link #withdraw} and
   * {@link #onBranchDeleted} for WITHDRAWN, {@link #request}'s obsolescence for OBSOLETE, {@link
   * #onMainMoved} for FINALIZED. There is no single status hook to hang it on, and the ending itself
   * must never wait on — or be rolled back by — a write into the other database, which is why it is
   * a call after the commit rather than a listener inside it.
   *
   * <p><b>Wrapped like {@link #fileUnattendedGateTicket}</b>, for its reason: the ending has already
   * happened and nothing here may fail the door, the bus consumption or the release worker that
   * wrote it. A false answer, an absent port and a port that threw all leave {@link
   * ReleaseRequest#gateTicketClosedAt} null, which is exactly what puts the request on {@link
   * #sweepGateTickets}' worklist — the inline call is the prompt path, the sweep is the floor.
   *
   * <h2>"After its own transaction" is not "outside every transaction"</h2>
   *
   * <p>The endings reached from a bus consumer — {@link #onMainMoved} and {@link #onBranchDeleted}
   * off the head listener, {@link #onMainMoved} again through {@code ReleaseFinalization.merge} off
   * a verdict or a deployment — run inside the eventstream library's own claim transaction: its
   * durable funnel calls every handler in a {@code requiringNew} of its own. This method's
   * transactions are {@code requiringNew} too, so the ending still commits on its own; but the port
   * call made from here would run <em>inside the funnel's transaction</em>, which is a
   * projects-database transaction the ticket store has no business in, and that is exactly how the
   * first live close failed (2026-09-29: the transition's preview, which opens no transaction of its
   * own, answered "Ticket not found" from inside it). So when a transaction is active on this
   * thread the close is <b>deferred</b>: an interposed synchronization hands it to the release
   * worker once that transaction has committed, and drops it if it rolled back — the frame will be
   * offered again, and the sweep covers it either way. With no transaction active (the HTTP doors,
   * the worker, the scheduler) it runs inline, as before.
   */
  private void closeGateTicket(
      String requestId,
      String ticketId,
      String repoName,
      UnattendedGateTickets.Ending ending,
      String detail) {
    if (ticketId == null || !gateTickets.isResolvable()) {
      return;
    }
    TransactionSynchronizationRegistry registry = activeTransaction();
    if (registry == null) {
      closeGateTicketNow(requestId, ticketId, repoName, ending, detail);
      return;
    }
    try {
      registry.registerInterposedSynchronization(
          new Synchronization() {
            @Override
            public void beforeCompletion() {}

            @Override
            public void afterCompletion(int status) {
              if (status != Status.STATUS_COMMITTED) {
                LOG.debugf(
                    "The transaction that saw request %s end did not commit; its ticket %s is"
                        + " left to the sweep",
                    requestId,
                    ticketId);
                return;
              }
              try {
                worker.submit(
                    () -> closeGateTicketNow(requestId, ticketId, repoName, ending, detail));
              } catch (RuntimeException e) {
                // Shutting down: the sweep closes it on the next start.
                LOG.debugf(e, "Could not hand the close of ticket %s to the worker", ticketId);
              }
            }
          });
    } catch (RuntimeException e) {
      // Could not defer; never run it inside somebody else's transaction instead. The sweep has it.
      LOG.warnf(
          e,
          "Could not defer closing ticket %s of release request %s; the sweep will",
          ticketId,
          requestId);
    }
  }

  /**
   * The registry of the transaction active on this thread, or null where there is none — the one
   * question {@link #closeGateTicket} asks before calling out.
   */
  private TransactionSynchronizationRegistry activeTransaction() {
    if (!transactions.isResolvable()) {
      return null;
    }
    try {
      TransactionSynchronizationRegistry registry = transactions.get();
      int status = registry.getTransactionStatus();
      return status == Status.STATUS_ACTIVE || status == Status.STATUS_MARKED_ROLLBACK
          ? registry
          : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** {@link #closeGateTicket}'s body, on a thread with no transaction of its caller's. */
  private void closeGateTicketNow(
      String requestId,
      String ticketId,
      String repoName,
      UnattendedGateTickets.Ending ending,
      String detail) {
    boolean done;
    try {
      // The ticket is read by people, so it names requests by their qualified ids (qits-1158).
      String shownDetail =
          ending == UnattendedGateTickets.Ending.OBSOLETE ? qualifiedIdOf(detail) : detail;
      done =
          gateTickets.get().ended(ticketId, qualifiedIdOf(requestId), repoName, ending, shownDetail);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not reach the ending.
      LOG.warnf(
          e, "Could not close ticket %s of release request %s (%s)", ticketId, requestId, ending);
      return;
    }
    if (!done) {
      return;
    }
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  requests
                      .findByIdOptional(requestId)
                      .filter(row -> row.gateTicketClosedAt == null)
                      .ifPresent(row -> row.gateTicketClosedAt = Instant.now()));
    } catch (RuntimeException e) {
      // The ticket is closed; the sweep will find it closed again and stamp then.
      LOG.warnf(e, "Could not record that ticket %s of request %s is closed", ticketId, requestId);
    }
  }

  /** How many ended requests one pass of {@link #sweepGateTickets} visits at most. */
  static final int GATE_TICKET_SWEEP_BATCH = 50;

  /**
   * <b>The floor under {@link #closeGateTicket}</b>: every ended request whose gate ticket has not
   * been dealt with is asked about again. The inline call can be skipped by a process dying between
   * an ending and its close, and can fail on a ticket store mid-cutover; neither leaves a stamp, so
   * both land here. It also drains what ended before the platform closed anything at all — every
   * such request is an ended row with a ticket and no stamp.
   *
   * <p>A bounded batch per pass, oldest ending first. A ticket the port cannot reach stays on the
   * list and costs one call per pass until it can; the rest of the batch is unaffected.
   */
  public void sweepGateTickets() {
    if (!gateTickets.isResolvable()) {
      return;
    }
    record Owed(
        String requestId,
        String ticketId,
        String repoName,
        ReleaseRequest.State state,
        String version,
        String supersededBy,
        String detail) {}
    List<Owed> owed =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests.listEndedWithOpenGateTicket(GATE_TICKET_SWEEP_BATCH).stream()
                        .map(
                            row ->
                                new Owed(
                                    row.id,
                                    row.gateTicketId,
                                    row.repoName,
                                    row.state,
                                    row.version,
                                    row.supersededBy,
                                    row.detail))
                        .toList());
    for (Owed row : owed) {
      UnattendedGateTickets.Ending ending = UnattendedGateTickets.Ending.valueOf(row.state().name());
      String detail =
          switch (ending) {
            case FINALIZED -> row.version();
            case OBSOLETE -> row.supersededBy();
            case WITHDRAWN -> row.detail();
          };
      closeGateTicket(row.requestId(), row.ticketId(), row.repoName(), ending, detail);
    }
  }

  private void enqueueExecution(String id) {
    worker.submit(() -> execute(id));
  }

  /**
   * The release itself, on the worker. The row is re-read first, so of two enqueues the second finds
   * a settled request and does nothing; a failure is FAILED with the executor's own words, and
   * whether the sweep retries it is the executor's classification.
   *
   * <p>What is released is the <b>backing branch</b> at the <b>merged sha</b> — the fold, not any
   * one participant — and what the release <em>is</em> is a tag: the executor stamps a calver,
   * rewrites the manifests at the fold, commits them onto the backing branch and tags that commit,
   * and — asked separately, once the row is RELEASED — deletes the branches the release consumed. {@code main} is finalized after the deployment, which
   * is why the bookkeeping below exists: the tag joins the repository's implicit source set until
   * something merges it, so that every other open request is a superset of what is already shipping.
   *
   * <p>The read below assembles the whole ask — the named sources and the repository's default
   * branch included, because the executor deletes the first and must never delete the second — in
   * <b>one</b> short transaction, and the release happens outside it.
   */
  private void execute(String id) {
    // The named source rows, carried out of the transaction: what the release is about is derived
    // from them (qits-1673), and a work item's title is a read of the epics database.
    AtomicReference<List<ReleaseRequestSource>> namedRows = new AtomicReference<>(List.of());
    ReleaseExecutor.Release ask =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row = requests.findByIdOptional(id).orElse(null);
                  if (row == null
                      || row.mergedSha == null
                      || (row.state != ReleaseRequest.State.READY
                          && row.state != ReleaseRequest.State.FAILED)) {
                    return null;
                  }
                  List<ReleaseRequestSource> named = sources.listByRequest(row.id);
                  namedRows.set(named);
                  return new ReleaseExecutor.Release(
                      row.id,
                      row.qualifiedId,
                      row.repoId,
                      row.projectId,
                      row.repoName,
                      row.backingBranch(),
                      row.mergedSha,
                      // Derived below, outside this transaction.
                      null,
                      named.stream().map(source -> source.name).toList(),
                      mainOf(row.repoId),
                      // Read LIVE, here and not at the fold: a request can wait a whole pipeline on
                      // its gate, and an escalation made in that window has to reach the tag.
                      effectivePriorityOf(named).name(),
                      // Read at release time too: the hold can be switched until the request
                      // releases (qits-2268).
                      row.deployHold);
                });
    if (ask == null) {
      return;
    }
    // What the release is about, derived from the sources it carries now (qits-1673): the same
    // items, and so the same text, as the fold's merge message, read afresh rather than stored.
    ask = ask.describedAs(ReleaseRequestItems.text(items.items(namedRows.get(), ask.defaultBranch())));
    // THE BELT UNDER THE HOLD (qits-1471). evaluate() does not move a request to READY while an
    // earlier release of its repository is in flight, but a READY row can still meet one — a sibling
    // that released between that evaluation and this worker, or a retryable FAILED row the sweep
    // re-enqueues. Releasing now would supersede a release that can still finish, so nothing is
    // released and nothing is written: the row keeps its state and the sweep asks again.
    List<ReleasedSibling> inFlight = inFlightReleasesOf(ask.repoId(), id);
    if (!inFlight.isEmpty()) {
      LOG.infof(
          "Release request %s is not released yet: %s; the sweep asks again",
          ask.qualifiedId(), waitingFor(inFlight));
      return;
    }
    if (!executors.isResolvable()) {
      settle(
          id,
          ReleaseRequest.State.FAILED,
          "No release executor is configured; the request stays and the sweep will retry",
          null,
          true);
      return;
    }
    ReleaseExecutor.Outcome outcome;
    try {
      outcome = executors.get().release(ask);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not kill the worker.
      LOG.warnf(e, "Release executor threw for request %s", id);
      outcome = ReleaseExecutor.Outcome.refused("executor error: " + e.getMessage());
    }
    if (outcome.released()) {
      // The tag is tracked BEFORE the request is settled, so that a reader who sees RELEASED can
      // rely on the release being in the in-flight set. Only the siblings' re-fold is left after.
      recordReleasedTag(ask.repoId(), id, outcome.version(), outcome.releasedSha());
      // WHAT THE TAG RELEASED IS THE SNAPSHOT, NOT THE ROW (qits-1615). The ask above was read once
      // and the tag was cut outside every lock, so the row may have moved on in that window: a join
      // or a push to a source re-folds it and re-arms it PENDING on a fold nobody will tag
      // (qits-qits-rr-200: READY at 69b95ccd, re-armed onto 38477f86 by ticket/qits-1596 joining,
      // then RELEASED tagging 69b95ccd). The tag is legitimate — its release ships the fold that was
      // gated — so the request still settles RELEASED, but on the fold it tagged, and every source
      // the tag does not carry leaves it here and is handed on below instead of being deleted,
      // announced as released, or stranded in a request outside every unreleased read.
      Checked checked = movedPastTheTag(ask);
      ReleasedSources split = settleReleased(id, ask, outcome.version(), checked.moved());
      ReleaseExecutor.Release consumed = ask.consuming(split.released());
      LOG.infof(
          "Release request %s released %s@%s as %s",
          id,
          ask.repoName() != null ? ask.repoName() : ask.repoId(),
          ask.backingBranch(),
          outcome.version());
      // A RED SIBLING IS SUPERSEDED NOW (qits-1471): one that went red while this request waited
      // behind it, or after this request was created. This release folds its tag in, so it ends
      // exactly as the create arm ends one — OBSOLETE, its tag abandoned, its QA runs cancelled and
      // its gate ticket closed naming this request. A sibling still in flight is left alone.
      supersedeRedSiblings(ask.repoId(), id);
      // The consumed branches go only NOW, with the row RELEASED, and never inside release(): the
      // git host announces each deletion, and onBranchDeleted reads only unreleased requests, so
      // this request's own deletions cannot come back to withdraw or re-fold it (qits-886). See
      // ReleaseExecutor#deleteConsumedBranches.
      // Each source goes only while it still points at the head checked above (qits-1647). One that
      // got a push in between is kept, leaves this request, and is handed on with the late ones.
      Set<String> kept = deleteConsumedBranches(consumed, checked.heads());
      List<HandedOn> handedOn = new ArrayList<>(split.handedOn());
      if (!kept.isEmpty()) {
        handedOn.addAll(detachKept(id, kept));
        consumed =
            ask.consuming(
                split.released().stream().filter(name -> !kept.contains(name)).toList());
      }
      // The backing branch is gone now, so any run still building it is doomed to a checkout
      // failure that has nothing to do with the code under test — the exact case cancel() exists
      // for, and best effort for the same reason as every other call to it: the release already
      // happened and nothing here may undo it. QA-only: the tag push that just happened may
      // already have started this same request's RELEASE-phase publish run — qits-ci correlates
      // it by this releaseRequestId too — and that run is never cancel()'s business, here or at
      // any other call site (qits-1264, widened by qits-733).
      cancel(ask.repoId(), id, "was released as " + outcome.version());
      remergeOpenOf(ask.repoId(), id, "the sibling release " + outcome.version() + " is in flight");
      // THE QUEUE BEHIND IT IS ACTIVE NOW (epic qits-1580): released is out of the unreleased states,
      // so the request holding the features the freeze kept out folds — with this tag as an implicit
      // source — and runs its gates, while evaluate() holds it from READY until this one finalizes.
      activateQueuedBehind(id);
      // THE SOURCES THE TAG DID NOT CARRY GO ON (qits-1615), after the queue behind this release is
      // active, so each lands where any other ask would now: the request just activated, a fresh one
      // waiting for this release to finalize, or — past the freeze — the queue. Through ask() itself,
      // so every convergence and one-unreleased-request rule holds as it does at the create door.
      handOn(ask, outcome.version(), handedOn);
      // THE PUBLISH PHASE'S FORK, on the release's own thread and the moment it lands: a repository
      // that declares no deployment has nothing to wait for and its tag goes to main now. One that
      // does deploy is left to DeploymentActive. Last, after the row exists and the request is
      // RELEASED, because the fork reads that row; and never able to fail a release that already
      // happened — a process that dies here leaves an ungated pending row, which is exactly what
      // ReleaseFinalization's catch-up sweep is for.
      finalization.onReleased(ask.repoId(), outcome.version());
      resolveWorkspacesOnReleasedBranches(consumed, outcome);
      sayItHealed(ask, outcome.version());
    } else {
      settleFailed(id, ask, outcome);
    }
  }

  /**
   * A release that did not happen, written only while the row is still on the fold it tried
   * (qits-1647). A join or push that re-folded the request meanwhile re-armed it PENDING on a new
   * fold; FAILED there would let the sweep release that fold without its gates, so the row is left
   * on its re-gate path.
   */
  private void settleFailed(String id, ReleaseExecutor.Release ask, ReleaseExecutor.Outcome outcome) {
    boolean onTheFold =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row =
                      requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
                  return row != null
                      && ask.mergedSha().equals(row.mergedSha)
                      && (row.state == ReleaseRequest.State.READY
                          || row.state == ReleaseRequest.State.FAILED);
                });
    if (!onTheFold) {
      LOG.infof(
          "Release request %s was not released at %s (%s); it moved to a new fold meanwhile and"
              + " re-gates there",
          ask.qualifiedId(), shortSha(ask.mergedSha()), outcome.detail());
      return;
    }
    settle(id, ReleaseRequest.State.FAILED, outcome.detail(), null, outcome.retryable());
    LOG.warnf(
        "Release request %s was not released (%s): %s",
        id, outcome.retryable() ? "will retry" : "final until re-armed", outcome.detail());
  }

  /**
   * The sources a pinned delete kept (qits-1647): taken off the RELEASED request, to be handed on
   * like a source that moved before the check.
   */
  private List<HandedOn> detachKept(String id, Set<String> kept) {
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () -> {
                List<HandedOn> detached = new ArrayList<>();
                for (ReleaseRequestSource source : sources.listByRequest(id)) {
                  if (source.kind == ReleaseRequestSource.Kind.BRANCH
                      && kept.contains(source.name)) {
                    LOG.infof(
                        "Release request %s: %s got a push after the release checked it; it is"
                            + " kept and handed on",
                        id, source.name);
                    detached.add(new HandedOn(source.name, source.addedBy, source.priority, false));
                    sources.delete(source);
                  }
                }
                return detached;
              });
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not detach the kept sources %s of released request %s", kept, id);
      return List.of();
    }
  }

  /**
   * A source the landed release did <b>not</b> consume (qits-1615): detached from the RELEASED
   * request in the transaction that settled it, and asked for again once it has committed.
   *
   * @param joined true where it joined after the snapshot the tag was cut from, false where it was
   *     in that snapshot and its head moved past the tagged fold
   */
  private record HandedOn(
      String branch, String requester, ReleasePriority priority, boolean joined) {}

  /**
   * How a landed release split its request's sources (qits-1615).
   *
   * @param released the snapshot's named sources the tag carries — what is deleted and announced as
   *     released, the default branch included as in every ask (the executor never deletes it)
   * @param handedOn every other branch source the request held when it settled
   */
  private record ReleasedSources(List<String> released, List<HandedOn> handedOn) {}

  /**
   * <b>The snapshot's sources whose head the tagged fold no longer contains</b> (qits-1615) — pushed
   * while the tag was being cut. Asked of the git host before the settling transaction opens,
   * because each is an HTTP read, and asked by <b>ref</b>: {@link ReleaseGitHost#contains} resolves
   * {@code refs/heads/<branch>} at the git host, so one read says whether the branch's head as it
   * stands now is in the fold, with no head recorded at fold time to compare against.
   *
   * <p>Only a snapshot source that is <b>still a source</b> is asked: one dropped since (its branch
   * deleted) is gone from the git host, and a 404 must not read as "moved" and hand on a branch that
   * no longer exists. The default branch is never asked — it is never consumed.
   *
   * <p><b>An automation's own branch ({@link #isAutomationBranch}) is asked like any other</b>
   * (qits-3592). It used to be skipped, on the doctrine that the next request's automations re-plan
   * whatever the branch carried — which is false for a dependency bump: qits-maintenance commits it
   * once and nothing regenerates it. A bump pushed onto a green fold awaiting approval was owed
   * rather than folded (qits-1570), forgiven at READY, and then deleted unpinned with the release,
   * losing a commit nothing released (qits-system-service-rr-425). Now a moved automation branch is
   * handed on exactly as a person's branch that moved (qits-1615, qits-1647), and one the tag carries
   * is deleted pinned to its checked head, so no consumed source is deleted unguarded.
   *
   * <p><b>A read that fails counts as moved.</b> "Could not ask" must never be read as "yes" here,
   * because yes deletes the branch: a branch wrongly handed on costs a request that folds nothing
   * new, a branch wrongly deleted costs the commits nothing released.
   */
  private Checked movedPastTheTag(ReleaseExecutor.Release ask) {
    Set<String> moved = new LinkedHashSet<>();
    Map<String, String> heads = new LinkedHashMap<>();
    if (!gitHosts.isResolvable()) {
      return new Checked(moved, heads);
    }
    List<String> standing;
    try {
      standing =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      sources.listByRequest(ask.requestId()).stream()
                          .filter(source -> source.kind == ReleaseRequestSource.Kind.BRANCH)
                          .map(source -> source.name)
                          .filter(ask.namedSources()::contains)
                          .filter(name -> !name.equals(ask.defaultBranch()))
                          .toList());
    } catch (RuntimeException e) {
      // The tag is cut and the settle below must still happen: read as before qits-1615 — every
      // snapshot source released — which is the one answer that cannot strand the request.
      LOG.warnf(e, "Could not read the sources of released request %s", ask.qualifiedId());
      return new Checked(moved, heads);
    }
    ReleaseGitHost gitHost = gitHosts.get();
    for (String branch : standing) {
      ReleaseGitHost.Answer<ReleaseGitHost.Containment> answer;
      try {
        answer = gitHost.containment(ask.repoId(), "refs/heads/" + branch, ask.mergedSha());
      } catch (RuntimeException e) {
        answer = ReleaseGitHost.Answer.failedRetryable("git host error: " + e);
      }
      if (answer.ok() && answer.value() != null && answer.value().contained()) {
        // The head this answer was about: the delete later goes only while the branch is still here.
        heads.put(branch, answer.value().commit());
        continue;
      }
      if (answer.ok()) {
        LOG.infof(
            "Release request %s: %s moved past the tagged fold %s while it was being released",
            ask.qualifiedId(), branch, shortSha(ask.mergedSha()));
      } else {
        LOG.warnf(
            "Release request %s: whether %s is in the tagged fold %s could not be read (%s);"
                + " it is kept and handed on rather than deleted",
            ask.qualifiedId(), branch, shortSha(ask.mergedSha()), answer.detail());
      }
      moved.add(branch);
    }
    return new Checked(moved, heads);
  }

  /**
   * What {@link #movedPastTheTag} found: the sources the tag does not carry, and for every other
   * checked source the head it was checked at (qits-1647).
   */
  private record Checked(Set<String> moved, Map<String, String> heads) {}

  /**
   * {@link #settle} to RELEASED, <b>on the fold that was tagged</b> (qits-1615), in one locked
   * transaction with the sources split:
   *
   * <ul>
   *   <li>{@code mergedSha} goes back to the snapshot's — the fold the tag was cut from — and what a
   *       re-fold in the release window wrote about a newer fold goes with it: the conflict, the
   *       rejecting run and gate, an owed re-fold, the re-arm's sentence. A RELEASED row naming a
   *       fold nobody tagged would send every reader of {@code mergedSha} to the wrong commit.
   *   <li>Every branch source other than the default branch that the tag does not carry — joined
   *       after the snapshot, or in it and {@code moved} — is <b>deleted from this request</b> in the
   *       same transaction, so the RELEASED announcement (whose branches are read as it commits, see
   *       {@link ReleaseRequestStates}) names only what was released, and no reader of a RELEASED
   *       request finds a source it never shipped.
   *   <li>The branches a red release this request superseded carried onto it go RELEASED with the
   *       named ones ({@link BranchDeliveries#carriesReleased}, qits-1830): they are in the tag,
   *       inside the earlier one it folded in. Every branch that was a source here as the split
   *       began is excluded from that walk — above all a hand-on, which the tag does not carry.
   * </ul>
   *
   * <p>Under the row lock every re-fold's write half takes, so nothing joins or re-arms between the
   * split and the move; once the row reads RELEASED it is outside every unreleased read, and a later
   * join or push meets a fresh request instead.
   */
  private ReleasedSources settleReleased(
      String id, ReleaseExecutor.Release ask, String version, Set<String> moved) {
    automationLedger.forget(id);
    List<String> released =
        ask.namedSources().stream().filter(name -> !moved.contains(name)).toList();
    ReleasedSources split =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row =
                      requests.findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE).orElse(null);
                  if (row == null) {
                    return new ReleasedSources(released, List.of());
                  }
                  List<HandedOn> handedOn = new ArrayList<>();
                  // Every branch that is a source here as the release settles, read before the
                  // hand-ons leave: none of them is a carry of a superseded release (qits-1830).
                  Set<String> sourced = new LinkedHashSet<>(ask.namedSources());
                  for (ReleaseRequestSource source : sources.listByRequest(row.id)) {
                    if (source.kind == ReleaseRequestSource.Kind.BRANCH) {
                      sourced.add(source.name);
                    }
                    if (source.kind != ReleaseRequestSource.Kind.BRANCH
                        || source.name.equals(ask.defaultBranch())) {
                      continue;
                    }
                    boolean joined = !ask.namedSources().contains(source.name);
                    if (joined || moved.contains(source.name)) {
                      handedOn.add(
                          new HandedOn(source.name, source.addedBy, source.priority, joined));
                      sources.delete(source);
                    }
                  }
                  states.move(row, ReleaseRequest.State.RELEASED);
                  row.mergedSha = ask.mergedSha();
                  row.conflictDetail = null;
                  row.rejectingRunId = null;
                  row.rejectingGate = null;
                  row.refoldOwedAt = null;
                  row.refoldOwedReason = null;
                  row.detail = null;
                  row.retryable = false;
                  if (version != null) {
                    row.version = version;
                  }
                  row.updatedAt = Instant.now();
                  deliveries.released(row, released);
                  // The branches of a red release it superseded ride inside that tag, which this
                  // fold took in (qits-1830); a hand-on is in `sourced` and is never one of them.
                  deliveries.carriesReleased(row, sourced);
                  return new ReleasedSources(released, List.copyOf(handedOn));
                });
    // Gate 3's trigger (epic qits-897), as settle() pulls it for every RELEASED move.
    downstreamReevaluation.upstreamMoved(id);
    return split;
  }

  /**
   * <b>Ask for each source the release did not consume again</b> (qits-1615), so it lands in an
   * open request rather than nowhere. The same {@link #ask} every door uses, with the source's own
   * requester and priority, so a branch somebody escalated keeps its urgency. Never throws: the
   * release already happened, and a branch that could not be placed is still on the git host —
   * the WARN names it, and the next ask for it (a push, a phase move) places it.
   */
  private void handOn(ReleaseExecutor.Release ask, String version, List<HandedOn> handedOn) {
    for (HandedOn source : handedOn) {
      String why =
          source.branch()
              + (source.joined() ? " joined" : " moved")
              + " while "
              + version
              + " was being released";
      try {
        // Under a request context: ask() is a door's method and reads the repository and the
        // feature classification outside its own transaction, which the worker thread has none for.
        // Inside handingOn: the add is the arrival half of the MOVED written next, not a JOINED.
        Asked landed =
            deliveries.handingOn(
                () ->
                    withRequestContext(
                        () ->
                            ask(
                                ask.repoId(),
                                source.branch(),
                                // The recorded author, carried on: it states nothing new (qits-1673).
                                source.requester(),
                                source.priority() == null ? null : source.priority().name())));
        movedOn(ask, landed.request().id(), source.branch());
        LOG.infof(
            "Release request %s handed %s on to %s: %s",
            ask.qualifiedId(), source.branch(), landed.request().qualifiedId(), why);
      } catch (RuntimeException e) {
        LOG.warnf(
            e,
            "Could not hand %s on from released request %s (%s); the branch is kept",
            source.branch(), ask.qualifiedId(), why);
      }
    }
  }

  /**
   * <b>MOVED</b> for a branch {@link #handOn} placed (qits-1719): it left the released request
   * {@code ask} names for {@code landedId}. Its own transaction, after the ask's committed, and
   * never able to fail the hand-on.
   */
  private void movedOn(ReleaseExecutor.Release ask, String landedId, String branch) {
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  requests
                      .findByIdOptional(landedId)
                      .ifPresent(
                          landed ->
                              deliveries.moved(
                                  ask.requestId(), ask.qualifiedId(), landed, branch)));
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not record %s as moved from %s", branch, ask.qualifiedId());
    }
  }

  /**
   * The executor's second call, belted like its first: the port must not throw, and a throw here is
   * a port bug that must not reach a release which has already been settled.
   */
  private Set<String> deleteConsumedBranches(
      ReleaseExecutor.Release ask, Map<String, String> heads) {
    try {
      Set<String> kept = executors.get().deleteConsumedBranches(ask, heads);
      return kept == null ? Set.of() : kept;
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not delete the branches consumed by release request %s", ask.requestId());
      return Set.of();
    }
  }

  /**
   * The branches this release just deleted, told to whoever may have a workspace standing on one.
   *
   * <p><b>Exactly the set the executor deleted</b>, read from the same two fields it reads: the
   * named sources the release consumed <em>minus</em> the repository's default branch, which nothing
   * deletes and no release consumes. Consumed, not snapshotted (qits-1615): {@code ask} is the
   * snapshot narrowed by {@link ReleaseExecutor.Release#consuming}, so a source pushed past the tag
   * while it was cut is neither deleted nor told to qits-workspaces as released. The backing branch is deliberately not among them — it is this flow's
   * own scratch ref, created by the fold, and no workspace was ever made on one.
   *
   * <p>Last, after the row is RELEASED and after {@link ReleaseFinalization#onReleased}, and wrapped
   * so that <b>nothing here can reach the release path</b>. The port promises not to throw; the belt
   * is the same one round {@link ReleaseExecutor} above and states the same thing — a throw is a
   * port bug, and a workspace that was not reaped must never turn a release that happened into a
   * failure or settle it a second time. See {@link ReleasedBranchWorkspaces} for the absence this
   * call exists to cover.
   */
  private void resolveWorkspacesOnReleasedBranches(
      ReleaseExecutor.Release ask, ReleaseExecutor.Outcome outcome) {
    if (!releasedBranchWorkspaces.isResolvable()) {
      return;
    }
    try {
      ReleasedBranchWorkspaces workspaces = releasedBranchWorkspaces.get();
      Set<String> released = new LinkedHashSet<>(ask.namedSources());
      released.remove(ask.defaultBranch());
      for (String branch : released) {
        workspaces.branchReleased(
            ask.repoId(), branch, outcome.version(), outcome.releasedSha());
      }
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not touch a settled release.
      LOG.warnf(
          e, "Could not resolve the workspaces of the branches released by request %s",
          ask.requestId());
    }
  }

  /**
   * The request that a ticket was filed about has released after all — said on that ticket's thread,
   * and nothing more.
   *
   * <p><b>The ticket is left where it is at RELEASED</b>, because a RELEASED request has not ended:
   * its tag has still to reach {@code main}, and should it go red a later request supersedes it
   * (qits-1471). The close
   * comes with the ending — {@link #closeGateTicket}, from whichever write reaches FINALIZED,
   * WITHDRAWN or OBSOLETE — and only for a ticket still typed MAINTENANCE.
   *
   * <p><b>A repository with nothing to deploy finalizes first.</b> {@link
   * ReleaseFinalization#onReleased} runs just above this, and where the released tree declares no
   * publish and no deployment it merges the tag at once, so the request is already FINALIZED and its
   * ticket already DROPPED when this runs. The port then finds a closed thread and says nothing more,
   * which is right: the FINALIZED comment already named the version.
   *
   * <p>Last on the release path, after the row is RELEASED, and wrapped like every other call out
   * here: a release that has already happened must never be failed by a ticket store.
   */
  private void sayItHealed(ReleaseExecutor.Release ask, String version) {
    if (!gateTickets.isResolvable()) {
      return;
    }
    String ticketId =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    requests
                        .findByIdOptional(ask.requestId())
                        .map(row -> row.gateTicketId)
                        .orElse(null));
    if (ticketId == null) {
      return;
    }
    try {
      gateTickets.get().released(ticketId, ask.qualifiedId(), ask.repoName(), version);
    } catch (RuntimeException e) {
      // The port says it must not throw; a throw is a port bug and must not touch a settled release.
      LOG.warnf(
          e, "Could not close the loop on ticket %s for released request %s",
          ticketId, ask.requestId());
    }
  }

  /**
   * A release landed: the tag it produced JOINS the repository's implicit source set until the
   * post-deployment merge puts it on {@code main}, and every <b>other</b> open request of that
   * repository re-folds so that it is a superset of the release now in flight.
   *
   * <p>Populated going forward only. A platform that released before this table existed has tags
   * with no row, which is the honest answer: nothing here can know whether they reached main.
   */
  private void recordReleasedTag(
      String repoId, String requestId, String version, String releasedSha) {
    if (version == null || version.isBlank()) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              if (pendingTags.find(repoId, version).isPresent()) {
                return;
              }
              ReleasedTagPendingMerge row = new ReleasedTagPendingMerge();
              row.id = Ids.newId().toString();
              row.repoId = repoId;
              row.tagName = version;
              row.releasedSha = releasedSha;
              row.releaseRequestId = requestId;
              row.releasedAt = Instant.now();
              pendingTags.persist(row);
            });
  }

  private void settle(
      String id, ReleaseRequest.State state, String detail, String version, boolean retryable) {
    // The automations note is about a fold that is no longer being gated, so it goes — that is what
    // keeps the ledger the size of the open work rather than of the history. Dropping it on a FAILED
    // request costs one re-ask on the retry, which is the direction this whole feature errs in.
    automationLedger.forget(id);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                requests
                    .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
                    .ifPresent(
                        row -> {
                          states.move(row, state);
                          row.detail = detail;
                          row.retryable = retryable;
                          if (version != null) {
                            row.version = version;
                          }
                          row.updatedAt = Instant.now();
                          if (state == ReleaseRequest.State.FAILED) {
                            deliveries.failed(row, BranchDeliveries.Failure.RELEASE, null);
                          }
                        }));
    if (state == ReleaseRequest.State.RELEASED || state == ReleaseRequest.State.FAILED) {
      // Gate 3's trigger (epic qits-897): a release that tagged may now be publishing, one that
      // failed is building nothing — its downstream requests read both. Best effort.
      downstreamReevaluation.upstreamMoved(id);
    }
  }

  /** A sentence on an open request that changes nothing else — the unreachable-git-host arm. */
  private void note(String id, String detail) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                requests
                    .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
                    .filter(row -> ReleaseRequestRepository.UNRELEASED.contains(row.state))
                    .ifPresent(
                        row -> {
                          row.detail = detail;
                          row.updatedAt = Instant.now();
                        }));
  }

  // ---------------------------------------------------------------------------------------------
  // Reading
  // ---------------------------------------------------------------------------------------------

  /** The word "all", spelled once — every other value is a state name or a mistake. */
  private static final String ALL_STATES = "all";

  /**
   * How many releases the default reading carries behind the open ones. Ten, because the tail is
   * context and not history: it says what has just landed on the page whose question is what has
   * not, and a number that grew with the repository would turn a worklist back into a log.
   */
  static final int RECENT_RELEASED = 10;

  /**
   * What a {@code state} query selects: a set of states, and whether the recently released tail
   * rides along behind them.
   *
   * <p>The tail is a second query rather than a state in the set, and it has to be: "the last ten
   * RELEASED" is a page, not a predicate, and folding it into the {@code state in (…)} read would
   * answer every release the repository has ever made.
   */
  private record Selection(List<ReleaseRequest.State> states, boolean recentReleased) {}

  /**
   * The states a {@code state} query means, and what else rides with them. <b>Absent or blank is the
   * open set plus the last {@value #RECENT_RELEASED} FINALIZED requests</b> — the question both
   * lists exist to answer is "what is happening here", and a page that dropped a release the moment
   * it landed made the most interesting event in the flow the one thing it never showed. {@code all}
   * is every state (spelled as the full set rather than as "no filter", so one query shape serves
   * both); a state name, in any case, is itself, and narrows to exactly it.
   *
   * <p><b>The tail is FINALIZED now and used to be RELEASED</b>, and it moved for one reason:
   * RELEASED joined the open set (ticket b27384a3), so a released request is already on the page as
   * work in flight and topping the same page up with it would list it twice. What belongs behind the
   * open ones is what has <em>finished</em>, and finishing is exactly what a request leaves the open
   * set for. The shape is untouched — still a page of {@value #RECENT_RELEASED}, still a second
   * query rather than a state in the set, for the reason {@link Selection} gives.
   *
   * <p><b>WITHDRAWN left the default reading when the tail arrived</b>, and that is the intended
   * trade: it was never in the open set, so it only ever appeared on the repository list because
   * that list had no filter at all. It is one {@code state=WITHDRAWN} or one {@code state=all} away.
   */
  private static Selection statesFor(String state) {
    if (state == null || state.isBlank()) {
      return new Selection(ReleaseRequestRepository.OPEN, true);
    }
    String wanted = state.trim();
    if (ALL_STATES.equalsIgnoreCase(wanted)) {
      return new Selection(List.of(ReleaseRequest.State.values()), false);
    }
    for (ReleaseRequest.State candidate : ReleaseRequest.State.values()) {
      if (candidate.name().equalsIgnoreCase(wanted)) {
        return new Selection(List.of(candidate), false);
      }
    }
    throw new BadRequestException(
        "Unknown release-request state: "
            + state
            + ". Name one of "
            + Arrays.stream(ReleaseRequest.State.values())
                .map(Enum::name)
                .collect(Collectors.joining(", "))
            + ", or '"
            + ALL_STATES
            + "' for every state; leaving it off answers the open ones plus the last "
            + RECENT_RELEASED
            + " released.");
  }

  /**
   * Everything a set of rows needs from the database, read inside one transaction — and nothing
   * that needs the git host, the mirror or another service (qits-1203). The list read used to do
   * both inside one {@code requiringNew()}, so a page held a connection through every gate read and
   * every fold diff: 4.5 to 5.5 seconds a page, once 38. Since qits-1201 {@link #render} does not ask
   * the git host or the mirror either: the gate sets and the approval question's content half are
   * read here, as stored, and only a single read's deployment is asked after the transaction.
   *
   * @param mainBranchByRepo each distinct repository's main branch, as {@link ReleaseGates} would
   *     read it — handed to {@link ReleaseGates#forDisplay} for the background refresh it may start
   * @param existingRepos the distinct repositories that still have a row — the one fact the approval
   *     question reads from the database ({@link ApprovalPolicy#requirementForDisplay})
   * @param storedGateSets each distinct repository's stored gate set ({@link ReleaseGates#stored}),
   *     one query for the page; a repository with none is absent
   * @param successors each OBSOLETE row's successor's qualified id, keyed by the successor's uuid —
   *     one query for the page rather than one per superseded row
   * @param queuedBehind the qualified id of each request a queued row waits behind, keyed by that
   *     request's uuid (epic qits-1580) — one query for the page
   * @param queuedNext the unreleased request queued behind each row that has one, keyed by the row's
   *     uuid — one query for the page
   * @param featureFreezes each distinct repository's threshold in force and the level that set it
   *     ({@link FeatureFreezeThreshold}), off its stored columns — never the git host
   */
  private record Page(
      List<ReleaseRequest> rows,
      Map<String, String> currentNames,
      Map<String, List<ReleaseRequestSource>> named,
      Map<String, List<ReleasedTagPendingMerge>> implicit,
      Map<String, ReleasedTagPendingMerge> released,
      Map<String, ReleaseRequestApproval> decisions,
      Map<String, List<ReleaseRequestApproval>> atFold,
      Map<String, Boolean> automationsApplyTo,
      Set<String> waived,
      Map<BuildStatusLedger.VerdictKey, List<CommitBuildStatusDto>> verdicts,
      Map<String, List<ReleasePipelineRun>> phaseRuns,
      Map<String, String> mainBranchByRepo,
      Set<String> existingRepos,
      Map<String, String> successors,
      Map<String, ReleaseGates.Stored> storedGateSets,
      ReleasePipelineAssembler.DeployReach reach,
      Map<String, GateSubject.Upstreams> upstream,
      Map<String, String> queuedBehind,
      Map<String, ReleaseRequest> queuedNext,
      Map<String, FeatureFreezeThreshold> featureFreezes,
      Map<String, List<String>> participants,
      Map<String, List<ReleaseRequestSourceMoveDto>> moves) {}

  /**
   * Names a list of rows without a query per row: one read of every named source in the page, one
   * read of each distinct repository's pending tags, and one read of the released tags the page's
   * own requests produced — which is where {@code releasedSha} and {@code mergedToMainAt} both come
   * from.
   *
   * <p>That last read is kept <b>unfiltered</b>: a row whose {@code mergedAt} is still null is the
   * release in flight, and it carries the sha the tag points at just as an already-merged one does.
   * Filtering it out is what used to make the answer say "there is no such release" for exactly the
   * releases somebody is watching.
   *
   * <p><b>The approval decisions are answered in the same batched shape and for the same reason</b>:
   * one query, keyed on each request's own current fold — see {@link
   * ReleaseRequestApprovalRepository#currentForEach}. Whether approval is <em>required</em> depends
   * on what each fold changes, which is stored on the row itself ({@link
   * ReleaseRequest#approvalContentReasons}, qits-1201) and so costs no query of its own; a settled
   * request is answered from the decisions above alone.
   *
   * <p>Must be called inside a transaction; asks nothing but the database.
   */
  private Page loadPage(List<ReleaseRequest> rows, Map<String, String> currentNames) {
    List<String> ids = rows.stream().map(row -> row.id).toList();
    Set<String> repoIds = new LinkedHashSet<>();
    rows.forEach(row -> repoIds.add(row.repoId));
    Map<String, List<ReleaseRequestSource>> named =
        sources.listByRequests(ids).stream()
            .collect(Collectors.groupingBy(source -> source.requestId));
    Map<String, List<ReleasedTagPendingMerge>> implicit = new HashMap<>();
    repoIds.forEach(repoId -> implicit.put(repoId, implicitFor(repoId)));
    Map<String, ReleasedTagPendingMerge> released =
        pendingTags.listByRequests(ids).stream()
            .collect(Collectors.toMap(tag -> tag.releaseRequestId, tag -> tag, (a, b) -> a));
    Map<String, String> folds =
        rows.stream()
            .filter(row -> row.mergedSha != null)
            .collect(Collectors.toMap(row -> row.id, row -> row.mergedSha, (a, b) -> a));
    Map<String, ReleaseRequestApproval> decisions = approvals.currentForEach(folds);
    // Every decision at each request's own fold, which the approval requirements are matched
    // against (epic qits-1038) — the same batched shape, one query for the page.
    Map<String, List<ReleaseRequestApproval>> atFold = approvals.atFoldForEach(folds);
    // The automations gate's two durable halves, batched the same way: whether it holds a
    // repository at all (once per distinct repository), and the waivers at each request's own fold
    // (one query). The third half is the in-memory ledger and costs nothing to ask per row.
    Map<String, Boolean> automationsApplyTo = new HashMap<>();
    repoIds.forEach(repoId -> automationsApplyTo.put(repoId, automationsApply(repoId)));
    Set<String> waived =
        waivers
            .currentForEach(
                rows.stream()
                    .filter(row -> row.mergedSha != null)
                    .collect(
                        Collectors.toMap(row -> row.id, row -> row.mergedSha, (a, b) -> a)))
            .keySet();
    // The CI gate's state needs the ledger, which would be a query per row asked naively; the same
    // batched shape as the decisions above answers the whole page in one.
    Map<BuildStatusLedger.VerdictKey, List<CommitBuildStatusDto>> verdicts =
        ledger.verdictsForEach(
            rows.stream()
                .filter(row -> row.mergedSha != null)
                .map(row -> new BuildStatusLedger.VerdictKey(row.repoId, row.mergedSha))
                .collect(Collectors.toSet()));
    // And the phase runs, batched for the identical reason: the pipeline block is drawn per row and
    // asking per row would put a query per row on this same read. A request with no phase run is
    // absent from the map, which is what the assembler reads as "there is no pipeline to draw".
    Map<String, List<ReleasePipelineRun>> phaseRuns =
        pipelineRuns.runsForEach(rows.stream().map(row -> row.id).collect(Collectors.toSet()));
    return new Page(
        rows,
        currentNames,
        named,
        implicit,
        released,
        decisions,
        atFold,
        automationsApplyTo,
        Set.copyOf(waived),
        verdicts,
        phaseRuns,
        mainBranches(repoIds),
        existingRepositories(repoIds),
        successorsOf(rows),
        gates.stored(repoIds),
        // A list read never asks qits-deployments. Its listing is keyed on (repoId, version), so a
        // page of N released requests is N HTTP calls with nothing to batch — on the busiest read
        // this service has. The deploy phase is simply ABSENT from these rows, which is this
        // block's own word for "not known yet" and is not the same claim as UNKNOWN.
        ReleasePipelineAssembler.DeployReach.LIST_READ,
        // Gate 3's facts (epic qits-897), batched for the page and never asking qits-maintenance:
        // the closures are read from the cache alone.
        upstreamRequests.forPage(rows),
        // The feature freeze's queue links (epic qits-1580): one query each way for the page. The
        // feature counts need none — they are read off the named sources already in hand.
        queuedBehindOf(rows),
        queuedNextOf(ids),
        featureFreezes(repoIds),
        // Who took part (qits-1673): one query for the page.
        participants.principalsOfEach(ids),
        // The sources moved into or out of each request (qits-1665): one query for the page, and
        // one for the qualified ids they name.
        movesOf(sourceMoves.listOfEach(Set.copyOf(ids))));
  }

  /**
   * The same reads for a <b>single</b> request, where a batched read would be one query with one
   * element in it. Must be called inside a transaction.
   */
  private Page loadOne(ReleaseRequest row) {
    Set<String> repoIds = Set.of(row.repoId);
    ReleasedTagPendingMerge released = pendingTags.findByRequest(row.id).orElse(null);
    Map<String, ReleasedTagPendingMerge> releasedById = new HashMap<>();
    if (released != null) {
      releasedById.put(row.id, released);
    }
    // The newest decision at the current fold: what the approval question reads for a settled
    // request, and what the answer shows wherever a person was asked.
    Map<String, ReleaseRequestApproval> decisions = new HashMap<>();
    Map<String, List<ReleaseRequestApproval>> atFold = new HashMap<>();
    if (row.mergedSha != null) {
      List<ReleaseRequestApproval> all = approvals.atFold(row.id, row.mergedSha);
      if (!all.isEmpty()) {
        decisions.put(row.id, all.get(0));
        atFold.put(row.id, all);
      }
    }
    Set<String> waived =
        row.mergedSha != null && waivers.latestFor(row.id, row.mergedSha).isPresent()
            ? Set.of(row.id)
            : Set.of();
    Map<BuildStatusLedger.VerdictKey, List<CommitBuildStatusDto>> verdicts = new HashMap<>();
    if (row.mergedSha != null) {
      verdicts.put(
          new BuildStatusLedger.VerdictKey(row.repoId, row.mergedSha),
          ledger.verdictsOf(row.repoId, row.mergedSha));
    }
    return new Page(
        List.of(row),
        Map.of(),
        Map.of(row.id, sources.listByRequest(row.id)),
        Map.of(row.repoId, implicitFor(row.repoId)),
        releasedById,
        decisions,
        atFold,
        Map.of(row.repoId, automationsApply(row.repoId)),
        waived,
        verdicts,
        Map.of(row.id, pipelineRuns.runsOf(row.id)),
        mainBranches(repoIds),
        existingRepositories(repoIds),
        successorsOf(List.of(row)),
        gates.stored(repoIds),
        ReleasePipelineAssembler.DeployReach.ASK,
        Map.of(row.id, upstreamRequests.forOne(row)),
        queuedBehindOf(List.of(row)),
        queuedNextOf(List.of(row.id)),
        featureFreezes(repoIds),
        Map.of(row.id, participants.principalsOf(row.id)),
        movesOf(Map.of(row.id, sourceMoves.listOf(row.id))));
  }

  /**
   * The moves of a page as the API answers them (qits-1665), each request's oldest first, with the
   * qualified ids of the requests they name read in one query. Inside the caller's transaction.
   */
  private Map<String, List<ReleaseRequestSourceMoveDto>> movesOf(
      Map<String, List<ReleaseRequestSourceMove>> moves) {
    if (moves.values().stream().allMatch(List::isEmpty)) {
      return Map.of();
    }
    Set<String> named = new LinkedHashSet<>();
    moves.values().stream()
        .flatMap(List::stream)
        .forEach(
            move -> {
              named.add(move.fromRequestId);
              named.add(move.toRequestId);
            });
    Map<String, String> qualified = requests.qualifiedIdsOf(named);
    Map<String, List<ReleaseRequestSourceMoveDto>> answer = new HashMap<>();
    moves.forEach(
        (requestId, rows) ->
            answer.put(
                requestId,
                rows.stream()
                    .map(
                        move ->
                            new ReleaseRequestSourceMoveDto(
                                move.branch,
                                qualified.get(move.fromRequestId),
                                qualified.get(move.toRequestId),
                                move.movedBy,
                                move.reason,
                                move.movedAt))
                    .toList()));
    return answer;
  }

  /** Each queued row's active request's qualified id, keyed by its uuid (epic qits-1580). */
  private Map<String, String> queuedBehindOf(List<ReleaseRequest> rows) {
    Set<String> behind =
        rows.stream()
            .map(row -> row.queuedBehind)
            .filter(java.util.Objects::nonNull)
            .collect(Collectors.toSet());
    return behind.isEmpty() ? Map.of() : requests.qualifiedIdsOf(behind);
  }

  /** The unreleased request queued behind each of {@code ids}, keyed by that id (epic qits-1580). */
  private Map<String, ReleaseRequest> queuedNextOf(List<String> ids) {
    Map<String, ReleaseRequest> next = new HashMap<>();
    for (ReleaseRequest queued : requests.listQueuedBehindAny(ids)) {
      next.putIfAbsent(queued.queuedBehind, queued);
    }
    return next;
  }

  /**
   * Each distinct repository's feature freeze (epic qits-1580), read off its stored columns — its
   * own {@code release_feature_freeze} and its project's — and never off the git host: {@code
   * ReleaseGates} keeps the repository's column current whenever it reads its main.
   */
  private Map<String, FeatureFreezeThreshold> featureFreezes(Set<String> repoIds) {
    Map<String, FeatureFreezeThreshold> freezes = new HashMap<>();
    repoIds.forEach(
        repoId ->
            freezes.put(
                repoId,
                FeatureFreezeThreshold.of(repositories.findByIdOptional(repoId).orElse(null))));
    return freezes;
  }

  private Map<String, String> mainBranches(Set<String> repoIds) {
    Map<String, String> mains = new LinkedHashMap<>();
    repoIds.forEach(repoId -> mains.put(repoId, mainOf(repoId)));
    return mains;
  }

  private Set<String> existingRepositories(Set<String> repoIds) {
    // The same lookups mainBranches just made: the session answers them without a second query.
    return repoIds.stream()
        .filter(repoId -> repositories.findByIdOptional(repoId).isPresent())
        .collect(Collectors.toUnmodifiableSet());
  }

  /** Each superseded row's successor's qualified id, keyed by the successor's uuid; one query. */
  private Map<String, String> successorsOf(List<ReleaseRequest> rows) {
    Set<String> successorIds =
        rows.stream()
            .map(row -> row.supersededBy)
            .filter(java.util.Objects::nonNull)
            .collect(Collectors.toSet());
    return successorIds.isEmpty() ? Map.of() : requests.qualifiedIdsOf(successorIds);
  }

  /**
   * The rows of a {@link #loadPage loaded page} as the API answers them — <b>outside</b> any
   * transaction, and <b>asking neither the git host nor the mirror</b> (qits-1201): everything here
   * is the page's rows plus computation in memory. A single read's deployment is the one call left
   * ({@code DeployReach.ASK}); a list makes none at all.
   *
   * <p>The gate sets come from {@link ReleaseGates#forDisplay}: once per <b>distinct</b> repository
   * (it cannot differ within one, being read from that repository's main), answered from memory or
   * from the set stored per repository, and refreshed behind the page in the background where that
   * is stale, missing or from before main last moved. Before qits-1201 a repository with nothing in
   * memory — every repository after a restart, and the one whose main had just moved — was read at
   * qits-githost on the page's own thread.
   *
   * <p>The approval question is asked per request, because it depends on what each fold changes. A
   * settled request reads nothing more. An open one's content half is the reasons {@link
   * ApprovalContentRecorder} stored on the row for its current fold; a row whose stored fold is not
   * its current one is handed to the recorder (in the background, once per fold however many pages
   * meet it) and shown as {@link ApprovalContentRecorder#NOT_YET_READ} — approval required, the
   * same fail-closed answer an unreadable fold has always had — until the reading lands. Before
   * qits-1201 that read was qits-1203's {@code DisplayApprovals}, which ran the git work on the
   * page's thread whenever its memory missed.
   *
   * <p><b>The suite reads synchronously</b> ({@code display-reads-synchronously}): there every
   * open fold is read on this thread ({@link ApprovalContentRecorder#readNow}), so a test that scripts
   * a fold's content and lists right after sees what it scripted. The caller's thread runs under a
   * request context activated here when it has none: {@link CommitService} reads a repository row
   * outside any transaction, as it does on its own doors.
   */
  private List<ReleaseRequestDto> render(Page page) {
    Map<String, ReleaseGates.GateSet> gateSets =
        gates.forDisplay(page.mainBranchByRepo(), page.storedGateSets());
    Map<String, List<ApprovalRequirement>> approvalRequired =
        contentRecorder.displayReadsSynchronously()
            ? withRequestContext(() -> approvalRequirements(page, gateSets))
            : approvalRequirements(page, gateSets);
    // The items read each work item live (qits-1673), once per distinct branch on the page.
    Map<String, Optional<ReleaseRequestWorkItemDto>> workItemsSeen = new HashMap<>();
    return page.rows().stream()
        .map(
            row -> {
              List<ApprovalRequirement> requirements =
                  approvalRequired.getOrDefault(row.id, List.of());
              ApprovalView approval =
                  approvalView(
                      requirements,
                      displayStanding(
                          requirements,
                          page.atFold().getOrDefault(row.id, List.of()),
                          page.named().getOrDefault(row.id, List.of())));
              ReleasedTagPendingMerge released = page.released().get(row.id);
              return dto(
                  row,
                  page.currentNames().getOrDefault(row.repoId, row.repoName),
                  page.named().getOrDefault(row.id, List.of()),
                  page.implicit().getOrDefault(row.repoId, List.of()),
                  released,
                  approval,
                  gateReport(
                      row,
                      gateSets.getOrDefault(
                          row.repoId, ReleaseGates.GateSet.unknown("no gate set was resolved")),
                      approval,
                      automationsOf(
                          row,
                          page.automationsApplyTo().getOrDefault(row.repoId, false),
                          page.waived().contains(row.id)),
                      row.mergedSha == null
                          ? List.of()
                          : page.verdicts()
                              .getOrDefault(
                                  new BuildStatusLedger.VerdictKey(row.repoId, row.mergedSha),
                                  List.of()),
                      released,
                      page.phaseRuns().getOrDefault(row.id, List.of()),
                      page.reach(),
                      page.upstream().getOrDefault(row.id, GateSubject.Upstreams.NOT_READ)),
                  row.supersededBy == null ? null : page.successors().get(row.supersededBy),
                  row.queuedBehind == null ? null : page.queuedBehind().get(row.queuedBehind),
                  page.queuedNext().get(row.id),
                  page.featureFreezes().getOrDefault(row.repoId, FeatureFreezeThreshold.PLATFORM),
                  page.participants().getOrDefault(row.id, List.of()),
                  items.items(
                      page.named().getOrDefault(row.id, List.of()),
                      page.mainBranchByRepo().getOrDefault(row.repoId, DEFAULT_MAIN),
                      workItemsSeen),
                  page.moves().getOrDefault(row.id, List.of()));
            })
        .toList();
  }

  private Map<String, List<ApprovalRequirement>> approvalRequirements(
      Page page, Map<String, ReleaseGates.GateSet> gateSets) {
    return approvalRequirements(page.rows(), page.decisions(), page.existingRepos(), gateSets);
  }

  /**
   * <b>A display's approval state for each of {@code rows}, and nothing else of the read</b>
   * (qits-1873): {@link ReleaseRequestDto#approvalState()} exactly as {@link #listByProject} and
   * {@link #get} answer it — the same gate sets ({@link ReleaseGates#forDisplay}), the same content
   * half ({@link #approvalRequirements(List, Map, Set, Map)}), the same standing ({@link
   * #displayStanding}) — for a reader that names requests but draws none of them, such as the
   * wrapper-closings read. Derived on every call and never stored, for the approval gate's own
   * reason. Like every display read it asks the git host nothing on the caller's thread outside the
   * suite (whose {@code display-reads-synchronously} reads there, as it does for the list).
   *
   * <p>The decisions, sources and repositories are read in one transaction of its own, so the caller
   * must not be inside one. Keyed by request id; an empty {@code rows} answers an empty map.
   */
  public Map<String, ReleaseRequest.ApprovalState> approvalStates(
      java.util.Collection<ReleaseRequest> rows) {
    if (rows.isEmpty()) {
      return Map.of();
    }
    List<ReleaseRequest> all = List.copyOf(rows);
    Set<String> repoIds = new LinkedHashSet<>();
    all.forEach(row -> repoIds.add(row.repoId));
    record Read(
        Map<String, ReleaseRequestApproval> decisions,
        Map<String, List<ReleaseRequestApproval>> atFold,
        Map<String, List<ReleaseRequestSource>> named,
        Map<String, String> mainBranchByRepo,
        Set<String> existingRepos,
        Map<String, ReleaseGates.Stored> storedGateSets) {}
    Read read =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Map<String, String> folds =
                      all.stream()
                          .filter(row -> row.mergedSha != null)
                          .collect(
                              Collectors.toMap(row -> row.id, row -> row.mergedSha, (a, b) -> a));
                  return new Read(
                      approvals.currentForEach(folds),
                      approvals.atFoldForEach(folds),
                      sources.listByRequests(all.stream().map(row -> row.id).toList()).stream()
                          .collect(Collectors.groupingBy(source -> source.requestId)),
                      mainBranches(repoIds),
                      existingRepositories(repoIds),
                      gates.stored(repoIds));
                });
    Map<String, ReleaseGates.GateSet> gateSets =
        gates.forDisplay(read.mainBranchByRepo(), read.storedGateSets());
    Map<String, List<ApprovalRequirement>> required =
        contentRecorder.displayReadsSynchronously()
            ? withRequestContext(
                () -> approvalRequirements(all, read.decisions(), read.existingRepos(), gateSets))
            : approvalRequirements(all, read.decisions(), read.existingRepos(), gateSets);
    Map<String, ReleaseRequest.ApprovalState> states = new LinkedHashMap<>();
    for (ReleaseRequest row : all) {
      List<ApprovalRequirement> requirements = required.getOrDefault(row.id, List.of());
      states.put(
          row.id,
          approvalView(
                  requirements,
                  displayStanding(
                      requirements,
                      read.atFold().getOrDefault(row.id, List.of()),
                      read.named().getOrDefault(row.id, List.of())))
              .state());
    }
    return states;
  }

  /**
   * The approval standing a display reads: {@code requirements} matched against every decision at
   * the fold, the request's source authors excluded where a requirement says so. One place, so the
   * release-request read and {@link #approvalStates} can never stand differently on one fold.
   */
  private ApprovalStanding displayStanding(
      List<ApprovalRequirement> requirements,
      List<ReleaseRequestApproval> atFold,
      List<ReleaseRequestSource> named) {
    return ApprovalStanding.of(
        requirements,
        atFold,
        Set.copyOf(ApprovalNotices.authorsOf(named)),
        approvalRoles::rolesOf);
  }

  /**
   * Each of {@code rows}' approval requirements as a display answers them: the gate set, a settled
   * request's recorded approval out of {@code decisions}, and an open fold's content half — stored,
   * or read now in the suite — for a repository in {@code existingRepos}.
   */
  private Map<String, List<ApprovalRequirement>> approvalRequirements(
      List<ReleaseRequest> rows,
      Map<String, ReleaseRequestApproval> decisions,
      Set<String> existingRepos,
      Map<String, ReleaseGates.GateSet> gateSets) {
    boolean synchronous = contentRecorder.displayReadsSynchronously();
    // Read once per fold in the page, however many rows share it (the suite's synchronous path).
    Map<ApprovalContentRecorder.Fold, List<ApprovalRequirement>> readNow = new HashMap<>();
    Map<String, List<ApprovalRequirement>> required = new HashMap<>();
    for (ReleaseRequest row : rows) {
      ReleaseGates.GateSet set =
          gateSets.getOrDefault(
              row.repoId, ReleaseGates.GateSet.unknown("no gate set was resolved"));
      ReleaseRequestApproval decision = decisions.get(row.id);
      ReleaseRequestApproval recorded =
          decision != null && decision.decision == ReleaseRequestApproval.Decision.APPROVED
              ? decision
              : null;
      List<ApprovalRequirement> content = List.of();
      // Only an open request on a fold of a repository that still exists has a content half.
      if (!ApprovalPolicy.isSettled(row.state)
          && row.mergedSha != null
          && !row.mergedSha.isBlank()
          && existingRepos.contains(row.repoId)) {
        if (synchronous) {
          content =
              readNow.computeIfAbsent(
                  new ApprovalContentRecorder.Fold(row.repoId, row.mergedSha),
                  fold -> contentRecorder.readNow(fold.repoId(), fold.mergedSha()));
        } else {
          java.util.Optional<List<ApprovalRequirement>> stored =
              ApprovalContentRecorder.storedFor(row);
          if (stored.isPresent()) {
            content = stored.get();
          } else {
            contentRecorder.enqueue(row.repoId, row.mergedSha);
            content = ApprovalContentRecorder.notYetRead();
          }
        }
      }
      required.put(
          row.id,
          approvalPolicy.requirementsForDisplay(
              set,
              row.state,
              ApprovalPolicy.isSettled(row.state) ? recorded : null,
              content,
              row.projectId));
    }
    return required;
  }

  /** Runs {@code work} under a request context, activating one only where the caller has none. */
  private static <T> T withRequestContext(java.util.function.Supplier<T> work) {
    io.quarkus.arc.ManagedContext context = io.quarkus.arc.Arc.container().requestContext();
    if (context.isActive()) {
      return work.get();
    }
    context.activate();
    try {
      return work.get();
    } finally {
      context.terminate();
    }
  }

  /**
   * What each of this request's gates says, as the read answers it.
   *
   * <p>Nothing here decides anything: every state is read back off what the gate already settled —
   * the ledger for CI, the approval row for a person's yes, and the released tag's merge for the
   * deployment. That is what keeps the report from becoming a second, disagreeing evaluation.
   *
   * <ul>
   *   <li><b>CI</b> — the request's own newest run ({@code CiVerdicts}, qits-1266: its QA runs on
   *       its backing branch and its tag build, never {@code main}'s or another request's run on
   *       the same commit): red is FAILED (and has already rejected the request), green PASSED,
   *       none PENDING, on an open and a concluded request alike. The
   *       {@code verdicts} handed in are the whole commit's; the gate does the filtering, the
   *       same filtering {@link #evaluate} decides by. The active-run probe is deliberately not
   *       asked here: it narrows the gate rather than answering it, and a read must not make an
   *       HTTP call per row.
   *   <li><b>Approval</b> — the decision at this fold. WAITING is PENDING, a decline is FAILED.
   *   <li><b>Publish</b> — the released tag's own release run, read off {@code publish_state}. It is
   *       the one gate whose <em>membership</em> is not in the gate set this class resolved: it is
   *       configured by the released tree rather than by {@code main} (see {@link ReleaseGates}'
   *       "Configured at the tag"), so a release that declares one is what puts the kind in the set
   *       here, through {@link ReleaseGates.GateSet#with}. A request that has not released reports
   *       no publish gate at all, because nothing has yet declared one.
   *   <li><b>Deployment</b> — PASSED when the released tag has reached {@code main}, which is what
   *       "the deployment is live" means here, and PENDING until then. On a request that has not
   *       released there is nothing yet to deploy, so it is PENDING too.
   * </ul>
   *
   * <p><b>Each gate is a {@code control.gate.ReleaseGate} class</b> and {@link ReleaseGateEvaluator}
   * asks them all once. The list above is what those classes say; this method only gathers their
   * inputs, batched by the caller.
   *
   * <p><b>It answers the same gates three times and decides them once.</b> {@code qualityGates} is
   * the generic shape a page draws; the flat {@code gates} list is the deprecated surface it always
   * was; the pipeline block is that same list <em>placed</em> between the phases each gate
   * separates, plus the phase runs themselves. One evaluation feeds all three, which is the whole
   * reason the placement is done here rather than by a second reader: two readings of one gate that
   * shared no computation would be free to disagree.
   *
   * @param phaseRuns this request's mirrored phase runs, newest transition first — empty for a
   *     request open across the cutover, which is what makes the pipeline block absent rather than
   *     empty. Read-only, and read by nothing above.
   * @param reach whether this read may ask qits-deployments for the pipeline's third phase — {@code
   *     ASK} on the single-request read and {@code LIST_READ} on every list, because that listing is
   *     keyed per {@code (repoId, version)} and cannot be batched. It reaches nothing but the
   *     assembler: no gate is decided differently either way.
   */
  private GateView gateReport(
      ReleaseRequest row,
      ReleaseGates.GateSet set,
      ApprovalView approval,
      AutomationView automations,
      List<CommitBuildStatusDto> verdicts,
      ReleasedTagPendingMerge released,
      List<ReleasePipelineRun> phaseRuns,
      ReleasePipelineAssembler.DeployReach reach,
      GateSubject.Upstreams upstream) {
    // Every gate class answers once; the two deprecated shapes below are that one answer.
    GateSubject subject =
        new GateSubject(
            row,
            set,
            new GateSubject.Approval(
                approval.required(),
                approval.state(),
                approval.gateActor(),
                approval.decidedAt(),
                approval.gateNote(),
                approval.openDetail()),
            new GateSubject.Automations(
                automations.applies(), automations.gate(), automations.rows()),
            verdicts,
            released,
            deploymentOf(set, released, reach),
            upstream);
    List<ReleaseGateEvaluator.Evaluated> evaluated = gateEvaluator.evaluate(subject);
    // Gate 3 holds this fold (epic qits-897) — as evaluate() decides it: the gate says PENDING, on a
    // fold not yet announced preRun=DONE. While it holds, the pre-run reads PENDING and the QA phase
    // WAITING_FOR_PRE_RUN, because the gate stands at pre-run-qa and QA has not been asked for. An
    // interrupted fold is held only by its recorded interrupters (qits-1872); the gate reads that
    // off the row itself, so this needs nothing of its own.
    boolean upstreamHeld =
        row.mergedSha != null
            && !row.mergedSha.equals(row.qaAnnouncedSha)
            && evaluated.stream()
                .anyMatch(
                    one ->
                        UpstreamInFlightGate.KIND.equals(one.gate().kind())
                            && UpstreamInFlightGate.holds(one.evaluation()));
    // The deprecated gates[] and pipeline.gates[] carry the five kinds ReleaseGates.Kind names, in
    // the same order and with the same details they always had.
    List<ReleaseGates.Gate> decided = LegacyGates.of(evaluated, subject);
    return new GateView(
        decided.stream()
            .map(
                gate ->
                    new ReleaseGateDto(
                        gate.kind().name(),
                        gate.state().name(),
                        gate.kind() == ReleaseGates.Kind.APPROVAL ? approval.detail() : null))
            .toList(),
        automations.rows(),
        pipelineAssembler.assemble(
            phaseRuns,
            decided,
            gateDetails(set, released, approval),
            released,
            row.mergedSha,
            reach,
            // QA waits for the pre-run (qits-1133): only a request still before its tag, on a
            // fold, whose automations are not fresh or waived there — PENDING, or REJECTED by the
            // automations themselves (qits-1199), where no QA was ever asked for either.
            (row.state == ReleaseRequest.State.PENDING
                    || (row.state == ReleaseRequest.State.REJECTED
                        && AutomationsGate.KIND.equals(row.rejectingGate)))
                && row.mergedSha != null
                && (!automations.preRunDone() || upstreamHeld)),
        evaluated.stream().map(ReleaseGateEvaluator::toDto).toList(),
        upstreamHeld && automations.preRunDone() ? PRE_RUN_PENDING : automations.preRun());
  }

  /**
   * What qits-deployments says about the released version, for the rollback gate. Asked only on a
   * single-request read ({@code ASK}), of a released version whose repository declares a
   * deployment: a list read would be one call per row with nothing to batch. The pipeline
   * assembler asks the same question for the deploy phase; the two answers are read separately.
   */
  private GateSubject.Deployment deploymentOf(
      ReleaseGates.GateSet set,
      ReleasedTagPendingMerge released,
      ReleasePipelineAssembler.DeployReach reach) {
    if (reach != ReleasePipelineAssembler.DeployReach.ASK
        || released == null
        || released.tagName == null
        || released.tagName.isBlank()
        || !set.requires(ReleaseGates.Kind.DEPLOYMENT)
        || !deploymentRequests.isResolvable()) {
      return GateSubject.Deployment.NOT_ASKED;
    }
    Optional<List<DeploymentRequests.DeploymentRequestView>> answered;
    try {
      answered = deploymentRequests.get().forRelease(released.repoId, released.tagName);
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not read the deployment of %s %s for its rollback gate: %s",
          released.repoId, released.tagName, e.toString());
      answered = Optional.empty();
    }
    if (answered == null || answered.isEmpty()) {
      return GateSubject.Deployment.COULD_NOT_ASK;
    }
    if (answered.get().isEmpty()) {
      return GateSubject.Deployment.NOTHING_YET;
    }
    DeploymentRequests.DeploymentRequestView newest = answered.get().get(0);
    GateSubject.Deployment deployment =
        GateSubject.Deployment.newest(
            newest.id(), newest.status(), newest.held(), newest.declinedAt(), newest.declinedBy());
    if (newest.variants().isEmpty()) {
      return deployment;
    }
    return deployment.withVariants(variantChecksOf(released));
  }

  /**
   * One gate check per variant the release declares (qits-2296), read from qits-deployments' listing
   * with variants — asked only where the newest main request declares any, so a release without
   * variants costs no second call and answers the checks it always did. A listing that could not
   * be read answers one UNKNOWN check rather than none, so a declared variant never silently drops
   * out of the gate.
   */
  private List<eu.wohlben.qits.projects.control.gate.GateCheck> variantChecksOf(
      ReleasedTagPendingMerge released) {
    Optional<List<DeploymentRequests.DeploymentRequestView>> rows;
    try {
      rows = deploymentRequests.get().forReleaseWithVariants(released.repoId, released.tagName);
    } catch (RuntimeException e) {
      rows = Optional.empty();
    }
    if (rows == null || rows.isEmpty()) {
      return List.of(
          new eu.wohlben.qits.projects.control.gate.GateCheck(
              "Variants of " + released.tagName,
              ReleaseGates.State.UNKNOWN.name(),
              "qits-deployments could not be asked about the variants",
              null));
    }
    return ReleaseDeploymentVerdict.of(rows.get()).variants().stream()
        .map(
            variant ->
                new eu.wohlben.qits.projects.control.gate.GateCheck(
                    variant.applicationName(),
                    switch (variant.state()) {
                      case LIVE -> ReleaseGates.State.PASSED.name();
                      case FAILED -> ReleaseGates.State.FAILED.name();
                      case PENDING -> ReleaseGates.State.PENDING.name();
                    },
                    variant.status() == null ? "No deployment yet" : variant.status(),
                    null))
        .toList();
  }

  /**
   * The automations gate as a <b>read</b> answers it: whether it holds this request at all, its
   * state, and the rows behind it.
   *
   * @param applies whether the gate holds this request's repository — see {@link #automationsApply}
   * @param gate PASSED when fresh at the current fold or waived there, FAILED on a FAILED note,
   *     UNKNOWN on an UNKNOWN one that carries a reason (no answer to read), PENDING otherwise —
   *     an UNKNOWN the far side answered included, since a kind is still being decided (qits-2571)
   * @param rows the ledger's rows as the DTO carries them, or null where nothing is on record
   */
  private record AutomationView(
      boolean applies, ReleaseGates.State gate, List<ReleaseAutomationDto> rows, String preRun) {

    /** Whether the pre-run is done at the current fold — PASSED or WAIVED. */
    boolean preRunDone() {
      return PRE_RUN_PASSED.equals(preRun) || PRE_RUN_WAIVED.equals(preRun);
    }
  }

  /** {@link ReleasePreRunDto}'s words. */
  static final String PRE_RUN_PENDING = "PENDING";

  static final String PRE_RUN_RUNNING = "RUNNING";
  static final String PRE_RUN_FAILED = "FAILED";
  static final String PRE_RUN_PASSED = "PASSED";
  static final String PRE_RUN_WAIVED = "WAIVED";

  /** The ledger's failure as the DTO carries it; null stays null. A WAIVED row keeps it too. */
  private static ReleaseAutomationFailureDto failureOf(AutomationLedger.Failure failure) {
    return failure == null
        ? null
        : new ReleaseAutomationFailureDto(
            failure.stepIndex(), failure.image(), failure.exitCode(), failure.excerpt());
  }

  /**
   * Read the automations gate for one request off the ledger and the waiver, deciding nothing.
   *
   * <p><b>A request past its gates with no note reports PASSED</b>: a note is dropped when its
   * request settles, and a READY, RELEASED, FINALIZED, OBSOLETE or failed-at-execution request got
   * there only by passing this gate (or from before it existed), so reporting it PENDING would
   * claim a wait that is over. Every other state with no note is PENDING — not asked yet, or asked
   * by a process that has since restarted.
   */
  private AutomationView automationsOf(ReleaseRequest row, boolean applies, boolean waived) {
    AutomationLedger.Note note = automationLedger.noteFor(row.id).orElse(null);
    boolean current = note != null && row.mergedSha != null && row.mergedSha.equals(note.foldSha());
    List<ReleaseAutomationDto> rows =
        note == null
            ? null
            : note.automations().stream()
                .map(
                    entry ->
                        new ReleaseAutomationDto(
                            entry.kind(),
                            entry.label(),
                            current && waived && !AutomationLedger.holdsNothing(entry.state())
                                ? "WAIVED"
                                : entry.state(),
                            note.foldSha(),
                            entry.newestRunId(),
                            entry.branch(),
                            AutomationLedger.DEFERRED.equals(entry.state()) && entry.detail() == null
                                ? AutomationLedger.DEFERRED_SENTENCE
                                : entry.detail(),
                            entry.updatedAt(),
                            failureOf(entry.failure())))
                .toList();
    String preRun = preRunOf(row, applies, waived, current ? note : null);
    if (!applies) {
      return new AutomationView(false, null, rows, preRun);
    }
    ReleaseGates.State gate;
    if (waived || (current && note.state() == AutomationLedger.State.FRESH)) {
      gate = ReleaseGates.State.PASSED;
    } else if (current) {
      gate =
          switch (note.state()) {
            case FAILED -> ReleaseGates.State.FAILED;
            // An UNKNOWN the far side answered (no detail) is a kind still being decided, not an
            // unreadable gate: PENDING, as {@link #automationDetail} says it (qits-2571).
            case UNKNOWN ->
                note.detail() == null ? ReleaseGates.State.PENDING : ReleaseGates.State.UNKNOWN;
            default -> ReleaseGates.State.PENDING;
          };
    } else if (row.state == ReleaseRequest.State.READY
        || row.state == ReleaseRequest.State.RELEASED
        || row.state == ReleaseRequest.State.FINALIZED
        || row.state == ReleaseRequest.State.OBSOLETE
        || row.state == ReleaseRequest.State.FAILED) {
      // OBSOLETE too (qits-1266): only a RELEASED request is ever made obsolete, so it passed this
      // gate exactly as a FINALIZED one did, and reading it PENDING claimed a wait that never was.
      gate = ReleaseGates.State.PASSED;
    } else {
      gate = ReleaseGates.State.PENDING;
    }
    return new AutomationView(true, gate, rows, preRun);
  }

  /**
   * The pre-run's state for {@link ReleasePreRunDto} — read, never decided: the same ledger note
   * and waiver the gate reads, plus {@code qa_announced_sha} where the ledger has nothing to say.
   *
   * @param note the ledger's note about the request's CURRENT fold, or null where there is none
   */
  private static String preRunOf(
      ReleaseRequest row, boolean applies, boolean waived, AutomationLedger.Note note) {
    if (row.mergedSha == null) {
      return PRE_RUN_PENDING;
    }
    if (!applies) {
      // No automation gates this repository: there is no pre-run to wait for.
      return PRE_RUN_PASSED;
    }
    if (note != null && note.state() == AutomationLedger.State.FRESH) {
      return PRE_RUN_PASSED;
    }
    if (waived) {
      return PRE_RUN_WAIVED;
    }
    if (note != null) {
      return switch (note.state()) {
        case FAILED -> PRE_RUN_FAILED;
        // An UNKNOWN the far side answered is a kind still being settled beside the others
        // (qits-2571), so a kind running there reads RUNNING as it would on a PENDING note; one
        // this side wrote for want of an answer (a detail) knows nothing current, and stays PENDING.
        case UNKNOWN, PENDING ->
            (note.state() == AutomationLedger.State.PENDING || note.detail() == null)
                    && note.automations().stream()
                    .anyMatch(
                        entry ->
                            "REQUESTED".equals(entry.state())
                                || "RUNNING".equals(entry.state())
                                || "COMMITTED".equals(entry.state()))
                ? PRE_RUN_RUNNING
                : PRE_RUN_PENDING;
        default -> PRE_RUN_PENDING;
      };
    }
    // No note about this fold. The column says whether its pre-run was already found done (the
    // ledger is memory and a restart empties it); a request past its gates got there through it.
    if (row.mergedSha.equals(row.qaAnnouncedSha)
        || row.state == ReleaseRequest.State.READY
        || row.state == ReleaseRequest.State.RELEASED
        || row.state == ReleaseRequest.State.FINALIZED
        || row.state == ReleaseRequest.State.OBSOLETE
        || row.state == ReleaseRequest.State.FAILED) {
      return PRE_RUN_PASSED;
    }
    return PRE_RUN_PENDING;
  }

  /**
   * A sentence per gate, where the path that already answered the gate already has one — sourced,
   * never invented, because nothing here may evaluate a gate to produce prose about it.
   *
   * <p>Three gates can say something and no fourth one can. The <b>publish</b> gate's sentence is
   * {@code released_tag_pending_merge.publish_detail}, which is where a publish run that never
   * reports is made audible once a window; the <b>approval</b> gate's is {@link ApprovalPolicy}'s
   * reason for asking a person at all; an <b>unknown</b> gate set's is the set's own reason for not
   * having been readable, which is the one case where the sentence is about the gate having no
   * answer rather than about its answer. CI carries none: its sentence today is the request's own
   * {@code detail}, one field up, and copying it onto a gate would be the same words in two places
   * free to drift.
   */
  private static Map<ReleaseGates.Kind, String> gateDetails(
      ReleaseGates.GateSet set, ReleasedTagPendingMerge released, ApprovalView approval) {
    Map<ReleaseGates.Kind, String> details = new java.util.EnumMap<>(ReleaseGates.Kind.class);
    if (!set.known() && set.detail() != null) {
      for (ReleaseGates.Kind kind : ReleaseGates.Kind.values()) {
        details.put(kind, set.detail());
      }
      return details;
    }
    if (released != null
        && released.publishDetail != null
        && !released.publishDetail.isBlank()) {
      details.put(ReleaseGates.Kind.PUBLISH, released.publishDetail);
    }
    if (approval.detail() != null) {
      details.put(ReleaseGates.Kind.APPROVAL, approval.detail());
    }
    return details;
  }

  /**
   * One evaluation of a request's gates, in the two shapes the answer is published in.
   *
   * <p>A record rather than two calls because the two <b>must</b> come from one evaluation: the flat
   * list is the surface every existing reader draws and the block is the same gates placed between
   * the phases they separate, so computing them separately would be two readings of one fact.
   *
   * @param pipeline null where the pipeline cannot be drawn — see {@code
   *     ReleasePipelineAssembler}'s "Absent is not empty"
   */
  private record GateView(
      List<ReleaseGateDto> gates,
      List<ReleaseAutomationDto> automations,
      ReleasePipelineDto pipeline,
      List<ReleaseQualityGateDto> qualityGates,
      String preRun) {}

  /**
   * The approval gate as a <b>read</b> answers it: whether a person had to be asked, what the newest
   * decision at this request's current fold was, and who made it. Derived on every read out of the
   * policy and the approval table, never out of the request row, because there is nothing about it
   * on the request row — see the approval gate in this class's javadoc.
   *
   * <p>{@code detail} is the policy's reason for asking at all, null where nobody is asked.
   *
   * <p>It is a record rather than six parameters threaded through {@link #dto} because both callers
   * compute the same six things and only the number of queries differs, and because the invariant
   * worth holding in one place is that {@code state} and the three decision fields can never
   * disagree: they are made from the one decision or from its absence, together.
   */
  private record ApprovalView(
      boolean required,
      ReleaseRequest.ApprovalState state,
      String actor,
      Instant decidedAt,
      String note,
      String detail,
      String gateActor,
      String gateNote,
      String openDetail,
      List<ApprovalRequirementDto> requirements) {}

  /**
   * The approval as a read answers it (epic qits-1038): the requirements with what satisfied each,
   * and the older fields derived from them.
   *
   * <ul>
   *   <li>{@code required}: the list is not empty; {@code state}: {@link ApprovalStanding#state()}.
   *   <li>{@code actor}/{@code decidedAt}/{@code note}: the newest decision at the fold, by anybody —
   *       null together where there is none, and where nothing is required: a policy that stopped
   *       requiring approval must not leave the answer looking like somebody is still gating on it.
   *   <li>{@code detail}: every requirement's sentence joined with {@code "; "} — the deprecated
   *       single reason, unchanged in shape; a settled request's {@code recorded} requirement adds
   *       none, so it is null there as it always was.
   *   <li>{@code gateActor}/{@code gateNote}: whose decision the gate reports — the decline that
   *       holds the fold where there is one, else the newest decision.
   *   <li>{@code openDetail}: what the gate says while it waits — each open requirement with the
   *       roles it admits.
   * </ul>
   */
  private ApprovalView approvalView(
      List<ApprovalRequirement> requirements, ApprovalStanding standing) {
    if (requirements.isEmpty()) {
      return new ApprovalView(
          false,
          ReleaseRequest.ApprovalState.NOT_REQUIRED,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          List.of());
    }
    // A settled request's recorded approval speaks for itself: no sentence, as before the list.
    String detail =
        requirements.stream()
            .filter(requirement -> !ApprovalPolicy.RECORDED_ID.equals(requirement.id()))
            .map(ApprovalRequirement::sentence)
            .collect(Collectors.joining("; "));
    if (detail.isEmpty()) {
      detail = null;
    }
    ReleaseRequestApproval newest = standing.newest();
    ReleaseRequestApproval reported = standing.decline() != null ? standing.decline() : newest;
    List<ApprovalRequirementDto> dtos =
        standing.entries().stream()
            .map(
                entry ->
                    new ApprovalRequirementDto(
                        entry.requirement().id(),
                        entry.requirement().reason(),
                        approvalRoles.renderAll(entry.requirement().admits()),
                        entry.requirement().excludesAuthors(),
                        entry.requirement().detail(),
                        entry.satisfied(),
                        entry.satisfied()
                            ? new ApprovalRequirementDto.SatisfiedBy(
                                entry.satisfiedBy().actor,
                                approvalRoles.renderAll(entry.roles()),
                                entry.satisfiedBy().decidedAt)
                            : null))
            .toList();
    return new ApprovalView(
        true,
        standing.state(),
        newest == null ? null : newest.actor,
        newest == null ? null : newest.decidedAt,
        newest == null ? null : newest.note,
        detail,
        reported == null ? null : reported.actor,
        reported == null ? null : reported.note,
        standing.open().isEmpty() ? detail : openWithRoles(standing.open()),
        dtos);
  }

  /**
   * What a DECLINED request says, and it names the person: a machine gate's sentence is about a run,
   * and this one is about somebody's judgement, so the actor is the first thing in it. The note is
   * appended only where there is one — a decline with nothing said reads as the bare fact rather
   * than as a sentence with an empty tail.
   */
  private static String declinedDetail(ReleaseRequestApproval decision) {
    String note = decision.note == null ? null : decision.note.trim();
    return "Declined by "
        + decision.actor
        + (note == null || note.isEmpty() ? "" : ": " + note);
  }

  /**
   * What a request held by open approval requirements says. Where only a person may satisfy every
   * one of them the sentence is the one it has always been; otherwise it names each open
   * requirement and whom it admits, because "a person" would be wrong.
   */
  private String waitingForApproval(String mergedSha, List<ApprovalRequirement> open) {
    if (open.stream().allMatch(ApprovalRequirement::personOnly)) {
      return "Waiting for a person to approve " + shortSha(mergedSha);
    }
    return "Waiting for approval of " + shortSha(mergedSha) + ": " + openWithRoles(open);
  }

  /** Each open requirement's sentence and the roles it admits, joined. */
  private String openWithRoles(List<ApprovalRequirement> open) {
    return open.stream()
        .map(
            requirement ->
                requirement.sentence()
                    + " ("
                    + String.join(", ", approvalRoles.renderAll(requirement.admits()))
                    + (requirement.excludesAuthors() ? ", not the request's authors" : "")
                    + ")")
        .collect(Collectors.joining("; "));
  }

  private List<ReleasedTagPendingMerge> implicitFor(String repoId) {
    return pendingTags.listPending(repoId);
  }

  /**
   * @param released this request's own released tag, or null where it produced none — an unreleased
   *     request, and a release made before {@code released_tag_pending_merge} existed. Both of its
   *     fields on the answer are therefore null together with it.
   * @param approval the approval gate as of this read, already derived — passed in rather than
   *     computed here so that the list path can answer a whole page in a fixed number of queries.
   * @param gates the whole gate set with each gate's state, derived the same way and for the same
   *     reason — the approval fields are one member of it, answered twice on the wire because the
   *     three approval fields are a published surface and the set is the new reading of it. It
   *     carries the pipeline block beside the flat list, because both are that one derivation: see
   *     {@link GateView}.
   * @param supersededByQualifiedId the successor's qualified id where {@code row.supersededBy} names
   *     one that still exists, else null — read for the whole page at once ({@link #successorsOf})
   *     rather than a query per OBSOLETE row.
   * @param queuedBehindQualifiedId the qualified id of the request a queued row waits behind, else
   *     null (epic qits-1580)
   * @param queuedNext the unreleased request queued behind this one, else null
   * @param featureFreeze the threshold in force for this request's repository, and its level
   * @param participants who took part, sorted (qits-1673)
   * @param requestItems what the request is about, read for this answer (qits-1673)
   * @param moves the sources moved into or out of this request, oldest first (qits-1665)
   */
  private ReleaseRequestDto dto(
      ReleaseRequest row,
      String repoName,
      List<ReleaseRequestSource> named,
      List<ReleasedTagPendingMerge> implicit,
      ReleasedTagPendingMerge released,
      ApprovalView approval,
      GateView gates,
      String supersededByQualifiedId,
      String queuedBehindQualifiedId,
      ReleaseRequest queuedNext,
      FeatureFreezeThreshold featureFreeze,
      List<String> participants,
      List<ReleaseRequestItemDto> requestItems,
      List<ReleaseRequestSourceMoveDto> moves) {
    List<ReleaseRequestSourceDto> all = new ArrayList<>();
    for (ReleaseRequestSource source : named) {
      all.add(
          new ReleaseRequestSourceDto(
              source.kind.name(),
              source.name,
              "refs/heads/" + source.name,
              false,
              source.priority == null ? null : source.priority.name(),
              source.addedBy,
              source.feature,
              source.explicitJoin));
    }
    for (ReleasedTagPendingMerge tag : implicit) {
      all.add(
          new ReleaseRequestSourceDto(
              ReleaseRequestSource.Kind.RELEASED_TAG.name(),
              tag.tagName,
              "refs/tags/" + tag.tagName,
              true,
              // An implicit source has no row and therefore no priority of its own: its urgency
              // was the release it came from, and it counts towards no max.
              null,
              // Nor an author: nobody put it on, the repository's own in-flight set did.
              null,
              // And it counts towards no freeze: a release that already happened is no work item.
              false,
              // Nor did anybody join it, explicitly or otherwise.
              false));
    }
    return new ReleaseRequestDto(
        row.id,
        row.qualifiedId,
        row.repoId,
        repoName,
        row.backingBranch(),
        List.copyOf(all),
        effectivePriorityOf(named).name(),
        row.mergedSha,
        row.state.name(),
        isUnattended(participants),
        row.gateTicketId,
        row.detail,
        approval.required(),
        approval.state().name(),
        approval.actor(),
        approval.decidedAt(),
        approval.note(),
        approval.requirements(),
        gates.gates(),
        gates.automations(),
        conflictOf(row),
        row.version,
        row.supersededBy,
        supersededByQualifiedId,
        released == null ? null : released.releasedSha,
        released == null ? null : released.mergedAt,
        row.retryable || redeployable(row, gates.qualityGates()),
        row.createdAt,
        row.updatedAt,
        gates.pipeline(),
        gates.qualityGates(),
        new ReleasePreRunDto(gates.preRun()),
        row.queuedBehind,
        queuedBehindQualifiedId,
        queuedNext == null ? null : queuedNext.id,
        queuedNext == null ? null : queuedNext.qualifiedId,
        featureFreezeOf(row, named, featureFreeze),
        participants,
        requestItems,
        List.copyOf(moves),
        row.deployHold,
        row.deployHoldBy,
        row.deployHoldAt,
        row.deployHoldReason);
  }

  /**
   * Whether {@code row} is a RELEASED request whose deployment gate is FAILED (qits-1690): the
   * deployment was rolled back or failed, the tag cannot be un-cut, and a rerun of the DEPLOY phase
   * is what finishes it — which {@code retryable} says. The column itself is about a FAILED
   * execution and is not written for this.
   */
  private static boolean redeployable(ReleaseRequest row, List<ReleaseQualityGateDto> gates) {
    return row.state == ReleaseRequest.State.RELEASED
        && gates != null
        && gates.stream()
            .anyMatch(
                gate ->
                    DeploymentRollbackGate.KIND.equals(gate.kind())
                        && ReleaseGates.State.FAILED.name().equals(gate.state()));
  }

  /**
   * Where {@code row} stands against its freeze (epic qits-1580): frozen is the active request — an
   * unreleased one queued behind nothing — holding at least the threshold's counted sources, derived
   * here and never stored. A queued request is never frozen, neither is a settled one, and nothing
   * is at a threshold of 0.
   */
  private static FeatureFreezeDto featureFreezeOf(
      ReleaseRequest row, List<ReleaseRequestSource> named, FeatureFreezeThreshold threshold) {
    int features = featureCount(named);
    boolean frozen =
        row.queuedBehind == null
            && ReleaseRequestRepository.UNRELEASED.contains(row.state)
            && threshold.freezes(features);
    return new FeatureFreezeDto(
        features, threshold.threshold(), frozen, threshold.source().name());
  }

  // ---------------------------------------------------------------------------------------------
  // Small things
  // ---------------------------------------------------------------------------------------------

  /**
   * The refs the git host is handed, in the order they become parents: the named branches as they
   * were added ({@code main} first), then the released tags still in flight, oldest first. Two
   * sources naming one commit are one head at the far side, so a duplicate costs nothing.
   */
  private static List<String> refsOf(
      List<ReleaseRequestSource> named, List<ReleasedTagPendingMerge> implicit) {
    Set<String> refs = new LinkedHashSet<>();
    named.forEach(source -> refs.add("refs/heads/" + source.name));
    implicit.forEach(tag -> refs.add("refs/tags/" + tag.tagName));
    return List.copyOf(refs);
  }

  /**
   * @param feature whether {@code branch} counts toward the freeze ({@link FeatureBranches}),
   *     classified by the caller before its transaction opened
   * @param explicitJoin whether it joined through the sources door while the request was frozen
   */
  private void addSourceRow(
      String requestId,
      String branch,
      String actor,
      ReleasePriority priority,
      boolean feature,
      boolean explicitJoin) {
    ReleaseRequestSource source = new ReleaseRequestSource();
    source.id = Ids.newId().toString();
    source.requestId = requestId;
    source.kind = ReleaseRequestSource.Kind.BRANCH;
    source.name = branch;
    source.addedAt = Instant.now();
    source.addedBy = actor;
    source.priority = priority;
    source.feature = feature;
    source.explicitJoin = explicitJoin;
    sources.persist(source);
    // Whoever a source is added for takes part, on every path that adds one — the doors, a VERIFIED
    // phase move, the hand-on after a release (qits-1673). Never removed with the source.
    participants.add(requestId, actor);
    // JOINED (qits-1719) — for every add but the default branch's, and silenced when the add is
    // a hand-on, which handOn writes as MOVED once it knows where the branch landed.
    requests.findByIdOptional(requestId).ifPresent(row -> deliveries.joined(row, branch, actor));
  }

  /**
   * The request's effective priority: the max over its <b>named</b> sources, {@code MEDIUM} where
   * it has none. Read inside whatever transaction is already open — it is one query on the same
   * datasource — and never stored, so it cannot disagree with the rows it is a max of.
   */
  private ReleasePriority effectivePriorityOf(String requestId) {
    return effectivePriorityOf(sources.listByRequest(requestId));
  }

  /** The same max over rows already in hand — the read paths, which fetch them anyway. */
  private static ReleasePriority effectivePriorityOf(List<ReleaseRequestSource> named) {
    return ReleasePriority.max(named.stream().map(source -> source.priority).toList());
  }

  /**
   * What a caller said about priority, or null where they said nothing. Null is not {@code MEDIUM}
   * here on purpose: the converge and idempotent arms have to tell "did not say" from "said
   * MEDIUM", because only the second may move a stored value.
   */
  private static ReleasePriority statedPriority(String priority) {
    if (priority == null || priority.isBlank()) {
      return null;
    }
    return requirePriority(priority);
  }

  /** A priority the caller must have named — the update arm, where absent is nothing to do. */
  private static ReleasePriority requirePriority(String priority) {
    return ReleasePriority.of(priority == null ? null : priority.trim())
        .orElseThrow(
            () ->
                new BadRequestException(
                    "Unknown release priority: "
                        + priority
                        + ". Name one of "
                        + Arrays.stream(ReleasePriority.values())
                            .map(Enum::name)
                            .collect(Collectors.joining(", "))
                        + "."));
  }

  private static ReleasePriority orDefault(ReleasePriority stated) {
    return stated == null ? ReleasePriority.DEFAULT : stated;
  }

  /**
   * The row, if its content may still change — which is {@link ReleaseRequestRepository#UNRELEASED}
   * and not {@link ReleaseRequestRepository#OPEN}. A RELEASED request is open (it has still to
   * publish, deploy and reach {@code main}) and is nonetheless past changing: its fold is tagged, so
   * adding a source to it or re-pricing one would edit a release that has happened.
   */
  private ReleaseRequest requireOpenForChange(String id) {
    // Locked: every caller writes the row (a withdrawal, a source, a re-pricing) — see apply().
    ReleaseRequest row =
        requests
            .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
            .orElseThrow(() -> new NotFoundException("Release request not found: " + id));
    if (!ReleaseRequestRepository.UNRELEASED.contains(row.state)) {
      throw new DomainException(409, "Release request " + row.qualifiedId + " is already " + row.state);
    }
    return row;
  }

  /**
   * A queued request has no fold for anything to run on (epic qits-1580): a re-run of one of its
   * automations or phases is a 409 naming the request it waits behind.
   */
  private void requireNotQueued(ReleaseRequest row) {
    if (row.queuedBehind != null) {
      throw new DomainException(
          409,
          "Release request "
              + row.qualifiedId
              + " is queued behind "
              + qualifiedIdOf(row.queuedBehind)
              + ": nothing is folded for it yet, so nothing of it can be run again");
    }
  }

  private static String requireBranch(String branch) {
    if (branch == null || branch.isBlank() || branch.startsWith("-")) {
      throw new BadRequestException("A release request names a branch");
    }
    String named = branch.trim();
    if (named.startsWith(ReleaseRequest.BACKING_BRANCH_PREFIX)) {
      // A backing branch is this flow's own scratch ref: every fold onto it is announced like a push,
      // so a request naming one as a source would re-fold whenever any request's fold moved it, and
      // its release would delete another request's backing branch.
      throw new BadRequestException(
          "A release request cannot name "
              + named
              + ": "
              + ReleaseRequest.BACKING_BRANCH_PREFIX
              + "* branches are the backing branches release requests fold into, not sources");
    }
    return named;
  }

  /** The repository's archetype, or null where it has none or its row is gone. */
  private RepositoryArchetype archetypeOf(String repoId) {
    return repositories.findByIdOptional(repoId).map(repository -> repository.archetype).orElse(null);
  }

  /** The repository's default branch, for the "nothing but main is left" reading. */
  private String mainOf(String repoId) {
    return repositories
        .findByIdOptional(repoId)
        .map(repository -> repository.mainBranch)
        .filter(branch -> branch != null && !branch.isBlank())
        .orElse(DEFAULT_MAIN);
  }

  private String conflictJson(String target, List<BackingBranchMerger.Conflict> conflicts) {
    try {
      return json.writeValueAsString(
          new MergeConflictDto(
              target,
              conflicts.stream()
                  .map(
                      c ->
                          new MergeConflictDto.ConflictedPath(
                              c.path(),
                              c.head(),
                              c.headSha(),
                              c.reason(),
                              c.kind(),
                              c.base(),
                              c.ours(),
                              c.theirs()))
                  .toList()));
    } catch (Exception e) {
      // A conflict that cannot be written down is still a conflict: the state stands and the
      // detail sentence carries the paths.
      LOG.warnf("Could not record the conflict detail: %s", e.toString());
      return null;
    }
  }

  private MergeConflictDto conflictOf(ReleaseRequest row) {
    if (row.conflictDetail == null || row.conflictDetail.isBlank()) {
      return null;
    }
    try {
      return json.readValue(row.conflictDetail, MergeConflictDto.class);
    } catch (Exception e) {
      LOG.warnf("Release request %s has an unreadable conflict detail: %s", row.id, e.toString());
      return null;
    }
  }

  /**
   * The qualified id of the request {@code id} names (qits-1158), for a sentence a person reads; the
   * input itself where no such request exists. Its own short read, so it is safe outside a
   * transaction.
   */
  private String qualifiedIdOf(String id) {
    if (id == null || id.isBlank()) {
      return id;
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> requests.findByIdOptional(id).map(row -> row.qualifiedId).orElse(id));
  }

  private static String shortSha(String sha) {
    if (sha == null) {
      return "(nothing)";
    }
    return sha.length() <= 10 ? sha : sha.substring(0, 10);
  }
}
