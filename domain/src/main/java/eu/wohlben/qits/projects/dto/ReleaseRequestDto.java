package eu.wohlben.qits.projects.dto;

import eu.wohlben.qits.db.exposure.Exposes;
import eu.wohlben.qits.projects.entity.StoredGateSet;
import java.time.Instant;
import java.util.List;

/**
 * One release request as the API answers it. {@code state} is the stored word — {@code PENDING},
 * {@code READY}, {@code RELEASED}, {@code REJECTED}, {@code FAILED}, {@code CONFLICTED}, {@code
 * WITHDRAWN}, {@code FINALIZED} or {@code OBSOLETE} today, and the vocabulary may grow. {@code
 * detail} is the sentence explaining a request that is not simply pending or released; {@code
 * version} is the calver the release answered with, once it did. {@code retryable} says, of a FAILED
 * request, whether the sweep keeps retrying the execution or the refusal stands until something
 * re-arms it; of a RELEASED request, that its deployment gate is FAILED — the deployment was rolled
 * back or failed and never went live — and a rerun of its DEPLOY phase is what finishes it
 * (qits-1690). Nothing redeploys on its own.
 *
 * <p><b>{@code qualifiedId} is the id people read</b> (qits-1158): {@code <repoName>-rr-<n>},
 * frozen at creation, unique within the repository. Every door that takes a request id accepts it
 * as well as {@code id}, which stays the internal key. {@code supersededByQualifiedId} is the same
 * for {@code supersededBy}.
 *
 * <p><b>{@code RELEASED} IS NOT THE END, and a caller that treats it as one is wrong about two
 * things at once.</b> A release is a tag; what it released has still to publish, to deploy and to
 * reach {@code main}, and only {@code FINALIZED} says all of that happened. So a RELEASED request is
 * on the default listing, its {@code gates} keep answering (the publish and deployment gates do
 * their work entirely after the tag), and a red publish run shows as a FAILED gate on a request that
 * is still open rather than as a state it moved to. What RELEASED does mean is that nothing about
 * the request may change any more — no source, no approval, no re-fold.
 *
 * <p><b>{@code supersededBy} is the whole of what {@code OBSOLETE} means</b>: this release went red
 * before it finalized — its publish run failed, or its deployment failed and never went live — and
 * a later release of the same repository folded its tag in and released past it, so nothing will
 * ever finish this request. It names that later request and is null in every other state. A
 * release still in flight is never superseded: the later request waits PENDING, its {@code detail}
 * naming this one, until it finalizes (qits-1471). The release itself was real and its tag stands
 * — this says only that the tag reaches {@code main} inside the successor rather than under its
 * own name.
 *
 * <p><b>A request is a merge of {@code sources}, not a branch head.</b> {@code backingBranch} is
 * the ref the git host folds them into, stored on the request: {@code release/<qualifiedId>} since
 * qits-1158, {@code release/<id>} on an older request — and {@code mergedSha} is the tip of
 * that fold: what the gates evaluate and what an execution is pinned to. {@code mergedSha} is
 * <b>null until the first fold lands</b>, and null on a CONFLICTED request whose first fold never
 * did; a caller reads that as "nothing is gated yet", never as "nothing to release".
 *
 * <p>{@code sources} carries both kinds — the named branches somebody put on the request and the
 * implicit released tags the repository has in flight — with {@code implicit} telling them apart.
 * Only the named ones are caller-managed.
 *
 * <p><b>{@code priority} is the request's EFFECTIVE priority: the max over its named branch
 * sources.</b> Urgency is stated per participating branch — each was put on the request by somebody
 * with their own reason — so the request's own answer is the highest of them, which is the only
 * reading that cannot lose an escalation. Derived on every read rather than stored, never null
 * ({@code MEDIUM} where nothing says otherwise), and a word rather than a closed set, because the
 * vocabulary may grow. The implicit tag sources are not in the max: they carry no priority at all.
 *
 * <p><b>{@code automations} is the detail behind the {@code AUTOMATIONS} gate</b> (epic qits-978):
 * one row per release-request automation that applies to this repository — estate pins, screenshot
 * baselines, whatever qits-maintenance adds next — with where each stands, as last learned. Null
 * where nothing has been learned for this request (no answer yet, the gate not configured, a request
 * that settled and was forgotten); an empty list where the repository was asked and no kind applies.
 * A row's {@code foldSha} is the fold its outcome is about, which need not be {@code mergedSha} on a
 * request that re-folded a moment ago.
 *
 * <p>{@code conflict} is populated on a CONFLICTED request and null on every other, so a caller
 * never has to ask a second question to find out what to resolve.
 *
 * <p><b>{@code releasedSha} is what the tag points at</b> — the commit the version bump produced,
 * which is the fold plus the rewritten manifests and is therefore <em>not</em> {@code mergedSha}. It
 * is what a reader needs to open the release in the code browser, and it is the sha the merge to
 * {@code main} is made from. Null on every request that has not released, and null on a release made
 * before the column existed (V13): a platform cannot invent what it did not record.
 *
 * <p><b>{@code mergedToMainAt} is the end of the lifecycle</b>, and it is the only place a reader
 * can see it: a release is a tag and {@code main} is finalized after the deployment succeeds, so a
 * RELEASED request whose {@code version} is set and whose {@code mergedToMainAt} is null is a
 * release that shipped and has not reached {@code main} yet — waiting for its deployment, or stuck
 * on a merge that will not apply. Null on every request that has not released, where there is
 * nothing to have reached {@code main}.
 *
 * <p><b>{@code unattended} says nobody is waiting on this request.</b> It is derived, never stored:
 * true where the request has {@code participants} and every one of them is one of the platform's
 * machine identities — a maintenance bump asked for this release and stopped — and it is the difference between a REJECTED request somebody
 * is answering and one that is simply stuck with no reader. A listing that shows both as "rejected"
 * is how a repository stops moving for four hours without anybody noticing. It is true whatever the
 * state, because who asked does not change when the gate does; a caller that wants "unowned AND
 * blocked" reads it together with {@code state}. {@code gateTicketId} is the ticket filed for such a
 * rejection — null until one is, and null for ever on a request a person opened.
 *
 * <p><b>The approval fields are the SECOND gate, and every one of them is derived at the request's
 * current {@code mergedSha} and never stored on the request row.</b> {@code approvalRequired} is
 * {@code ApprovalPolicy}'s answer about this request — its repository's {@code manual-review}, its
 * fold changing the repository's own {@code .config/qits/}, or its fold adding nothing to {@code
 * main} — and the {@code APPROVAL} entry of
 * {@code gates} carries the reason; {@code approvalState} is {@code NOT_REQUIRED}, {@code WAITING},
 * {@code APPROVED} or {@code DECLINED}, a word rather than a closed set like {@code state} and {@code
 * priority} beside it, because the vocabulary may grow. Deriving
 * rather than storing is the whole point: a policy change has to reach the requests that are already
 * open — the day a second archetype starts needing a person, every PENDING request of one does, at
 * once — and a stored copy would be a second answer that went on saying {@code NOT_REQUIRED} until
 * something remembered to rewrite it. A stored copy of the <em>decision</em> would be worse still,
 * because it would have to be cleared on every re-fold, and the whole design of the approval record
 * is that the sha on it makes that unnecessary.
 *
 * <p><b>On a read, the content half of that answer is a stored <em>reading</em></b> (qits-1201): what
 * the fold changes was read in the background for this exact {@code mergedSha} and written beside it,
 * so the list asks no git. It is keyed by the sha, so a re-fold is "not read yet" — approval
 * required, the {@code APPROVAL} entry saying so — until its own reading lands, and a change of
 * policy or of {@code main} is re-read rather than remembered. A decision never reads it.
 *
 * <p>{@code approvedBy}, {@code approvedAt} and {@code approvalNote} are the newest decision at that
 * same sha, and they are <b>null together</b> where there is none — a repository nobody has to ask,
 * a fold nobody has judged, and a fold whose earlier decisions were all made against a sha the
 * request has moved past, which are one answer on purpose. <b>They carry whichever decision is
 * current, a decline included</b>, and they keep the approving names rather than gaining a second
 * neutral trio: {@code approvalState} already says which it was, and two sets of the same three
 * fields is how a caller comes to read one and miss the other.
 *
 * <p><b>{@code approvalRequirements} is the list those fields are derived from</b> (epic qits-1038):
 * one entry per approval requirement of the current fold, each with the roles it admits and whether
 * an approval at the fold satisfies it — see {@link ApprovalRequirementDto}. The older fields stay,
 * derived from it: {@code approvalRequired} is the list being non-empty, {@code approvalState} is
 * {@code NOT_REQUIRED} for an empty list, {@code DECLINED} where an approver who qualified for one of
 * them declined, {@code APPROVED} where every entry is satisfied and {@code WAITING} otherwise, and
 * {@code approvedBy}/{@code approvedAt}/{@code approvalNote} are the newest decision at the fold. The
 * list is the same for every viewer; what the caller may decide is {@code …/approval-eligibility}.
 *
 * <p><b>{@code gates} is the whole set, and it is what the approval fields are one member of.</b>
 * Each entry is a gate the repository <em>configures</em> — or, for {@code APPROVAL}, one the
 * request's own content requires — together with what that gate says about this request's current
 * fold — see {@link ReleaseGateDto}. It is derived on every read out of the
 * repository's {@code main}, the ledger and the approval table, and no part of it is a column on the
 * request row, for the approval fields' own reason one paragraph up. Three request states a reader
 * can now tell apart that did not exist before: waiting on a build, waiting on a person, and waiting
 * on nothing — the last being a repository that configured no gate, which is releasable at once and
 * is not the same as unfinished.
 *
 * <p><b>{@code pipeline} is the same release read as ONE pipeline of three phases</b> — QA, publish,
 * deploy — with the gates above <em>placed</em> between them rather than decided again. It is
 * additive and nothing about it is new: the phases are a mirror of qits-ci's own run rows and every
 * gate in it carries the state {@code gates} already reports, so the two lists can never disagree
 * and a caller finding them disagree has found a bug. It carries no pipeline status word and adds no
 * request state, deliberately: what a release is waiting on is the first unfinished phase plus the
 * gate in front of it, and a summarising word would be a third answer free to drift from both.
 *
 * <p><b>It is null for a request no phase run has been recorded for</b>, which is every request open
 * across the cutover that put the phase word on qits-ci's events — and that is why {@code gates}
 * keeps rendering unchanged for them. Null is "this pipeline cannot be drawn", never "this pipeline
 * has no phases"; see {@link ReleasePipelineDto}.
 *
 * <p>{@code repoName} is the repository's public name — null where it has none. It rides along
 * because a request read outside its repository's own page (the project-wide list) has nothing else
 * to name the repository with, and an opaque id is not a thing to show a person. The project list
 * resolves it live from the alias table so a rename is reflected; every other read answers the name
 * recorded when the request was made.
 *
 * <p><b>{@code qualityGates} is the gate list to draw</b>: one {@link ReleaseQualityGateDto} per gate
 * that holds this request, with its kind, label, pipeline slot, state, sentence, named checks and
 * run, so a page renders every gate with no code per kind. It is the same evaluation as {@code
 * gates} and {@code pipeline.gates}, which stay for the readers that draw them and are deprecated.
 * Unlike {@code pipeline} it is never null: it does not need a phase run to be drawn.
 *
 * <p><b>{@code preRun} is where the pre-run stands at the current fold</b> (qits-1133) — the
 * release-request automations that run before QA is asked for; see {@link ReleasePreRunDto}. Never
 * null. While it is neither {@code PASSED} nor {@code WAIVED} on a PENDING request, the pipeline's QA
 * phase reads {@code WAITING_FOR_PRE_RUN}.
 *
 * <p><b>The queue fields are the soft feature freeze</b> (epic qits-1580). {@code queuedBehind} (and
 * its {@code queuedBehindQualifiedId}) names the active request this one is queued behind: it holds
 * every branch asked for through the create door after that one froze, stays PENDING, folds nothing — {@code
 * mergedSha} is null — and runs no gate until that request has left the unreleased states. {@code
 * queuedNext} (and {@code queuedNextQualifiedId}) is the reverse link: the request queued behind
 * this one, if any. Both are null on every request outside a queue. {@code featureFreeze} counts the
 * sources that count toward the freeze against the threshold in force, names the level that set it
 * and says whether this request is frozen; see {@link FeatureFreezeDto}. Never null.
 *
 * <p><b>{@code participants} is who took part</b> (qits-1673): the authenticated principals that
 * created, converged on or joined the request, or that an internal path (a VERIFIED phase move, the
 * hand-on after a release) added a source for — sorted and distinct, and never shrinking: a source
 * whose branch was deleted leaves its author here. A door never takes a stated name, so a principal
 * here is always the caller's own. Never null.
 *
 * <p><b>{@code items} is what the request is about</b> (qits-1673): one {@link ReleaseRequestItemDto}
 * per named source other than the default branch, in source order — a work item's id and title, a
 * maintenance branch's commit subject, a branch name. Empty for a main-only request no automation
 * has joined yet. Never null.
 *
 * <p>There is no {@code summary} and no {@code requester} any more (qits-1673, the contract step):
 * read {@code items} for what the request is about and {@code participants} for who took part.
 *
 * <p><b>{@code sourceMoves} is every source moved into or out of this request</b> (qits-1665),
 * oldest first: a source that alone held its request back, moved to the request queued after it
 * through {@code POST …/sources/move}, with who moved it and why. See {@link
 * ReleaseRequestSourceMoveDto}. Empty where nothing moved. Never null.
 *
 * <p><b>{@code deployHold} is whether this request's deploy waits for a person</b> (qits-2268):
 * switched through {@code PUT …/deploy-hold} before the request releases, it makes the deployment
 * request qits-deployments opens for the release wait until somebody approves it there. Every
 * request starts false. {@code deployHoldBy} and {@code deployHoldAt} name who last switched it and
 * when — on or off, so a request switched off still shows who did — and are null on a request
 * nobody has switched. {@code deployHoldReason} is the one-line reason that switch gave (qits-2806),
 * null when it gave none; qits-deployments quotes it in the issue of a held deploy.
 */
// The gates and approval requirements a list or single read shows are drawn from the stored gate
// set (qits-1201) through ReleaseGates.forDisplay, which unwraps a Map<String, Stored> the
// bytecode inference does not follow (qits-1945).
@Exposes(StoredGateSet.class)
public record ReleaseRequestDto(
    String id,
    String qualifiedId,
    String repoId,
    String repoName,
    String backingBranch,
    List<ReleaseRequestSourceDto> sources,
    String priority,
    String mergedSha,
    String state,
    boolean unattended,
    String gateTicketId,
    String detail,
    boolean approvalRequired,
    String approvalState,
    String approvedBy,
    Instant approvedAt,
    String approvalNote,
    List<ApprovalRequirementDto> approvalRequirements,
    @Deprecated List<ReleaseGateDto> gates,
    List<ReleaseAutomationDto> automations,
    MergeConflictDto conflict,
    String version,
    String supersededBy,
    String supersededByQualifiedId,
    String releasedSha,
    Instant mergedToMainAt,
    boolean retryable,
    Instant createdAt,
    Instant updatedAt,
    ReleasePipelineDto pipeline,
    List<ReleaseQualityGateDto> qualityGates,
    ReleasePreRunDto preRun,
    String queuedBehind,
    String queuedBehindQualifiedId,
    String queuedNext,
    String queuedNextQualifiedId,
    FeatureFreezeDto featureFreeze,
    List<String> participants,
    List<ReleaseRequestItemDto> items,
    List<ReleaseRequestSourceMoveDto> sourceMoves,
    boolean deployHold,
    String deployHoldBy,
    Instant deployHoldAt,
    String deployHoldReason) {}
