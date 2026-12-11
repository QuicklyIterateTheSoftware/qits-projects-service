package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.projects.control.ReleaseArtifacts;
import eu.wohlben.qits.projects.control.ReleaseRequests;
import eu.wohlben.qits.projects.control.RepositoryService;
import eu.wohlben.qits.projects.dto.CommitFileDiffDto;
import eu.wohlben.qits.projects.dto.ReleaseArtifactsDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestApprovalDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestChangesDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestCommitsDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestDependencyChangesDto;
import eu.wohlben.qits.projects.dto.PlacementDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestDto;
import eu.wohlben.qits.projects.dto.SubmoduleChangesDto;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.security.AgentAccess;
import eu.wohlben.qits.projects.control.approval.Approver;
import eu.wohlben.qits.projects.dto.ApprovalEligibilityDto;
import eu.wohlben.qits.projects.security.ApproverCheck;
import eu.wohlben.qits.projects.security.PersonCheck;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.validation.constraints.NotBlank;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * The release requests: the asynchronous ask that replaces calling the release door blind. A
 * request is an <b>octopus merge of N sources</b> — {@code main}, the branches somebody put on it,
 * and the repository's released tags not yet merged to {@code main} — folded onto {@code
 * release/<id>}; it is created PENDING, the build gate settles it off the commit ledger against the
 * merged sha, and the execution arm performs the release once it is READY. See {@code
 * control/ReleaseRequests} for the state machine, which this controller only fronts.
 *
 * <p><b>{@code {requestId}} is the uuid or the qualified id</b> (qits-1158), {@code <repo>-rr-<n>}
 * in any case, looked up within {@code {repoId}}. Every route resolves it first, through {@code
 * ReleaseRequests.resolveId}, and works on the uuid from there.
 *
 * <p><b>Named sources are caller-managed; implicit ones are not.</b> A create names one branch and
 * implies {@code main}; {@code POST …/{requestId}/sources} adds more. The released tags are derived
 * from what the repository has in flight, are reported in every read, and cannot be added or dropped
 * — an API that let a caller drop one would let somebody release a step backwards from what is
 * already shipping.
 *
 * <p><b>Priority is a property of a participating branch, not of the request.</b> It is declared
 * when the branch is put on ({@code priority} on the create and the add-source bodies, {@code
 * MEDIUM} where nobody says) and re-stated afterwards through {@code …/sources/priority}; what the
 * request answers with is the max over its named branches. Nothing acts on it yet — it is carried
 * down the chain as data for the queue-ordering feature to read.
 *
 * <p><b>Four reads hang off a single request and not one of them is a column.</b> {@code …/commits}
 * is the fold's own range and {@code …/changes} (plus {@code …/changes/diff} for one file) is the
 * same release seen as a tree difference, both read out of the repository's mirror; {@code
 * …/artifacts} is what the released tag's tree declares was published. They exist because "the
 * release landed" is the beginning of a person's question rather than the end of it, and every one
 * of them answers 200 with a sentence where it cannot answer with a list — see their operations
 * below.
 *
 * <p><b>The commits and the changes share one invariant and not one implementation.</b> Both take
 * "already shipped" to be "reachable from a release tag", because {@code main} only ever advances by
 * merging released tags; the commit list can express that as N negative tips, a diff has one base
 * tree and must resolve them to a single commit. Where the two ever differ, the commit list is the
 * authority and the changes read names the base it used.
 *
 * <p><b>Two callers, two roles, on almost every route</b>: a person driving a release from a browser,
 * and the machine peers the door split brings (the maintenance bump, qits-workspaces creating
 * requests on behalf of its callers, the train's scripts). A method-level {@code @RolesAllowed}
 * <b>replaces</b> the class-level one rather than adding to it — the defect class this repository
 * watches — so both are spelled at the class and every read and every ordinary write is open to
 * both.
 *
 * <p><b>The two exceptions are {@code approve} and {@code decline}, which leave {@code qits:system}
 * out, and the narrowing is the feature rather than a hardening.</b> {@code qits:system} can ask for
 * a release and can withdraw one — those are asks, and a machine is entitled to make them — but it
 * cannot sign off a release: <b>a gate a service client could satisfy is not this gate</b>. Since
 * epic qits-1038 they admit {@code qits:agent} at the filter, because a requirement may admit an
 * agent (an agent acknowledging regenerated screenshots, a consumer project's agent reviewing a
 * contract change); who counts is {@link ApproverCheck}'s proof — never a header — and which
 * requirement the caller may satisfy is the domain's. {@code GET /approvals} stays on the class
 * pair: reading who decided is not deciding.
 *
 * <p><b>Attribution is the caller, and nothing a body says</b> (qits-1673). Create, sources and
 * priority act as the authenticated principal — {@code null} only for an anonymous caller, which
 * the role list never admits — and no body field states anybody else: that principal becomes the
 * new source's {@code addedBy} and a participant of the request. It used to be a stated {@code
 * requester} that fell back to the caller, on the claim that every caller here held admin or system
 * and stating an actor was no escalation. That was false: {@code qits:agent} is on this class, and
 * its bounds limit the project and the branch, never the name, so an agent could attribute a request
 * to another agent (who then heard of its failures) or to {@code dev-qits-maintenance} (which made
 * its red request "unattended"). Attribution routes messages now; it is the caller's own identity.
 * An old client still sending {@code requester} or {@code summary} is not refused: the JSON reader
 * ignores what a record does not declare, and neither is declared any more.
 *
 * <p><b>An agent reads everything here and writes only for its own work.</b> {@code qits:agent} is
 * on the class list, so every read is open to it with no restriction. The five writes it reaches —
 * create, sources, priority, move and withdraw — bind a caller that holds it and neither of the
 * other two: the repository must be in the project its token names ({@code project}) and a request
 * must be one of that repository; on create, sources and move the branch must also be one its token
 * may push ({@code git_refs}). Anything else is a 403. The move admits the delivery desk's {@code
 * qits:desk-admin} for any source of its own project (qits-1665), before that binding. Approve and decline are <b>not</b> bound to the
 * agent's project: a requirement says whom it admits, including {@code agent@<another project>}, and
 * that is the binding.
 */
@Path("/repositories/{repoId}/release-requests")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
public class ReleaseRequestController {

  @Inject ReleaseRequests releaseRequests;

  @ConfigProperty(name = "qits.projects.release-requests.accept-new", defaultValue = "true")
  boolean acceptNew = true;

  @Inject RepositoryService repositories;

  @Inject ReleaseArtifacts releaseArtifacts;

  @Inject SecurityIdentity identity;

  @Inject PersonCheck persons;

  @Inject ApproverCheck approvers;

  /**
   * @param branch the branch to release. {@code main} is <b>implied</b> and is never asked for — a
   *     release that does not contain what is already on main is not a release anybody wants — so a
   *     fresh request's named sources are the repository's default branch and this one. Naming the
   *     default branch itself makes a main-only request.
   *     There is no {@code summary} and no {@code requester} (qits-1673): what a request is about
   *     is derived from its sources ({@code items} on the answer), and the request is attributed
   *     to the caller's own principal. A body still carrying either is read past like any other
   *     undeclared property.
   * @param priority how urgently the named branch wants to be released — {@code LOWEST}, {@code
   *     LOW}, {@code MEDIUM}, {@code HIGH}, {@code HIGHER} or {@code BLOCKING}. Optional: absent is
   *     {@code MEDIUM}, and a word naming no priority is a 400. It is stated <b>per branch</b>, so
   *     the implied {@code main} takes the default rather than this value. On the converge arm —
   *     asking again for a branch that already participates — an absent priority leaves the stored
   *     one alone, so a re-ask never downgrades an escalation. A branch joining the repository's
   *     open request states its own urgency and no sibling's; the request's effective priority is the
   *     max over its sources.
   */
  public static record CreateReleaseRequest(
      @NotBlank String branch, String priority) {
    /**
     * @param placement where the branch landed and why (epic qits-1580): created, joined or already
     *     present, and whether the request is queued behind a frozen one — see {@link PlacementDto}
     */
    public record Response(
        ReleaseRequestDto request,
        @Schema(
                description =
                    "Where the branch landed (epic qits-1580, the soft feature freeze). Once the"
                        + " repository's active request holds as many counted sources as the"
                        + " threshold in force, it is frozen. Counted are branches naming a work"
                        + " item (epics, tasks, tickets of any type); main, maintenance/* and"
                        + " release/* never count. The threshold is the repository's own"
                        + " feature_freeze in .config/qits/release-requests.yml, else the project's"
                        + " release_requests.feature_freeze, else 3, and 0 turns it off. While it is"
                        + " frozen, every branch new to the repository's requests (a feature, a bug"
                        + " fix or a maintenance bump) lands in the one request queued behind it,"
                        + " minted if absent, which folds nothing and runs no gate until the active"
                        + " request has released or been withdrawn. A branch already a source of an"
                        + " unreleased request answers PRESENT where it is. outcome is CREATED,"
                        + " JOINED or PRESENT, queued says the answering request is queued, and"
                        + " detail is one sentence saying where the branch went."
                        + " When the git host answers that a branch this ask added is not in the"
                        + " repository (qits-2365), detail ends by saying so and what the request"
                        + " does about it: it folds the branch on its push, or rejects it once the"
                        + " missing-source grace is over. The branch is placed all the same.")
            PlacementDto placement) {}
  }

  /**
   * <b>Creates, converges on, or joins</b> the repository's one open release request.
   *
   * <p>Which of the three happened is the answer's {@code placement} (epic qits-1580): {@code
   * CREATED}, {@code JOINED} or {@code PRESENT}, whether the request is queued behind a frozen one,
   * and a sentence saying so, beside the whole {@link ReleaseRequestDto}.
   *
   * <p><b>The soft feature freeze</b> (epic qits-1580) decides which request a branch joins: once
   * the repository's active request holds as many counted sources (branches naming a work item, of
   * any type) as the threshold in force — the repository's own {@code feature_freeze} in {@code
   * .config/qits/release-requests.yml}, else its project's {@code release_requests.feature_freeze},
   * else 3; 0 turns it off — it is frozen, and <b>every</b> branch new to the repository's requests
   * lands in the request queued behind it: features, bug fixes and {@code maintenance/*} bumps alike.
   * The queued request holds — no fold, no gate — until the active one has released or been
   * withdrawn. A branch already a source answers PRESENT where it is, so {@code main} never queues.
   * {@code ReleaseRequests.place} is the rule.
   *
   * <p><b>Joining is the case worth reading about.</b> A repository has at most one open request,
   * whatever its archetype (qits-552), so two workspaces releasing one repository on the same night
   * are two asks about one release: the second ask becomes a named source of the first's request
   * instead of minting a rival — one calver tag, one build, one approval, one deployment. Two
   * consequences a caller has to expect: the answer carries {@code items} and {@code participants}
   * that are not only the caller's — every ask, joining or converging, makes its caller a
   * participant and its branch an item — and a red gate or a decline on the shared request holds
   * every participant at once. {@code ReleaseRequests.request} is where the rule lives and argues
   * for itself.
   *
   * <p><b>A main-only request is qits-maintenance's door for a dependency bump</b> (qits-1133):
   * {@code POST /projects/api/repositories/{repoId}/release-requests} with {@code {"branch":"main",
   * "priority":"LOWEST"}}, as {@code qits:system} (the role its
   * {@code PeerClient} presents; {@code qits:admin} works too). It names the repository's default
   * branch, so the request's only source is {@code main} and its first fold is main's head; no
   * person's branch is involved. Its pre-run then writes the bump — the {@code dependency-bump}
   * automation's commit joins on {@code maintenance/automations/dependency-bump/<id>} and re-folds
   * the request — and QA is asked for only once that is fresh. When the repository already has an
   * unreleased request, the ask converges onto it like any other (main is a source of every
   * request), and the answer's id says so. A pre-run that finds nothing to bump is answered by
   * withdrawing the request — see {@link #withdraw}.
   */
  @POST
  @Operation(
      operationId = "createReleaseRequest",
      summary = "Ask for a branch to be released once its builds are green",
      description =
          "Creates (or converges on) the repository's one open release request. A fresh"
              + " request's sources are main plus the named branch, plus every released tag of the"
              + " repository not yet merged to main; they are folded onto release/<id> and it is"
              + " that MERGE the gates evaluate — mergedSha on the answer. Every refold rebuilds"
              + " release/<id> from the sources alone (never onto the previous fold), so"
              + " main..release/<id> is the sources' own commits plus one merge, whose parents are"
              + " the sources in source order: main, the branches as they were added, then the"
              + " released tags oldest first, leaving out any source another one contains. A"
              + " refold therefore need not descend from the fold before it. A repository has at most"
              + " one unreleased request, whatever its archetype: a branch that already"
              + " participates answers that request, and a branch nothing has asked about JOINS it"
              + " as a further source, so the answer may carry an id you did not create, sources"
              + " you did not name and other participants. The request is attributed to the"
              + " authenticated caller: it becomes a participant (participants on the answer) and"
              + " the new source's addedBy; a stated requester is ignored, and so is a stated"
              + " summary: what a request is about is derived from its sources (items on the"
              + " answer). Poll"
              + " until RELEASED, REJECTED, CONFLICTED or FAILED; detail says why, and conflict"
              + " says what to resolve. A branch of main makes a main-only request: its only"
              + " source is main, which is how qits-maintenance (qits:system) opens a dependency"
              + " bump whose pre-run writes the bump itself. A fold is announced on the bus as"
              + " ReleaseRequestChanged with preRun=PENDING while its release-request automations"
              + " (the pre-run) settle, and with preRun=DONE once per fold when they are fresh or"
              + " waived; QA builds on DONE only, and preRun.state on the answer says where the"
              + " pre-run stands. The project's delivery desk (qits:desk) answers 403: it never"
              + " opens or joins a release request.")
  public CreateReleaseRequest.Response create(
      @PathParam("repoId") String repoId, CreateReleaseRequest body) {
    if (!acceptNew) {
      throw new DomainException(
          409,
          "Release requests have moved to qits-release; the Java release flow is draining.");
    }
    refuseDesk("open a release request");
    requireAgentProject(repoId);
    requireAgentBranch(body == null ? null : body.branch());
    ReleaseRequests.Asked asked =
        releaseRequests.ask(repoId, body.branch(), caller(), body.priority(), true);
    return new CreateReleaseRequest.Response(asked.request(), asked.placement());
  }

  /**
   * @param branch another branch to fold into this request.
   * @param priority how urgently that branch wants to be released, or absent for {@code MEDIUM}.
   *     Adding a branch already on the request with a priority re-states it; adding it with none
   *     leaves the stored one alone, so a retried add never downgrades an escalation. The branch is
   *     added by the caller's own principal (qits-1673); a stated {@code requester} is ignored.
   */
  public static record AddReleaseRequestSource(@NotBlank String branch, String priority) {
    /**
     * @param placement where the branch landed and why (epic qits-1580) — always the request named:
     *     a join that names a frozen request is admitted past the freeze, and says so
     */
    public record Response(
        ReleaseRequestDto request,
        @Schema(
                description =
                    "Where the branch landed (epic qits-1580). An explicit join overrides the soft"
                        + " feature freeze: a request frozen at its threshold admits any branch"
                        + " named onto it here (a feature, a bug fix or a maintenance branch), and"
                        + " the new source carries explicitJoin true, with a detail saying it joined"
                        + " a frozen request explicitly. From RELEASED on no join is accepted: the"
                        + " 409 says the request is released and names the repository's next"
                        + " unreleased request by qualified id, if there is one."
                        + " When the git host answers that a branch this ask added is not in the"
                        + " repository (qits-2365), detail ends by saying so and what the request"
                        + " does about it: it folds the branch on its push, or rejects it once the"
                        + " missing-source grace is over. The branch is placed all the same.")
            PlacementDto placement) {}
  }

  @POST
  @Path("/{requestId}/sources")
  @Operation(
      operationId = "addReleaseRequestSource",
      summary = "Add a branch to an open release request",
      description =
          "The request is re-folded with the new source and, if the fold produces a new commit, the"
              + " gates are re-armed onto it. Idempotent: a branch already on the request answers"
              + " the request unchanged. A RELEASED or WITHDRAWN request answers 409. Implicit tag"
              + " sources are not addable — they are derived from what the repository has in"
              + " flight. The project's delivery desk (qits:desk) answers 403: it never joins a"
              + " branch to a request.")
  public AddReleaseRequestSource.Response addSource(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      AddReleaseRequestSource body) {
    if (!acceptNew) {
      throw new DomainException(
          409,
          "Release requests have moved to qits-release; the Java release flow is draining.");
    }
    refuseDesk("add a branch to a release request");
    requestId = releaseRequests.resolveId(repoId, requestId);
    requireAgentRequest(repoId, requestId);
    requireAgentBranch(body == null ? null : body.branch());
    ReleaseRequests.Asked asked =
        releaseRequests.join(requestId, body.branch(), caller(), body.priority());
    return new AddReleaseRequestSource.Response(asked.request(), asked.placement());
  }

  /**
   * @param branch which named source to re-price — <b>in the body and not the path</b>, because a
   *     branch name contains slashes ({@code feature/checkout}) and a path segment that carried one
   *     would have to be encoded by every caller and decoded by this one.
   * @param priority the new urgency: {@code LOWEST}, {@code LOW}, {@code MEDIUM}, {@code HIGH},
   *     {@code HIGHER} or {@code BLOCKING}. Required here — this route exists to state a value, so
   *     there is no "said nothing" arm to fall back to.
   *     The change is logged against the caller's own principal (qits-1673).
   */
  public static record SetReleaseSourcePriority(@NotBlank String branch, @NotBlank String priority) {
    public record Response(ReleaseRequestDto request) {}
  }

  @POST
  @Path("/{requestId}/sources/priority")
  @Operation(
      operationId = "setReleaseSourcePriority",
      summary = "Re-state how urgently one of a request's branches wants to be released",
      description =
          "Priority is per participating branch and the request answers with the max over them, so"
              + " raising one branch raises the request. Nothing is re-folded and no event is"
              + " published: the same branches are folded onto the same backing branch, so the sha"
              + " the gates are evaluating has not moved. The value reaches the platform with the"
              + " release itself, which reads the sources live. A branch the request does not name"
              + " is a 404, a word naming no priority is a 400, and a RELEASED or WITHDRAWN request"
              + " is a 409. Implicit tag sources carry no priority and cannot be addressed here.")
  public SetReleaseSourcePriority.Response setSourcePriority(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      SetReleaseSourcePriority body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    requireAgentRequest(repoId, requestId);
    return new SetReleaseSourcePriority.Response(
        releaseRequests.updateSourcePriority(
            requestId, body.branch(), body.priority(), caller()));
  }

  /**
   * @param branch which named source to move — <b>in the body and not the path</b>, as on {@code
   *     …/sources/priority}, because a branch name contains slashes
   * @param reason why it leaves the request, as the mover says it: required and never blank (a 400
   *     otherwise), recorded on both requests' {@code sourceMoves} and announced
   */
  public static record MoveReleaseRequestSource(@NotBlank String branch, @NotBlank String reason) {
    /**
     * @param from the request the source left, as it stands after its refold without it
     * @param to the request queued after it, which holds the source now — minted if none was
     */
    // Named, so the anonymous ResponseN schemas of docs/openapi.yml are not renumbered.
    @Schema(name = "MoveReleaseRequestSourceResponse")
    public record Response(ReleaseRequestDto from, ReleaseRequestDto to) {}
  }

  /**
   * <b>Move one source that alone holds a request back into the request queued after it</b>
   * (qits-1665) — instead of force-pushing the branch back to {@code main}, withdrawing every other
   * source with it, or holding them all. {@code ReleaseRequests.moveSource} is the rule and lists
   * the refusals.
   *
   * <p><b>Who may move what.</b> {@code qits:admin}, {@code qits:admin-agent} and {@code qits:system}
   * any movable source, as on every write here. The delivery desk's {@code qits:desk-admin} any
   * movable source of its own project's requests: admitted by the role <b>before</b> the bound-agent
   * check, because the desk's token also carries {@code qits:agent} with an empty {@code git_refs}
   * and would otherwise be bound to no branch at all. It is not refused as a desk the way create and
   * join are (qits-1596): a move takes nothing new to {@code main}. Any other {@code qits:agent} is
   * bound like on every write — the request must be its project's and its repository's — and may
   * move only a branch its token may push ({@code git_refs}), its own work's; another's is a 403.
   */
  @POST
  @Path("/{requestId}/sources/move")
  @Operation(
      operationId = "moveReleaseRequestSource",
      summary = "Move one source of an open release request to the request queued after it",
      description =
          "For a source that alone holds a shared request back (it conflicts, its check is red, or"
              + " it is not ready): it leaves this request, which is folded again without it and"
              + " goes back to PENDING, and joins the request queued after this one (queuedNext),"
              + " minted queued behind it if there is none, keeping its priority, author and"
              + " feature stamp. The queued request folds nothing until this one has released or"
              + " been withdrawn; the branch releases from there. The branch's delivery ledger"
              + " takes MOVED, its owning agent is told, and both requests list the move in"
              + " sourceMoves with who moved it and why. The answer is both requests: from (this"
              + " one, refolded) and to (the queued one). A blank reason is a 400. A request or"
              + " source that does not exist is a 404. 409 when the request is not PENDING, READY,"
              + " FAILED, REJECTED or CONFLICTED; when it is itself queued; for the default branch"
              + " and a released tag, which every request carries; and for the request's only"
              + " branch besides the default one, which is withdraw's job. qits:admin,"
              + " qits:admin-agent, qits:system and the project's delivery desk (qits:desk-admin)"
              + " may move any source; another agent (qits:agent) only a branch in its git_refs,"
              + " in its own project, and 403 otherwise.")
  public MoveReleaseRequestSource.Response moveSource(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      MoveReleaseRequestSource body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    String branch = body == null ? null : body.branch();
    if (identity.hasRole(AgentAccess.DESK_ADMIN_ROLE)) {
      requireDeskRequest(repoId, requestId);
    } else {
      requireAgentRequest(repoId, requestId);
      if (AgentAccess.isBoundAgent(identity, WIDER)
          && !AgentAccess.coversBranch(identity, branch)) {
        throw new DomainException(
            403,
            "An agent may move only a branch in its git_refs, its own work's; "
                + branch
                + " is not. The branch's own agent or the delivery desk moves it.");
      }
    }
    ReleaseRequests.Moved moved =
        releaseRequests.moveSource(
            requestId, branch, body == null ? null : body.reason(), caller());
    return new MoveReleaseRequestSource.Response(moved.from(), moved.to());
  }

  /**
   * Whom a write is attributed to: the authenticated principal, or null for an anonymous caller.
   * Never a name the body states (qits-1673) — see the class javadoc.
   */
  private String caller() {
    return identity.isAnonymous() ? null : identity.getPrincipal().getName();
  }

  /** @param reason optional sentence recorded on the request; a default names the caller. */
  public static record WithdrawReleaseRequest(String reason) {
    public record Response(ReleaseRequestDto request) {}
  }

  /**
   * <b>Withdraw an open request — a person's, an agent's for its own work, or a machine's.</b> The
   * class role list applies, so {@code qits:admin}, {@code qits:admin-agent}, {@code qits:system}
   * and a bound {@code qits:agent} all reach it. qits-maintenance uses it as {@code qits:system}
   * (qits-1133) to close a main-only dependency-bump request whose pre-run found nothing to bump:
   * {@code POST /projects/api/repositories/{repoId}/release-requests/{requestId}/withdraw} with
   * {@code {"reason":"…"}}; the reason becomes the request's {@code detail}. Withdrawn is terminal,
   * the request's queued or running runs are asked to stop, and the next ask mints a fresh request.
   */
  @POST
  @Path("/{requestId}/withdraw")
  @Operation(
      operationId = "withdrawReleaseRequest",
      summary = "Withdraw an open release request",
      description =
          "The ask is moot — nothing should land this branch. WITHDRAWN is terminal and frees the"
              + " branch: the next release ask mints a fresh request. A request already RELEASED or"
              + " WITHDRAWN answers 409. A deleted branch withdraws its open request"
              + " automatically; this route is the operator's spelling for every other reason —"
              + " and qits-maintenance's (qits:system), for a main-only bump request whose"
              + " pre-run found nothing to bump.")
  public WithdrawReleaseRequest.Response withdraw(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      WithdrawReleaseRequest body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    requireAgentRequest(repoId, requestId);
    String actor = identity.isAnonymous() ? null : identity.getPrincipal().getName();
    return new WithdrawReleaseRequest.Response(
        releaseRequests.withdraw(requestId, body == null ? null : body.reason(), actor));
  }

  /**
   * @param hold whether the request's deploy waits for a person at qits-deployments: {@code true}
   *     holds it, {@code false} releases the hold. Required — an absent one is a 400, never read
   *     as either.
   * @param reason why, in one line of at most 120 characters (qits-2806), or absent for none.
   *     qits-deployments quotes it in the issue of the held deploy.
   */
  public static record SetReleaseRequestDeployHold(
      Boolean hold,
      @Schema(
              description =
                  "Why, in one line of at most 120 characters; absent or blank for none. It is"
                      + " stored with who switched the hold and quoted in the issue qits-deployments"
                      + " files for the held deploy.",
              maxLength = 120)
          String reason) {
    @Schema(name = "SetReleaseRequestDeployHoldResponse")
    public record Response(ReleaseRequestDto request) {}
  }

  /**
   * <b>Hold this request's deploy for a person, or stop holding it</b> (qits-2268). With the hold
   * on, the release is tagged and published as ever, and the deployment request qits-deployments
   * opens for it waits until somebody approves it there ({@code qits deployments requests approve
   * --request <id>}); the value rides out on {@code SCMRelease.deployHold} at release time, which is
   * why it must be set before the request releases.
   *
   * <p><b>Open to every person and every agent, and NOT bound to the caller's project</b> (owner
   * ruling): like {@link #rerunPhase} it decides nothing about the release — it only adds a person's
   * yes in front of its deploy — so there is nothing for a binding to protect. {@code qits:desk} is
   * named because the desk is one of those callers; {@code qits:system} is not, since a machine
   * holding a deploy for a person is nobody's ask. The switch is attributed to the caller's
   * principal, as every write here is.
   */
  @jakarta.ws.rs.PUT
  @Path("/{requestId}/deploy-hold")
  @jakarta.annotation.security.RolesAllowed({
    "qits:admin",
    "qits:admin-agent",
    "qits:desk-admin",
    "qits:desk",
    "qits:agent"
  })
  @Operation(
      operationId = "setReleaseRequestDeployHold",
      summary = "Hold this request's deploy for a person's approval, or release the hold",
      description =
          "With hold true, the release is tagged and published as ever and its deployment request"
              + " at qits-deployments waits until somebody approves it there (qits deployments"
              + " requests approve --request <id>); hold false releases the hold. The value is read"
              + " when the request releases, so it may be switched while the request is PENDING,"
              + " READY, REJECTED or CONFLICTED, and any other state is a 409. Asking for the value"
              + " the request already has changes nothing. Nothing is re-folded and no state"
              + " moves. deployHoldBy and deployHoldAt on the answer name who last switched it and"
              + " when, off as well as on, and deployHoldReason the reason that switch gave (null"
              + " for none). The same hold with a different reason records the new reason. A"
              + " missing hold, or a reason that spans lines or holds more than 120 characters, is"
              + " a 400, an unknown request a 404. Every person and every agent may switch it, in"
              + " any project.")
  public SetReleaseRequestDeployHold.Response setDeployHold(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      SetReleaseRequestDeployHold body) {
    if (body == null || body.hold() == null) {
      throw new DomainException(400, "hold is required: true holds the deploy, false releases it.");
    }
    String reason = ReleaseRequests.deployHoldReason(body.reason());
    requestId = releaseRequests.resolveId(repoId, requestId);
    return new SetReleaseRequestDeployHold.Response(
        releaseRequests.setDeployHold(requestId, body.hold(), reason, caller()));
  }

  /**
   * @param mergedSha the fold being approved — <b>required</b>, and the whole reason this body
   *     exists rather than the route being a bare POST. A person approves content: they read what
   *     the fold brought in and said yes to <em>that</em>. A push landing between the reading and
   *     the click re-folds the request onto content they have never seen, and a door that took the
   *     sha off the row would transfer their yes to it silently. So the caller states what it is
   *     approving, and a sha that is no longer current is a 409 <b>naming the one that is</b> — so
   *     the SPA can say what changed and offer the re-read rather than reporting a conflict.
   * @param note what to put on the record, or absent for nothing. Optional here and rarely used: an
   *     approval usually says nothing, which is why only the sha is {@code @NotBlank}.
   */
  public static record ApproveReleaseRequest(@NotBlank String mergedSha, String note) {
    public record Response(ReleaseRequestDto request) {}
  }

  @POST
  @Path("/{requestId}/approve")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  @Operation(
      operationId = "approveReleaseRequest",
      summary = "Approve this request's current fold, satisfying what the caller may satisfy",
      description =
          "The approval gate holds a request while any of its approval requirements"
              + " (approvalRequirements) is open; each names the approval roles that may satisfy"
              + " it — person, agent (an agent of the request's own project) or agent@<project"
              + " slug>. An approval records the caller and the roles it holds, and satisfies every"
              + " requirement it qualifies for. mergedSha is required and names the fold being"
              + " approved; a stale one answers 409 naming the fold the request is on now. The gate"
              + " is re-asked immediately, so a fold whose build is already green releases on the"
              + " click. 409 also for a request that has concluded or is already being released, for"
              + " one with no fold yet, for a fold with no approval requirement, and for one whose"
              + " requirements are all satisfied already. 403 when the caller holds no role an open"
              + " requirement admits, or is one of the request's authors where a requirement"
              + " excludes them; the message names each open requirement and its roles. Who counts"
              + " is proved by this service: a person is qits:admin from a browser session or a"
              + " person's qits CLI token; an agent is its own workspace token carrying its"
              + " project. Asserted identity headers, service clients and qits:system answer 403.")
  public ApproveReleaseRequest.Response approve(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      ApproveReleaseRequest body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return new ApproveReleaseRequest.Response(
        releaseRequests.approve(
            requestId,
            body == null ? null : body.mergedSha(),
            body == null ? null : body.note(),
            decider()));
  }

  /**
   * @param mergedSha the fold being declined, on exactly the terms {@link ApproveReleaseRequest}
   *     states — a no is a statement about content too, and refusing a fold the decider never read
   *     is as wrong as approving one.
   * @param note why. Optional, like the approval's, and this is the one that should usually be
   *     there: the sentence becomes the request's own {@code detail}, so it is what the person who
   *     has to answer the decline reads first.
   */
  public static record DeclineReleaseRequest(@NotBlank String mergedSha, String note) {
    public record Response(ReleaseRequestDto request) {}
  }

  @POST
  @Path("/{requestId}/decline")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  @Operation(
      operationId = "declineReleaseRequest",
      summary = "Refuse this request's current fold, answerably",
      description =
          "The request is REJECTED carrying the decider's own sentence as its detail. This is NOT a"
              + " withdrawal and the two must not be read as degrees of the same thing: a decline"
              + " judges CONTENT and is answerable by a new fold — push a fix onto a participating"
              + " branch, the request re-folds, the decision no longer names the fold it is on, and"
              + " it is pending both gates again — while withdraw judges the ASK, is terminal, frees"
              + " the branches and makes the next release ask mint a fresh request. Same body and"
              + " same refusals as approve, mergedSha included, except that a decline needs no open"
              + " requirement: 409 only where the fold has none, and 403 where the caller qualifies"
              + " for none of them. A decline holds the fold only when its approver qualified for a"
              + " requirement, until a re-fold or the same approver approves. No unattended-gate"
              + " ticket is filed: somebody just said no, so somebody is watching by definition."
              + " Verified exactly as approve verifies its caller.")
  public DeclineReleaseRequest.Response decline(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      DeclineReleaseRequest body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return new DeclineReleaseRequest.Response(
        releaseRequests.decline(
            requestId,
            body == null ? null : body.mergedSha(),
            body == null ? null : body.note(),
            decider()));
  }

  /**
   * Who is deciding, and which approval roles they hold. Not {@link #caller()}: the other writes
   * are attributed to the bare principal, while a decision's actor is the gate's whole subject and
   * has to be <em>proved</em> a person or an agent, not merely be authenticated.
   *
   * <p>The role is only the first filter: the approver comes from {@link ApproverCheck}, which
   * answers 403 unless this service proved a person (qits-891) or an agent itself — so the name is
   * the proof's, never the forwarded principal's.
   */
  private Approver decider() {
    return approvers.requireApprover();
  }

  public static record GetReleaseRequestApprovalEligibility() {
    public record Response(ApprovalEligibilityDto eligibility) {}
  }

  @GET
  @Path("/{requestId}/approval-eligibility")
  @Operation(
      operationId = "getReleaseRequestApprovalEligibility",
      summary = "What the caller may approve or decline on this request's current fold",
      description =
          "The per-viewer read behind the Approve and Decline buttons (epic qits-1038), from the"
              + " same proof the doors check. viewer is the name the caller would decide under (its"
              + " principal where it holds no approval role); heldRoles the approval roles this"
              + " service proved it holds, relative to the request (agent for an agent of the"
              + " request's own project); eligibleRequirementIds every requirement of the current"
              + " fold it may satisfy, open or already satisfied. Approve is meaningful where an id"
              + " names an open requirement, Decline where there is any. Asserted headers prove"
              + " nothing and answer empty roles, never a 403.")
  public GetReleaseRequestApprovalEligibility.Response approvalEligibility(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    String principal = identity.isAnonymous() ? null : identity.getPrincipal().getName();
    return new GetReleaseRequestApprovalEligibility.Response(
        releaseRequests.eligibility(requestId, approvers.approver().orElse(null), principal));
  }

  public static record ListReleaseRequestApprovals() {
    public record Response(List<ReleaseRequestApprovalDto> approvals) {}
  }

  @GET
  @Path("/{requestId}/approvals")
  @Operation(
      operationId = "listReleaseRequestApprovals",
      summary = "Every decision made about this request, newest first",
      description =
          "The trail across every fold the request has ever had, superseded ones included — what was"
              + " refused, what was changed in answer to it and what was accepted in the end. Each"
              + " entry names the mergedSha it judged, which is what says which fold it was about;"
              + " compare it against the request's current mergedSha to see which entry still"
              + " counts (at most one does, the newest at that sha). Rows are never edited and never"
              + " deleted, so a change of mind is a further entry rather than a correction. An empty"
              + " list is the ordinary answer for a request nobody has decided on and for one whose"
              + " repository is not approval-gated; only an unknown request is a 404.")
  public ListReleaseRequestApprovals.Response approvals(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return new ListReleaseRequestApprovals.Response(releaseRequests.approvals(requestId));
  }

  public static record ListReleaseRequests() {
    public record Response(List<ReleaseRequestDto> requests) {}
  }

  /**
   * <b>{@code qits:ci-run} reaches this read too</b> (qits-1193): the changelog step, {@code qits
   * artifacts publish changelog}, reads a repository's earlier cuts with {@code state=all} to carry
   * the commits of releases that preceded it and never published a changelog of their own. The
   * class pair is replaced rather than widened, as every method-level {@code @RolesAllowed} here
   * does, so the grant is this one read.
   *
   * @param state which requests to answer, in the vocabulary the project-wide route uses: omitted
   *     means the open ones plus the last ten released, {@code all} means every state, and a state's
   *     own name narrows to it. A word naming no state is a 400.
   */
  @GET
  @jakarta.annotation.security.RolesAllowed({
    "qits:admin",
    "qits:admin-agent",
    "qits:desk-admin",
    "qits:system",
    "qits:agent",
    "qits:ci-run"
  })
  @Operation(
      operationId = "listRepositoryReleaseRequests",
      summary = "This repository's release requests",
      description =
          "Newest first. With no state the answer is the open requests — everything that can still"
              + " move — plus the last 10 released, so that a release does not vanish off the page"
              + " the moment it lands. Pass state=all for the whole history (WITHDRAWN included), or"
              + " a state name (PENDING, READY, RELEASED, REJECTED, FAILED, CONFLICTED, WITHDRAWN)"
              + " to narrow to one.")
  public ListReleaseRequests.Response list(
      @PathParam("repoId") String repoId, @QueryParam("state") String state) {
    return new ListReleaseRequests.Response(releaseRequests.listByRepo(repoId, state));
  }

  public static record GetReleaseRequest() {
    public record Response(ReleaseRequestDto request) {}
  }

  @GET
  @Path("/{requestId}")
  @Operation(operationId = "getReleaseRequest", summary = "One release request")
  public GetReleaseRequest.Response get(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return new GetReleaseRequest.Response(releaseRequests.get(requestId));
  }

  /**
   * <b>{@code qits:ci-run} reaches this read too</b> (qits-1142): the CI step's run token, so a
   * step can read back the commits its own release request's fold brought in. The class pair is
   * replaced rather than widened, as every method-level {@code @RolesAllowed} here does, so the
   * grant is this one read and nothing else on the class.
   */
  @GET
  @Path("/{requestId}/commits")
  @jakarta.annotation.security.RolesAllowed({
    "qits:admin",
    "qits:admin-agent",
    "qits:desk-admin",
    "qits:system",
    "qits:agent",
    "qits:ci-run"
  })
  @Operation(
      operationId = "listReleaseRequestCommits",
      summary = "The commits this request's fold brought in",
      description =
          "The fold minus every release tag that does not contain it — main only ever advances by"
              + " merging released tags, so what is left is exactly what the request's sources"
              + " contributed over what was already shipped. It stays the same answer after the"
              + " release reaches main, which neither mergedSha^1 nor a live read of main does. The"
              + " version"
              + " bump is not in the list: the release commits the rewritten manifests ON TOP of the"
              + " fold. An empty list is never an error — detail says whether nothing has been"
              + " folded yet, the fold is no longer in the repository's history, or the fold"
              + " genuinely added nothing.")
  public ReleaseRequestCommitsDto commits(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseRequests.mergedCommits(repoId, requestId);
  }

  @GET
  @Path("/{requestId}/changes")
  @Operation(
      operationId = "listReleaseRequestChanges",
      summary = "The files this request's fold changed",
      description =
          "Diffed against the newest release tag that does not contain the fold, resolved to one"
              + " commit with merge-base — never mergedSha^1 (a re-fold's first parent is the"
              + " previous fold, and a fast-forwarded fold is no merge commit at all) and never"
              + " merge-base(mergedSha, main), which reports nothing once the release reaches main."
              + " base and baseTag name what was used; a repository that has never released is"
              + " diffed against the empty tree. An empty list is never an error — detail says"
              + " whether nothing has been folded yet, the fold is no longer in the repository's"
              + " history, or the fold changed nothing. Over 2000 paths the answer is the first 2000"
              + " with truncated set and the total in detail.")
  public ReleaseRequestChangesDto changes(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseRequests.foldChanges(repoId, requestId);
  }

  @GET
  @Path("/{requestId}/dependency-changes")
  @Operation(
      operationId = "listReleaseRequestDependencyChanges",
      summary = "What the dependency bumps in this request's fold moved",
      description =
          "The fold's own commits whose subject reads bump(…): N dependencies (also behind a"
              + " chore(…): prefix), at most 50, as qits-maintenance recorded each: one entry per"
              + " moved pin, in commit order and then the bump's own, with the upstream releases it"
              + " pulled in — each with its release request, that request's project slug (null"
              + " where no repository of the upstream's name is known) and the tickets its"
              + " changelog names, each with its title and project slug (null where unknown). An"
              + " empty list is never an error, and neither is qits-maintenance not answering —"
              + " detail says whether nothing has been folded yet, the fold carries no dependency"
              + " bump, or qits-maintenance did not answer and why.")
  public ReleaseRequestDependencyChangesDto dependencyChanges(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseRequests.dependencyChanges(repoId, requestId);
  }

  @GET
  @Path("/{requestId}/changes/diff")
  @Operation(
      operationId = "getReleaseRequestChangeDiff",
      summary = "The patch of one file in this request's fold",
      description =
          "The unified diff of path, against the same base …/changes lists: the newest release tag"
              + " that does not contain the fold, resolved with merge-base, or the empty tree for a"
              + " repository that has never released. An empty diff is never an error — a binary"
              + " file, a pure rename, a fold that is not there any more and a patch over ~1 MiB all"
              + " answer their change type with no text.")
  public CommitFileDiffDto changeDiff(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      @QueryParam("path") @NotBlank String path) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseRequests.foldFileDiff(repoId, requestId, path);
  }

  @GET
  @Path("/{requestId}/changes/submodule")
  @Operation(
      operationId = "getReleaseRequestSubmoduleChanges",
      summary = "One submodule this request's fold moves, expanded into its own history",
      description =
          "A wrapper's release is almost entirely 160000 gitlinks, and the fold's own patch for one"
              + " is a pair of opaque Subproject commit lines. This answers what the release"
              + " actually does: the sibling repository the path resolves to through the fold's own"
              + " .gitmodules, the two pins, and that repository's commits and changed files between"
              + " them. path addresses a gitlink of THIS fold and there is no repository parameter —"
              + " the fold is re-diffed at that one path and must report a 160000-to-160000"
              + " modification, so the only repositories reachable here are the ones the request"
              + " under review pins. Nothing is ever an error: nothing folded yet, a fold the"
              + " repository no longer holds, a path the fold does not move, a path the manifest does"
              + " not declare, a name no repository of this project answers to, a pin the sibling"
              + " does not contain and a sibling that could not be read all answer 200 with the"
              + " reason in detail. An added or removed gitlink names its one pin and is not"
              + " expandable. Over 2000 paths the file list is capped with truncated set.")
  public SubmoduleChangesDto submoduleChanges(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      @QueryParam("path") @NotBlank String path) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseRequests.foldSubmoduleChanges(repoId, requestId, path);
  }

  @GET
  @Path("/{requestId}/changes/submodule/diff")
  @Operation(
      operationId = "getReleaseRequestSubmoduleChangeDiff",
      summary = "The patch of one file inside a submodule this request's fold moves",
      description =
          "The unified diff of file within the submodule at path, taken in the SIBLING repository"
              + " between the two pins this fold moves between — the patch …/changes/submodule lists"
              + " as a changed file. Same resolution and same authorisation as that read: path"
              + " selects a gitlink of this fold and file selects a path inside it, so the pair"
              + " cannot reach a repository the fold does not pin. An empty diff is never an error —"
              + " a binary file, a pure rename, a chain that stopped for any of the reasons"
              + " …/changes/submodule reports in detail, and a patch over ~1 MiB all answer their"
              + " change type with no text.")
  public CommitFileDiffDto submoduleChangeDiff(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      @QueryParam("path") @NotBlank String path,
      @QueryParam("file") @NotBlank String file) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseRequests.foldSubmoduleFileDiff(repoId, requestId, path, file);
  }

  @GET
  @Path("/{requestId}/artifacts")
  @Operation(
      operationId = "getReleaseRequestArtifacts",
      summary = "What this release published, and whether anything deploys it",
      description =
          "Read out of the released tag's own tree: deployable is whether it declares"
              + " .config/qits/deployments.yml, and artifacts is what its release recipe declares"
              + " plus the userflow bundle its QA pipeline publishes (at the fold's sha, not at the"
              + " version). A request that has not released answers 200 with version null and a"
              + " detail saying so; a git host that cannot be asked and a recipe that will not parse"
              + " do the same. A repository that declares no recipe published nothing, and says so"
              + " with an empty list and no detail at all.")
  public ReleaseArtifactsDto artifacts(
      @PathParam("repoId") String repoId, @PathParam("requestId") String requestId) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return releaseArtifacts.of(repoId, requestId);
  }

  public static record RerunReleasePipelinePhase() {
    public record Response(ReleaseRequestDto request) {}
  }

  /**
   * Run one <b>phase</b> of this release again.
   *
   * <p><b>A phase is a unit of work with a state and a rerun, and there are exactly three.</b>
   * {@code QA} is the qits-ci run at the fold, {@code PUBLISH} the qits-ci run at the tag, {@code
   * DEPLOY} the qits-deployments deployment request for the released version. A <em>step</em> inside
   * one of those runs is not a phase and neither is any other part a run is split into: each is
   * part of a run, and running the run again is what this door does. Adding a fourth word
   * here would be a statement that a fourth thing can be re-run on its own.
   *
   * <p><b>{@code qits:admin}, {@code qits:system} and {@code qits:agent}</b> — and that is a
   * deliberate difference from {@code approve}/{@code decline} one method up rather than an
   * oversight. Those two are a sign-off and stay {@code qits:admin} alone: a machine may ask for a
   * release and may not judge one, because a gate a machine could satisfy is not that gate. A rerun
   * judges nothing. It re-asks a question whose answer arrives where it always did, so the sweeps
   * and robots that already drive this surface are entitled to press it, and so is an agent.
   *
   * <p><b>The agent is on the list because a gate fails for reasons that are not the change's.</b> A
   * gating run dies on the estate rather than on the diff: a native-image step OOM-killed by what
   * else the host was building, a buildkit that could not resolve a sibling service's DNS name while
   * that service was being redeployed. Whoever is watching the request is exactly who finds that
   * out, and before this an agent had two moves, both bad — withdraw and re-ask, minting a new
   * request id for no reason at all, or wait for some unrelated release to move {@code main} and
   * refold the rejection away.
   *
   * <p><b>It is deliberately NOT bound to the caller's own work, unlike the four writes above.</b>
   * Those state something — which branch is released, how urgently, that the ask is moot — so
   * {@code requireAgentRequest} holds each of them to the token's {@code project} and {@code
   * git_refs}. There is nothing here to hold: no state, no gate and no row moves, the new run
   * reports on the bus exactly as the first one did, and qits-ci decides for itself whether the
   * phase can be asked again at all. So re-asking somebody else's question gains the asker nothing,
   * and a binding would buy no safety while costing the ordinary case — an agent that watched a
   * neighbouring release die on the same OOM would have to fetch a person. Read against the
   * sign-off, that is the whole rule of this surface: press a button that decides nothing, never one
   * that decides something.
   *
   * <p>The answer is the whole {@link ReleaseRequestDto}, the same envelope every other verb here
   * answers with, so the caller replaces its row rather than guessing what moved — and what moved is
   * nothing: no state, no gate and no row. The new run reports on the bus exactly as the first one
   * did.
   */
  @POST
  @Path("/{requestId}/pipeline/{phase}/rerun")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
  @Operation(
      operationId = "rerunReleasePipelinePhase",
      summary = "Run one phase of this release again",
      description =
          "phase is QA, PUBLISH or DEPLOY — the three phases of a release pipeline. QA and PUBLISH"
              + " ask qits-ci to re-fire that phase's run; DEPLOY re-posts the release onto"
              + " qits-deployments, which is the door a redeploy has always gone through. Nothing"
              + " about the request changes: no state moves, no gate is re-decided and no event is"
              + " published here — the new run reports on the bus exactly as the first one did, so"
              + " the answer is the request as it stands and the result arrives later. 409 carries"
              + " qits-ci's OWN sentence where it refuses, because that sentence is the fact worth"
              + " having: that the phase's newest run succeeded and its verdict is spent, that the"
              + " phase has never run, or that it is running right now. DEPLOY is a 409 for a"
              + " request that has not released (no version, so nothing to deploy) and for a"
              + " repository that declares no deployment at all. 404 for an unknown request or one"
              + " that is not this repository's, 400 for a word naming no phase, 503 where the"
              + " sibling service is not configured.")
  public RerunReleasePipelinePhase.Response rerunPhase(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      @PathParam("phase") String phase) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return new RerunReleasePipelinePhase.Response(
        releaseRequests.rerunPhase(repoId, requestId, phase));
  }

  /**
   * What the automation re-run door answers: the far side's id for the run it accepted. Registered
   * for reflection because the door returns a plain {@code Response}, so the native image cannot see
   * this type and every accepted re-run answered 500.
   */
  public static record RerunReleaseRequestAutomation() {
    @io.quarkus.runtime.annotations.RegisterForReflection
    public record Response(String id) {}
  }

  /**
   * Run one <b>release-request automation</b> again, now, on this request's current fold — the
   * release request page's Re-run button, forwarded to qits-maintenance (epic qits-978).
   *
   * <p>Open to the class's three roles and unbound, on {@link #rerunPhase}'s reasoning: it decides
   * nothing. The run's outcome is read back the way every automation outcome is, and whether the
   * kind can run again at all is qits-maintenance's call — so a run already active, a request that is
   * settled, bumping turned off and an unknown kind come back as that service's own status and
   * sentence. A REJECTED request is not settled (qits-1178): a rerun is how a stale output that
   * failed QA is regenerated, and its commit re-folds the request and makes it PENDING again.
   *
   * <p>A 503 means the ask never reached qits-maintenance and nothing ran; a 504 means it was sent
   * and not answered in time, so the run may exist (qits-1625) — the two are kept apart because a
   * caller's next move differs.
   */
  @POST
  @Path("/{requestId}/automations/{kind}/runs")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
  @Operation(
      operationId = "rerunReleaseRequestAutomation",
      summary = "Run one release-request automation again on this request's current fold",
      description =
          "kind is the automation's wire name — estate-pins, screenshot-baselines, … — and the"
              + " ask is forwarded to qits-maintenance, which runs it on the request's current fold"
              + " now, skipping carry-over and applicability (so a repository's first screenshot"
              + " references come from here). 202 with the run's id; its outcome shows on the"
              + " request's automations as every outcome does. A REJECTED request takes it too:"
              + " this is how a stale output that failed QA is regenerated — the run commits to"
              + " maintenance/automations/<kind>/<request>, that branch joins or moves, and the"
              + " request re-folds and is PENDING again. qits-maintenance's refusals pass through"
              + " with their status and sentence: 409 when one is already active for this request"
              + " and kind, the request is RELEASED, FINALIZED, OBSOLETE or WITHDRAWN, the request"
              + " has no fold, or bumping is off; 404"
              + " for an unknown kind. 404 also for an unknown request or one that is not this"
              + " repository's, and 503 where qits-maintenance is not configured or cannot be"
              + " reached — nothing ran. 504 where the ask was sent and qits-maintenance did not"
              + " answer in time: whether the run was opened is unknown, the sentence names where"
              + " to look, and a second press answers 409 if it was.")
  public jakarta.ws.rs.core.Response rerunAutomation(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      @PathParam("kind") String kind) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    return jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.ACCEPTED)
        .entity(
            new RerunReleaseRequestAutomation.Response(
                releaseRequests.rerunAutomation(repoId, requestId, kind)))
        .type(MediaType.APPLICATION_JSON)
        .build();
  }

  /**
   * @param foldSha the fold being waived, as the caller last saw it — required for {@link
   *     ApproveReleaseRequest#mergedSha}'s reason: a waiver is about content, and a push that lands
   *     first is a 409 naming the fold the request is on now
   * @param reason why this fold may ship without its automations. Required: a waiver nobody can
   *     explain later is the one worth refusing.
   */
  public static record WaiveReleaseRequestAutomations(
      @NotBlank String foldSha, @NotBlank String reason) {
    public record Response(ReleaseRequestDto request) {}
  }

  /**
   * <b>Waive the automations gate for one fold</b> — a person's escape for the day qits-maintenance
   * itself is broken and its own fix would otherwise hold behind it. {@code qits:admin} alone and a
   * verified person, on {@link #approve}'s terms: letting a fold through without its regenerations
   * is a sign-off, and a gate a machine could waive is not this gate.
   *
   * <p>{@code qits:admin-agent} is admitted too (qits-628 follow-up); remove it here if this door
   * must stay human-only. So is the project's delivery desk (qits-1596), proved from its own
   * delivery token and bound to its project ({@link PersonCheck#requireAdminOrDesk}); the desk's
   * token subject is the actor recorded.
   */
  @POST
  @Path("/{requestId}/automations/waivers")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
  @Operation(
      operationId = "waiveReleaseRequestAutomations",
      summary = "Waive the automations gate for this request's current fold",
      description =
          "Recorded durably, like an approval, and about one fold: foldSha names the fold being"
              + " waived and a stale one answers 409 naming the fold the request is on now. A later"
              + " re-fold leaves the waiver behind and the gate holds again. The gate is re-asked"
              + " immediately and the request comes back as it then stands. 409 also for a request"
              + " that is READY or has concluded, one with no fold yet, and a repository the"
              + " automations gate does not hold; 400 for a blank foldSha or reason. A person —"
              + " qits:admin, verified by this service from a browser session or a person's qits"
              + " CLI token — or the project's delivery desk (qits:desk, its own delivery token, in"
              + " its own project; recorded under its token subject). 403 for asserted identity"
              + " headers alone, agents, service clients, and another project's desk."
              + " qits:admin-agent admitted too (qits-628 follow-up).")
  public WaiveReleaseRequestAutomations.Response waiveAutomations(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      WaiveReleaseRequestAutomations body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    String actor = personOrDesk(repoId, requestId);
    return new WaiveReleaseRequestAutomations.Response(
        releaseRequests.waiveAutomations(
            repoId,
            requestId,
            body == null ? null : body.foldSha(),
            body == null ? null : body.reason(),
            actor));
  }

  /**
   * @param upstreamRequestId the upstream request this request need no longer wait for: its uuid or
   *     its qualified id ({@code <repo>-rr-<n>}), looked up in this request's project
   * @param note what to put on the record, or absent for nothing
   */
  public static record OverrideReleaseRequestUpstream(
      @NotBlank String upstreamRequestId, String note) {
    public record Response(ReleaseRequestDto request) {}
  }

  /**
   * <b>Override gate 3 for one upstream request</b> (epic qits-897, qits-914): this request may
   * start QA although that upstream request is still building. A person or the project's delivery
   * desk: {@link #waiveAutomations}' roles — approve's person roles and {@code qits:desk}, without
   * the {@code qits:agent} that approve admits for its eligibility rules — and then {@link
   * PersonCheck#requireAdminOrDesk}, whose answer is the name recorded (the desk's token subject,
   * qits-1596). An agent or a machine that could lift the gate would make it no gate; the desk is
   * the owner's own loop, bound to its project.
   */
  @POST
  @Path("/{requestId}/upstream-overrides")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
  @Operation(
      operationId = "overrideReleaseRequestUpstream",
      summary = "Let this request start QA although one upstream request is still building",
      description =
          "Gate 3 (upstream-in-flight) holds a PENDING request before QA while a release request in"
              + " a repository upstream of it is building: a QA run going at its fold, READY, or"
              + " publishing. This override lifts gate 3 for the one upstream request named by"
              + " upstreamRequestId (a uuid or a qualified id, in this request's project) and lifts"
              + " nothing else: another active upstream still holds, and every other gate is"
              + " untouched. The override is about the pair, not a fold: a re-fold of either"
              + " request keeps it, and so does the upstream going inactive and building again;"
              + " overriding the same pair again rewrites it. The gate is re-asked immediately and"
              + " the request comes back as it then stands, the upstream's check PASSED and naming"
              + " who overrode. 404 for a request or upstream request that does not exist; 409"
              + " unless the request is PENDING with a fold and no QA verdict at it; 409 'The"
              + " override is moot' unless the upstream request is building now and upstream of"
              + " this one. Only a person — qits:admin, verified by this service from a browser"
              + " session or a person's qits CLI token — or the project's delivery desk (qits:desk,"
              + " its own delivery token, in its own project; recorded under its token subject)."
              + " Asserted identity headers, service clients, agents, qits:system and another"
              + " project's desk answer 403.")
  public OverrideReleaseRequestUpstream.Response overrideUpstream(
      @PathParam("repoId") String repoId,
      @PathParam("requestId") String requestId,
      OverrideReleaseRequestUpstream body) {
    requestId = releaseRequests.resolveId(repoId, requestId);
    String actor = personOrDesk(repoId, requestId);
    return new OverrideReleaseRequestUpstream.Response(
        releaseRequests.overrideUpstream(
            requestId,
            body == null ? null : body.upstreamRequestId(),
            body == null ? null : body.note(),
            actor));
  }

  // ---- what an agent may reach ---------------------------------------------------------------

  /**
   * A caller holding one of these is judged as before, even if it also holds the agent role.
   * {@code qits:admin-agent} is named explicitly beside {@code qits:admin} (qits-628 follow-up)
   * rather than implied, so it can be removed here without touching the others if this binding
   * must ever apply to it.
   */
  private static final String[] WIDER = {
    AgentAccess.ADMIN_ROLE, AgentAccess.ADMIN_AGENT_ROLE, AgentAccess.SYSTEM_ROLE
  };

  /**
   * The delivery desk never opens a release request and never joins one (qits-1596): it holds the
   * coordinator's rights except a commit or a push, and putting a branch on a request is how a
   * change reaches main. Refused by the role, before anything is read, so the refusal does not
   * depend on its empty {@code git_refs}.
   */
  private void refuseDesk(String what) {
    if (AgentAccess.isDesk(identity)) {
      throw new DomainException(
          403, "The delivery desk does not " + what + "; the work's own agent does.");
    }
  }

  /**
   * A verified person's name, or the delivery desk's token subject when the desk decides in its
   * own project (qits-1596). The project is the repository's; a desk is also held to the request
   * being that repository's, as a bound agent is.
   */
  private String personOrDesk(String repoId, String requestId) {
    Repository repository = repositories.get(repoId); // 404 if absent
    String projectId = repository.project == null ? null : repository.project.id;
    String actor = persons.requireAdminOrDesk(projectId);
    if (AgentAccess.isDesk(identity)
        && persons.verifiedAdmin().isEmpty()
        && !repoId.equals(releaseRequests.get(requestId).repoId())) {
      throw new DomainException(
          403,
          "Release request "
              + releaseRequests.get(requestId).qualifiedId()
              + " is not a request of repository "
              + repoId
              + ".");
    }
    return actor;
  }

  /**
   * The delivery desk's {@code qits:desk-admin} reaches the requests of its own project's
   * repositories (qits-1665's move): the repository's project must be the token's, and the request
   * that repository's. A caller holding a wider role besides passes the project check, as {@link
   * AgentAccess#requireDeskProject} judges it.
   */
  private void requireDeskRequest(String repoId, String requestId) {
    Repository repository = repositories.get(repoId); // 404 if absent
    AgentAccess.requireDeskProject(
        identity, repository.project == null ? null : repository.project.id);
    if (!repoId.equals(releaseRequests.get(requestId).repoId())) {
      throw new DomainException(
          403,
          "Release request "
              + releaseRequests.get(requestId).qualifiedId()
              + " is not a request of repository "
              + repoId
              + ".");
    }
  }

  /** A bound agent reaches only the repositories of its own project. */
  private void requireAgentProject(String repoId) {
    if (!AgentAccess.isBoundAgent(identity, WIDER)) {
      return;
    }
    Repository repository = repositories.get(repoId); // 404 if absent
    String projectId = repository.project == null ? null : repository.project.id;
    if (!AgentAccess.coversProject(identity, projectId)) {
      throw new DomainException(
          403, "An agent may reach only the release requests of its own project.");
    }
  }

  /** A bound agent reaches only the requests of that repository. */
  private void requireAgentRequest(String repoId, String requestId) {
    if (!AgentAccess.isBoundAgent(identity, WIDER)) {
      return;
    }
    requireAgentProject(repoId);
    if (!repoId.equals(releaseRequests.get(requestId).repoId())) {
      throw new DomainException(
          403,
          "Release request "
              + releaseRequests.get(requestId).qualifiedId()
              + " is not a request of repository "
              + repoId
              + ".");
    }
  }

  /** A bound agent may put on a request only a branch its token may push. */
  private void requireAgentBranch(String branch) {
    if (AgentAccess.isBoundAgent(identity, WIDER) && !AgentAccess.coversBranch(identity, branch)) {
      throw new DomainException(
          403, "An agent may ask to release only a branch in its git_refs; " + branch + " is not.");
    }
  }
}
