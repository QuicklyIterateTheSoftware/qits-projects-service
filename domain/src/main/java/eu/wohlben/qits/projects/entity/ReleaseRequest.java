package eu.wohlben.qits.projects.entity;

import eu.wohlben.qits.eventstream.CausationStamp;
import eu.wohlben.qits.eventstream.CausedRow;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;

/**
 * One ask to release, settled by quality gates before anything ships — the asynchronous replacement
 * for calling the release door and hoping the build was green.
 *
 * <p><b>A request is an OCTOPUS MERGE of N sources, not a branch head.</b> Its participants are the
 * named branches on {@link ReleaseRequestSource} ({@code main} is implied by every create) plus the
 * repository's released tags not yet merged to {@code main} ({@link ReleasedTagPendingMerge}) —
 * folded into a backing branch of the request's own, {@link #backingBranch}, by qits-githost's merge
 * primitive. {@link #mergedSha} is the tip of that fold: the one sha that is the whole of what would
 * be released, and therefore the one thing the gates evaluate and the execution is pinned to.
 *
 * <p><b>The re-merge is the re-arm.</b> Anything that changes what the fold would produce — a push
 * to a participating branch, a source added, a sibling release adding an implicit tag, a pending tag
 * reaching {@code main} — re-folds the sources and lands a new {@link #mergedSha}, which invalidates
 * the gates and puts the request back to PENDING. That is the same merge-request shape the single-
 * branch model had, generalised: pushing a fix onto a rejected request is still the ordinary way to
 * answer it. A fold that produces nothing new ({@code unchanged} at the git host) is not a change
 * and re-arms nothing.
 *
 * <p>The state machine: {@code PENDING → READY → RELEASED → FINALIZED}; {@code PENDING → REJECTED}
 * when a verdict is red, when a person declines, or when the pre-run's automations FAILED at the
 * fold with none still in flight (qits-1199, {@link #rejectingGate}); {@code → REJECTED} from any
 * unreleased state when a source does not exist on the git host and so cannot be folded (qits-1221,
 * {@code rejectingGate = fold}), lifted by the next fold that succeeds — at the same sha a reopen,
 * at a new one a re-arm — except while the missing source was added less than a grace ago
 * (qits-1751, {@code qits.projects.release-requests.missing-source-grace}, 2 minutes): its push is
 * on its way, so the state is left where it was, the detail says the push is waited for, a re-fold
 * is owed ({@link #refoldOwedAt}) and the sweep knocks until the ref lands or the grace runs out;
 * {@code READY → FAILED → READY} around a mechanical execution failure
 * — retried by the sweep only while {@link #retryable} says asking again can change the answer;
 * {@code → CONFLICTED} when the sources cannot be folded at all, cleared by the next fold that
 * succeeds; a new merged sha re-arms {@code REJECTED}, {@code FAILED} and {@code CONFLICTED} back to
 * {@code PENDING}; {@code WITHDRAWN} is reserved for an explicit withdrawal, and {@code OBSOLETE}
 * for a released-but-unfinalized request that went red — its publish run or its deployment failed
 * — and that a later release of the same repository has superseded (qits-1471: one still in flight
 * is waited for, never superseded).
 * Stored as a string with no check constraint, the platform's usual reasoning — which is why
 * CONFLICTED cost no DDL and neither did these two.
 *
 * <p><b>One move is NOT a re-arm: {@code REJECTED → PENDING} at the same sha</b> (ticket qits-309).
 * A {@code qits ci retry} re-fires the run that rejected this request against the very fold it
 * rejected, so the answer to the rejection arrives without anything having been pushed — and a
 * request whose only path back was a new {@link #mergedSha} had no way to take it. The
 * re-consideration therefore moves the state and nothing else: same fold, same window, same
 * approval, and {@link #rejectingRunId} is what says whether this rejection is the kind a run can
 * answer at all. The re-merge is still the re-arm and is still the only thing that moves a fold.
 * An automation's rejection is reopened the same way, at the same fold, when a re-run comes back
 * fresh or a person waives the fold — {@link #rejectingGate} is what says it is that kind.
 *
 * <p><b>RELEASED IS NOT THE END, and that is the change ticket b27384a3 made.</b> The tag being cut
 * used to finish a request: a publish run that failed afterwards had nothing holding it open, and a
 * QA run still queued kept grinding on a branch that no longer existed. A request is finished when
 * the release is <b>finalized</b> — the tag merged into {@code main} — which happens only once every
 * post-release gate its repository configures has passed: the tag's own release pipeline green
 * (where the released tree declares one) and {@code DeploymentActive} for the released version
 * (where it declares a deployment). Until then the request is <em>open</em>: it is in {@link
 * eu.wohlben.qits.projects.persistence.ReleaseRequestRepository#OPEN}, it is on the default listing,
 * and a red publish verdict is a failed gate on it rather than a state it leaves.
 *
 * <p><b>This state machine IS the release pipeline's, and there is no second one.</b> A release is
 * one pipeline of three phases with gates between them — the QA run at {@code
 * <backing branch>@mergedSha}, the publish run at {@code <version>@commitSha}, and the deployment of
 * that version — and the states above are how far along it this request has got. So {@code RELEASED}
 * is <b>mid-pipeline</b>: the QA phase passed and the tag was cut, and two phases are still to
 * happen. {@code FINALIZED} is the end of all three. <b>No state was added for the pipeline and none
 * may be</b>: a phase's own position is a fact about a qits-ci run (mirrored in {@code
 * release_pipeline_run} for the surface to draw) and a gate's answer is a fact about a gate, so a
 * status word combining them would be a third answer free to disagree with both — and a gate DELAYS
 * rather than fails, which means there is no "pipeline failed" for a state to name in the first
 * place. A red phase is a failed gate on a request that is still open.
 *
 * <p><b>A RELEASED request is nonetheless past changing.</b> Its fold has been tagged, so nothing
 * re-folds it, no source may be added to it and nobody may approve it — see {@link
 * eu.wohlben.qits.projects.persistence.ReleaseRequestRepository#UNRELEASED}, which is the narrower
 * set every one of those paths reads. "Open" here means "not finished", never "still editable".
 *
 * <p><b>{@code PENDING → READY} is now TWO gates, not one</b>, and only the first of them is made of
 * verdicts. The build gate asks whether CI vouched for {@link #mergedSha}; the <b>approval gate</b>
 * asks, where {@code ApprovalPolicy} says a person has to be asked at all, whether one has said yes
 * about that same sha ({@link ReleaseRequestApproval}). Both have to pass for the state to move, and
 * they are ordered rather than combined: the build gate rejects first, so a fold CI has already
 * failed is never put in front of a person. Neither answer is a column here — the build gate reads
 * {@code commit_build_status} and the approval gate reads {@code release_request_approval}, both
 * correlated to {@code mergedSha}, so the re-arm invalidates both for free and there is nothing to
 * clear. A request held by the approval gate is PENDING like any other, with {@link #detail} saying
 * which of the two it is waiting on.
 *
 * <p>A {@link CausedRow}: created on the request thread, so the stamp records what asked. Updates
 * (the re-merge, gate resolution, execution) are machine-driven and the stamp is insert-only — the
 * verdicts that resolved a request are their own caused rows in {@code commit_build_status}.
 *
 * <p><b>{@link DynamicUpdate}: an UPDATE names only the columns this transaction changed</b>
 * (qits-1133). Several paths write this row, and not all of them under the row lock {@code
 * ReleaseRequests.evaluate} takes; with Hibernate's default full-row UPDATE, a writer that read the
 * row before another committed wrote every column it had read back over the newer values. That
 * reverted {@link #qaAnnouncedSha} under the fold write on 2026-10-10 (request b4dc3310) and the next
 * evaluation announced {@code preRun=DONE} a second time for one sha, so qits-ci ran QA twice. The
 * write half of a fold now takes the lock too; this is the backstop for every writer that does not.
 */
@Entity
@Table(name = "release_request")
@EntityListeners(CausationStamp.class)
@DynamicUpdate
public class ReleaseRequest extends PanacheEntityBase implements CausedRow {

  /** How a request stands. Grows without a migration; see the class javadoc for the moves. */
  public enum State {
    PENDING,
    READY,
    /**
     * The tag is cut, and the request is <b>still open</b>: what it released has still to publish,
     * to deploy and to reach {@code main}. See the class javadoc.
     */
    RELEASED,
    REJECTED,
    FAILED,
    /** The sources cannot be folded; {@link #conflictDetail} says which paths and whose head. */
    CONFLICTED,
    WITHDRAWN,
    /**
     * The release reached {@code main}. <b>The only end of the ordinary path</b>, and the one state
     * in which every gate — before the tag and after it — has been answered.
     */
    FINALIZED,
    /**
     * This one went red before it was finalized — its publish run FAILED, or its deployment failed
     * and never went live — and a later release of the same repository superseded it, so nothing
     * will ever finish it: the new release folds this one's tag in and supersedes it whole. {@link
     * #supersededBy} names the request that did it and {@link #detail} says so, and why, in a
     * sentence. A release still in flight is never made OBSOLETE; a later request waits for it to
     * finalize instead (qits-1471).
     */
    OBSOLETE
  }

  /**
   * How the <b>approval</b> gate stands for this request, right now — the second gate's answer,
   * beside {@link State}'s.
   *
   * <p><b>There is no column behind this and there must never be one.</b> It is derived per read
   * from two facts that live elsewhere: whether {@code ApprovalPolicy} says this request needs a
   * person at all, and the newest {@link ReleaseRequestApproval} at the request's <em>current</em>
   * {@link #mergedSha}. Storing it would be a second answer that a policy change could not reach —
   * the day the policy widens, every already-open request has to start needing approval, and a
   * stored word would go on saying {@code NOT_REQUIRED} until something remembered to rewrite it.
   *
   * <p>{@code NOT_REQUIRED} is the answer for the repositories that release on their gates alone,
   * and it is deliberately not the same as {@code APPROVED}: nobody was asked. {@code WAITING} is a
   * request that needs a person and has not had one at this fold — including one whose earlier
   * decisions were all made against a sha it has since moved past, which is a fold nobody has looked
   * at however much history it carries.
   */
  public enum ApprovalState {
    NOT_REQUIRED,
    WAITING,
    APPROVED,
    DECLINED
  }

  /** The prefix of every request's backing branch. Storage, in the sense that git refs are. */
  public static final String BACKING_BRANCH_PREFIX = "release/";

  /** What sits between the repository name and the number in a {@link #qualifiedId}. */
  public static final String QUALIFIED_ID_INFIX = "-rr-";

  /**
   * The branch qits-githost folds this request's sources into (qits-1158). Stored: a request made
   * since qits-1158 folds onto {@code release/<qualifiedId>}, an older one onto {@code
   * release/<id>}, and nothing may derive the one from the other.
   */
  public String backingBranch() {
    return backingBranch;
  }

  /** {@code <repoName>-rr-<number>}, or the uuid where the repository has no name. */
  public static String qualifiedIdOf(String repoName, long number, String id) {
    return repoName == null || repoName.isBlank() ? id : repoName + QUALIFIED_ID_INFIX + number;
  }

  /**
   * Give a fresh row its logical id and the backing branch named after it. The one place a
   * request's {@link #number}, {@link #qualifiedId} and {@link #backingBranch} are first written.
   */
  public void name(long number) {
    this.number = number;
    this.qualifiedId = qualifiedIdOf(repoName, number, id);
    this.backingBranch = BACKING_BRANCH_PREFIX + qualifiedId;
  }

  @Id public String id;

  @Column(name = "repo_id", nullable = false)
  public String repoId;

  /**
   * The per-repository number (qits-1158), allocated by {@code ReleaseRequestNumbers}: unique within
   * the repository, never reused, gaps allowed. Frozen at creation.
   */
  @Column(nullable = false)
  public Long number;

  /**
   * The logical id people read and type, {@code <repoName at creation>-rr-<number>}. Frozen at
   * creation: a rename of the repository does not rewrite it. The {@link #id} stays the key.
   */
  @Column(name = "qualified_id", nullable = false)
  public String qualifiedId;

  /** See {@link #backingBranch()}. */
  @Column(name = "backing_branch", nullable = false)
  public String backingBranch;

  /** The public address pair, for the execution door. Null on a repository with no name. */
  @Column(name = "project_id")
  public String projectId;

  @Column(name = "repo_name")
  public String repoName;

  /**
   * The tip of the fold — what the gates evaluate and what an execution is pinned to. <b>Null until
   * the first merge lands</b>, and null is not "nothing to gate yet" guessed at: the gate reads it
   * as "not ready" and waits, rather than passing a request whose content nobody has computed.
   */
  @Column(name = "merged_sha")
  public String mergedSha;

  /**
   * The fold whose QA has been asked for — the {@code mergedSha} a {@code ReleaseRequestChanged}
   * with {@code preRun = DONE} was announced for (qits-1133, V40). It is the <b>at-most-once</b>
   * record of that announcement and nothing else: written under the row lock in the evaluation that
   * decides to announce, compared against {@link #mergedSha}, and never cleared — a re-fold moves
   * {@code mergedSha} away from it, which is the whole of how a new fold becomes announceable.
   *
   * <p>It is a column, unlike every gate's answer, because it records something this service
   * <em>did</em> (published an event) rather than something it can re-derive. The automations'
   * freshness is still read off the in-memory {@code AutomationLedger} and the waiver table; what a
   * restart must not forget is that the DONE announcement for this sha has already been made, and
   * what it must not lose is one that has not.
   *
   * <p>Stamped before the publish; a publish that throws gives it back by compare-and-set (only
   * while it still names that sha), so the next sweep announces again. The window that remains is a
   * crash between the stamp's commit and the publish, and an event the bus swallows without throwing
   * (no delivery and no outbox row) — each loses that one announcement until the next re-fold.
   */
  @Column(name = "qa_announced_sha")
  public String qaAnnouncedSha;

  /**
   * When {@code preRun=DONE} was last announced at {@link #qaAnnouncedSha} (qits-3184, V85): the
   * first announcement and every re-announcement the sweep makes. A fold announced this long ago
   * with no verdict of its own and nothing queued or running in qits-ci was evidently never built —
   * the announcement lost between the stamp and the publish, or taken by a qits-ci that could not
   * read the repository's files and settled it — so the sweep announces it again once {@code
   * qits.projects.release-requests.qa-reannounce-after} has passed. Null on a row announced before
   * the column existed, which the first sweep that sees it waiting stamps rather than re-announces.
   * Meaningful only while {@link #qaAnnouncedSha} names {@link #mergedSha}.
   */
  @Column(name = "qa_announced_at")
  public Instant qaAnnouncedAt;

  /**
   * The fold gate 3's interrupt (qits-909) has already cancelled QA at — at most once per fold
   * (qits-1570, V53). The interrupt clears {@link #qaAnnouncedSha} and cancels the request's QA runs
   * when an upstream starts building; with nothing to stop it, every upstream build did that again
   * at the same fold. A hold arriving while this names {@link #mergedSha} and QA has been asked for
   * again holds nothing: the run in flight continues. Keyed by sha, so a re-fold needs no reset.
   */
  @Column(name = "qa_interrupted_sha")
  public String qaInterruptedSha;

  /**
   * The upstream release requests whose building interrupted the fold {@link #qaInterruptedSha}
   * names (qits-1872, V74), their ids comma-separated — the ones gate 3 held it by at that moment.
   * Until that fold is announced again only these hold it: an upstream that starts building later
   * does not, or a fold with many upstreams waited for all of them to be idle at once. Null on a
   * row interrupted before the column existed, which nothing holds. Meaningful only while {@link
   * #qaInterruptedSha} names {@link #mergedSha}; written with it, so a re-fold needs no reset.
   */
  @Column(name = "qa_interrupted_by")
  public String qaInterruptedBy;

  /**
   * <b>A re-fold is owed</b> (qits-1570, V53): an automation's own branch ({@code
   * maintenance/automations/…}) moved while the current fold was in flight — QA announced at it with
   * no verdict yet, or green and waiting on approval — and re-folding there would have cancelled that
   * QA and lapsed that approval, which during a release wave never let a request reach READY. Null
   * when nothing is owed; several moves during one run coalesce onto the first one's instant. Paid
   * by {@code ReleaseRequests} once the fold is no longer in flight, and cleared by every fold that
   * lands (a fold reads every source's head, so it carries the moved branch whatever caused it).
   * Never paid on a READY or RELEASED request: the release ships the fold that was gated.
   *
   * <p>Also owed (qits-1751) by a fold that found a freshly added source not yet on the git host,
   * its reason prefixed {@code "a source is not on the git host yet: "}: that one is paid by the
   * sweep even over a fold in flight, since the fold that pays it is the one carrying the source.
   *
   * <p>And owed (qits-1850) by a fold of a PENDING request with a fold that the git host could not
   * make (an {@code unreachable} answer, a 500), its reason prefixed {@code "the git host could not
   * fold the sources: "} and its instant re-stamped by every failed attempt: the sweep pays that one
   * over a fold in flight too, but only once the backoff since the last attempt has passed.
   */
  @Column(name = "refold_owed_at")
  public Instant refoldOwedAt;

  /** The newest deferred move's sentence, carried into the owed re-fold's own; see {@link #refoldOwedAt}. */
  @Column(name = "refold_owed_reason")
  public String refoldOwedReason;

  /**
   * Why a CONFLICTED request is conflicted: qits-githost's own 409 body, stored as the JSON document
   * it arrived as, so the API and the UI can put the conflicting paths and the head that introduced
   * each in front of a person. Null in every other state — cleared by the fold that succeeds.
   */
  @Column(name = "conflict_detail")
  public String conflictDetail;

  /**
   * The approval question's content half as last read for {@link #approvalContentFold} — a JSON array
   * of {@code ApprovalPolicy.readContent}'s reasons, {@code []} for a fold that neither changes {@code
   * .config/qits/} nor adds nothing to {@code main} (qits-1201, V44). <b>What a list shows, and
   * nothing that decides reads it</b>: the executor, the gates and approve/decline read the fold
   * afresh. Only a complete reading is written, by {@code ApprovalContentRecorder} and nobody else —
   * which is why both columns are read-only to the entity: a flush of a row loaded before the
   * recorder wrote must not put the older value back.
   */
  @Column(name = "approval_content_reasons", insertable = false, updatable = false)
  public String approvalContentReasons;

  /**
   * The fold {@link #approvalContentReasons} was read for. Unequal to {@link #mergedSha} (or null),
   * the current fold has not been read yet, and a list shows approval as required until it has.
   */
  @Column(name = "approval_content_fold", insertable = false, updatable = false)
  public String approvalContentFold;

  /**
   * When the request was last put in front of its gates at {@link #mergedSha}: the merge that
   * produced it, an activation from the queue, or a reopen of a rejection at the same fold
   * (qits-1694 — {@code reconsider}, {@code reopenAutomationRejection}, a fold rejection lifted).
   * It was the settle window's basis until that window went; today its reader is the desk's
   * request-stalled trigger, which times and keys a PENDING stall from it, so a reopen at the same
   * fold can stall again.
   */
  @Column(name = "armed_at", nullable = false)
  public Instant armedAt;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 32)
  public State state;

  /** Why a request is REJECTED, FAILED or WITHDRAWN — a sentence for the person who asked. */
  @Column public String detail;

  /**
   * The run whose red verdict rejected this request, and <b>null on every rejection that is not a
   * build's</b> — a person's decline, and an automation's failure ({@link #rejectingGate}).
   *
   * <p><b>It is the discriminator, and it is a column because REJECTED has more than one cause
   * (ticket qits-309; a third, the pre-run, since qits-1199).</b> A {@code qits ci retry} re-fires a run at the same fold, so a green retry is the
   * answer to a red verdict and has to be able to take the rejection back — the fold never moved, so
   * there is no push to re-arm it with. But the other cause of REJECTED is somebody saying no, and a
   * CI event must never undo a human decision. Admitting REJECTED to the verdict path wholesale
   * would do exactly that, so the path is admitted by <em>run</em> instead: the rejection is
   * answerable only by a verdict that superseded the very run named here, which a decline has none
   * of and never will. {@link #detail} is not that discriminator and could not be — it is a
   * sentence, and matching a run id back out of prose is a parser standing in for a key.
   *
   * <p><b>Cleared wherever the request leaves REJECTED</b>: by the re-arm that folds a new sha, by
   * the evaluation that takes the request to READY, and by the reconsideration a superseding verdict
   * triggers. Stale here is not merely untidy — it is a rejection the next retry of a long-dead run
   * could answer — and the belt under that is the sweep, which re-evaluates a REJECTED request whose
   * named run no longer stands in the ledger.
   *
   * <p>A key with no foreign key, for {@link CommitBuildStatus#runId}'s reason: the run lives in
   * qits-ci's database, and the ledger row it names here is deleted by the very supersession this
   * column exists to notice.
   */
  @Column(name = "rejecting_run_id")
  public String rejectingRunId;

  /**
   * The gate that rejected this request when it was <b>not</b> a CI run or a person: {@code
   * "automations"} ({@code AutomationsGate.KIND}) when the pre-run FAILED at {@link #mergedSha};
   * {@code "fold"} ({@code FoldFailure.KIND}, qits-1221) when the git host could not fold the sources
   * because one of them does not exist; and null on every other row (V43, qits-1199). A fold
   * rejection is lifted only by a fold that succeeds — a push of the missing source — and never by
   * the sweep, a re-run or a waiver.
   *
   * <p>The second discriminator beside {@link #rejectingRunId}, for that column's reason: a rejection
   * is reopened only by evidence about its own cause. An automation's is reopened at the same fold —
   * not re-armed — by the sweep or the re-run door once the note at the fold is no longer FAILED, or
   * by a person's waiver of the fold; neither may ever reopen a red build or a decline, which carry
   * null here. Cleared wherever {@link #rejectingRunId} is.
   */
  @Column(name = "rejecting_gate")
  public String rejectingGate;

  /**
   * On a FAILED request: whether the sweep retries the execution. The executor classifies — a
   * failure of the moment (unreachable, 5xx, the door's retry-me 409s) is retried; a refusal about
   * the ask itself (ALREADY_INTEGRATED, a vanished branch) answers the same forever and waits for a
   * re-arm instead. Meaningless in every other state.
   */
  @Column(nullable = false)
  public boolean retryable;

  /** The calver the release door answered with, once RELEASED. */
  @Column public String version;

  /**
   * The request that made this one {@link State#OBSOLETE} — a later release of the same repository
   * that superseded this one after it went red and before it was finalized. Null in every other
   * state, and it is a plain id with no foreign key for the reason {@link #gateTicketId} states one
   * field down in reverse: the row it names is in this very table, but a delete of it must not
   * cascade into the record of what superseded what.
   */
  @Column(name = "superseded_by")
  public String supersededBy;

  /**
   * The active request this one is <b>queued behind</b> (epic qits-1580, V54): it holds a feature
   * branch the soft feature freeze kept out of that request, and waits for it. Null on every request
   * that is not queued. A plain id with no foreign key, for {@link #supersededBy}'s reason.
   */
  @Column(name = "queued_behind")
  public String queuedBehind;

  /**
   * The ticket filed because this request's gate went red with <b>nobody watching</b> — see {@code
   * UnattendedGateTickets}. Null on every request that has never been rejected unattended, and it is
   * the dedupe key: a further red verdict is a comment on this ticket rather than a second one.
   *
   * <p>Not cleared by a re-arm and not cleared by the release. A re-arm is a fold nobody has judged
   * yet and clearing the link there would file a fresh ticket the moment the same build fails again;
   * a release is a "this released as {version}" comment on the thread, which is a thing to say on
   * the ticket rather than a reason to forget it. The link is never cleared at all: what ends it as
   * a dedupe key is the ticket being <b>closed</b> — DONE or DROPPED, asked at the far side at the
   * moment the next failure needs to know — and what ends the ticket is this request ending, which
   * {@link #gateTicketClosedAt} records.
   *
   * <p>It names a row in the <b>epics</b> database. There is no foreign key because there cannot be
   * one, and a ticket somebody deleted reads as "there is no open ticket" and files a fresh one.
   */
  @Column(name = "gate_ticket_id")
  public String gateTicketId;

  /**
   * When the ticket named by {@link #gateTicketId} was <b>dealt with for this request's ending</b> —
   * closed because the request reached FINALIZED, WITHDRAWN or OBSOLETE, or found already closed,
   * gone or retyped out of the platform's hands. Null on every request that has not ended, and on an
   * ended one whose ticket could not be reached yet.
   *
   * <p>It is the reconcile sweep's whole worklist: an ended request with a ticket and no stamp is
   * one whose inline close failed or never ran (a process that died between the ending's commit and
   * the call), and the sweep asks again until the far side answers. Stamped only on a definite
   * answer, never on a failure, so "could not reach the ticket store" is never recorded as done.
   */
  @Column(name = "gate_ticket_closed_at")
  public Instant gateTicketClosedAt;

  /**
   * Whether this request's deploy is <b>held for a person</b> (qits-2268): the release tags and
   * publishes as ever, and the deployment request qits-deployments makes for it waits until
   * somebody approves it there. Set through {@code PUT …/deploy-hold} while the request has not
   * released, read at release time onto {@code SCMRelease.deployHold}. Every row starts false —
   * a successor, a queued request and a moved source's next request are minted fresh and inherit
   * nothing — and a refold keeps it, because it belongs to the request rather than to a fold.
   */
  @Column(name = "deploy_hold", nullable = false)
  public boolean deployHold;

  /**
   * Who last switched {@link #deployHold}, on <b>or off</b> — so the request always shows who
   * decided last. Null on a request nobody has switched.
   */
  @Column(name = "deploy_hold_by")
  public String deployHoldBy;

  /** When {@link #deployHoldBy} switched it. Null with it. */
  @Column(name = "deploy_hold_at")
  public Instant deployHoldAt;

  /**
   * Why {@link #deployHoldBy} switched it (qits-2806): the one-line reason that switch gave, or null
   * when it gave none. Quoted by the issue qits-deployments files for a held deploy (qits-2803).
   */
  @Column(name = "deploy_hold_reason")
  public String deployHoldReason;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  public Instant updatedAt;

  @Column(name = "causation_id")
  public UUID causationId;

  @Override
  public UUID causationId() {
    return causationId;
  }

  @Override
  public void causationId(UUID id) {
    this.causationId = id;
  }
}
