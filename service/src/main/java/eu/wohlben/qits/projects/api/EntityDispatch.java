package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.entities.control.EntityDispatchService;
import eu.wohlben.qits.entities.control.EntityCommentService;
import eu.wohlben.qits.entities.control.EntityBlockState;
import eu.wohlben.qits.entities.control.EntityStateMachine;
import eu.wohlben.qits.entities.control.EntityStateMachine.Phase;
import eu.wohlben.qits.entities.control.Mover;
import eu.wohlben.qits.entities.control.WorkEntityService;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.entities.entity.EntityStatus;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.entities.entity.WorkTag;
import eu.wohlben.qits.entities.error.ConflictException;
import eu.wohlben.qits.projects.control.DevelopmentGuideDefaults;
import eu.wohlben.qits.projects.control.DevelopmentGuideService;
import eu.wohlben.qits.projects.control.ProjectConfig.DeliverySettings;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.control.WorkspaceAgentDispatch;
import eu.wohlben.qits.projects.control.WorkspaceAgentTurns;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.persistence.RefinementRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/**
 * <b>The one dispatch path</b> (qits-394): start the phase an entity's status implies, in the
 * workspace on its branch, and record whether the run continues past that phase. Every door that
 * puts an agent on an epic or a ticket comes through {@link #dispatch} — {@code POST
 * /work/{qualifiedId}/dispatch} through {@link DispatchDoors}, and the MCP tools.
 *
 * <h2>What it is, step by step, and why in this order</h2>
 *
 * <ol>
 *   <li><b>The row, of any archetype</b> (404). A feature or a task is a <b>409</b>: it holds a
 *       status of its own since qits-763, but nothing stands an agent on a piece of a plan — its
 *       phase is its epic's.
 *   <li><b>A block</b> (409, a ticket's or an epic's alike since qits-592), before the status, for
 *       the reason the ticket door always gave: the status there is one a phase runs under, so "no
 *       phase left" would be false, and the answer that sends a reader to the thread comes first.
 *   <li><b>A tag reserving it for a person</b> (409, qits-634): an entity tagged {@link
 *       WorkTag#RESERVED_FOR_HUMAN} is work an agent cannot complete, so no press puts one on it — a
 *       person's or the delivery desk's. Right after the block and for the block's reason: the status is one a phase
 *       runs under, and the answer that names the tag is the true one. The tag outlives every move,
 *       so a person does the work and moves its status by hand; clearing the tag lets it dispatch.
 *       <b>An assignee a person wrote</b> is refused right after it, for the same reason and to the
 *       same presses (409, qits-2259): writing the assignee is a person claiming the work, and the
 *       dispatch would overwrite the claim with its agent. The row records which write it was
 *       ({@code assigneeClaimed}) rather than reading the text, because the assignee every press
 *       writes is the agent's and nothing clears it — the next phase's press still goes through.
 *       Clearing the assignee lets it dispatch.
 *   <li><b>A refinement room, for the refine phase</b> (409, qits-3459): an item at REPORTED that
 *       has a refinement room is being refined there by a person, and a refine press would put an
 *       agent on the same draft — the collision the room's own open refuses the other way round
 *       ({@code RefinementService.findOrCreate}). Asked after the item's own refusals and before
 *       the phase. A room stays open through REFINED until the item resolves, but scope is frozen
 *       from REFINED on, so no later press is refused for it.
 *   <li><b>The phase</b>, from {@link PhasePrompts#phaseOf} — VERIFIED, DONE and DROPPED start
 *       none and are a <b>409</b> naming the status. REFINED starts none either (qits-887) and has a
 *       409 of its own, asked before the block: it waits for a person to schedule it
 *       (READY_FOR_DEV) — <b>unless the press is a person's FLOW press</b> (qits-1075), which is
 *       that scheduling: see "A person's Dispatch pre-approves the scheduling" below. Decided
 *       before anything is asked of anybody.
 *   <li><b>The port</b> (503 when absent) and <b>the address</b> ({@link EntityWorkspaces#require},
 *       409 for a project with no wrapper). Knowable without attempting anything.
 *   <li><b>The bit</b>, written onto the entity ({@code EntityDispatchService.setDispatchContinues}),
 *       <em>before</em> the dispatch: an agent that claimed its phase faster than this request
 *       returned must already find the answer the press gave. A dispatch that then fails leaves the
 *       bit saying what the person last asked for, which is harmless — it is read only when a
 *       transition happens with a workspace standing.
 *   <li><b>The move into the phase's "-ING" status</b> (qits-749): READY_FOR_DEV → IMPLEMENTING
 *       when the press starts implement, IMPLEMENTED → VERIFYING when it starts verify. The press is the
 *       moment that phase starts, so the platform records it in the same press rather than leaving
 *       it to anybody's hand. FLOW and PHASE alike — it is a fact about this press, not about what
 *       follows it. Made through {@link
 *       WorkEntityService#transitionFrom} directly, never through a route, so {@link PhaseAdvance}
 *       does not see it and no second prompt is pushed; the move is announced (one {@code
 *       EntityTransitioned}) like any other, and its record is that event and the audit row — the
 *       dispatch comment below is the only sentence on the thread. Before the dispatch, for the
 *       bit's reason. An entity already IMPLEMENTING or VERIFYING is not moved: a press there resumes
 *       its phase. A refine press moves nothing — REPORTED has no "-ING" status.
 *   <li><b>The dispatch</b>, with the entity as the workspace's {@link WorkspaceAgentDispatch.Subject}
 *       and the archetype's own turn. A failure surfaces as the port's 502/503 and nothing is written
 *       on the entity after it. <b>An agent already running</b> ({@code SKIPPED_RUNNING}) drops
 *       that turn on the far side; when this press moved the status (it scheduled, or it moved into
 *       the "-ING" status) nothing else would tell the agent — the move bypassed {@link
 *       PhaseAdvance} on purpose — so the turn goes to it through {@link WorkspaceAgentTurns}
 *       instead (qits-1559). That hand-off never fails the press nor undoes the move: an absent
 *       port, a throw or a turn not spoken is said on the thread and the status stands. A press that
 *       moved nothing (a re-press at IMPLEMENTING or VERIFYING, a REPORTED item while refine runs)
 *       hands nothing on: the agent is already on that phase.
 *   <li><b>The assignee</b> (qits-887): the agent the far side names ({@link
 *       WorkspaceAgentDispatch.Dispatch#agentIdentity}), or {@code agent <agentId>} when it named
 *       none, written through {@code EntityDispatchService.setAssignee} with an audit row. Every
 *       successful press writes it, whatever the phase and whoever pressed — a person or the
 *       delivery desk — because it records who is on the work, which is the agent. A refused or
 *       failed press writes nothing.
 *   <li><b>The record</b>: the entity's thread gets one comment naming the phase, the mode and the
 *       assignee — for a running agent, whether the phase this press started was handed to it
 *       (qits-1559) — and
 *       the hint of its archetype — {@code TICKETS} for a ticket, {@code EPICS} for an epic. Until
 *       qits-551 an epic had no thread and got the hint alone, so nothing on the epic said an agent
 *       had been put on it; its description is still the plan and is never written here.
 * </ol>
 *
 * <h2>Steps 1–4 are {@link #precheck}, and nothing after them is a refusal (qits-417)</h2>
 *
 * <p>Everything up to and including the address is decided without a write or a call out, and is
 * available on its own as {@link #precheck}, each refusal thrown as a {@link DispatchRefused}. The
 * press runs it first; from the bit onward every exception means the outcome is unknown — the bit
 * may be written, the far side may have stood a workspace up. The by-id overloads read the row fresh, in a transaction
 * of their own, so a caller that read it earlier is never handed its own stale read back.
 *
 * <h2>The bit is the whole difference between the two actions</h2>
 *
 * <p>{@link DispatchMode#FLOW} and {@link DispatchMode#PHASE} take this identical path and differ
 * only in what they write onto the row; {@link PhaseAdvance} reads it when the agent claims its
 * phase. So a second "Run the next phase" on an entity continues from its new status and records
 * PHASE again — which is the intended way to step an entity through by hand — and pressing
 * <em>Dispatch</em> on an entity a one-phase run left behind turns it back into a flow.
 *
 * <h2>A person's Dispatch pre-approves the scheduling (qits-1075)</h2>
 *
 * <p>Pressing <em>Dispatch</em> is a person saying "take this all the way", so the scheduling move a
 * person must make between refine and implement (REFINED → READY_FOR_DEV, {@code PERSON_APPROVAL})
 * is made on that press's authority rather than waited for. The {@link Mover} is the door's ({@code
 * EntityMovers.of}, qits-891's one definition of a person); the by-id overload taking a name is a
 * machine.
 *
 * <ul>
 *   <li><b>A person's FLOW press at REPORTED</b> writes their name onto the row ({@code
 *       EntityDispatchService.setPreApprovedBy}) beside the bit and before the refine turn goes
 *       out; {@link PhaseAdvance} spends it when the refine phase lands REFINED.
 *   <li><b>A person's FLOW press at REFINED</b> (unblocked) is the scheduling itself: REFINED →
 *       READY_FOR_DEV through {@link WorkEntityService#transitionFrom} as {@link Mover#person}, so
 *       every gate runs — a refusal ({@code ACCEPTANCE_CRITERIA}, say) is this press's 409 with the
 *       gate's words and nothing moves — then any pending pre-approval is cleared, and the press
 *       goes on exactly as a READY_FOR_DEV press does (into IMPLEMENTING, the implement turn).
 *   <li><b>A PHASE press</b> never grants one, and clears a pending one (it asked for one phase, so
 *       nothing is pre-approved past it). <b>A machine's press</b> neither grants nor clears —
 *       except the delivery desk's under {@code start_refined} (qits-1714, below), which grants and
 *       clears only its own {@link #DESK_PRE_APPROVAL} and never touches a person's.
 *   <li><b>Still refused at REFINED</b>: a machine's press and a PHASE press, with {@link
 *       #REFINED_WAITS}. A refused press writes nothing, the pre-approval included.
 * </ul>
 *
 * <h2>The delivery desk presses too, inside its project's declaration (epic qits-1440)</h2>
 *
 * <p>A {@link Mover#isDesk() desk} mover — a {@code qits:desk} token, bound to its {@code project}
 * claim — is refused, with no side effect and before every refusal above, in this order: an item of
 * another project (403), no rule named (400), the project's loop off (409), an issue (409), a
 * condition or unmet needs (409), then the slots (qits-2573, {@link DeskSlots}): an item of the
 * project waiting for a workspace (409 naming them: {@code 1 of this project's items waits for a
 * workspace: qits-2716. Dispatch again once its lease is granted.}), then no target able to grant a
 * workspace lease (409: {@code No target can grant a workspace lease now (running 3 of 3): ws-proof
 * runs its maximum of 3 WORKSPACE lease(s); localhost has no free WORKSPACE slot.}), and a REFINED
 * item while {@code start_refined} is off (the {@link #REFINED_WAITS} 409, saying so). A capacity
 * that cannot be read refuses nothing and warns. "Running" is an epic or a ticket of the project, not
 * DONE or DROPPED, not explicitly blocked (qits-1569), not held at REFINED or READY_FOR_DEV by an
 * unmet need (qits-2053), with an assignee and an ACTIVE agent ({@link
 * WorkspaceAgentDispatch#agentsFor}) whose workspace holds its lease; the item pressed is never
 * counted against itself ({@link RunningItems}). A blocked item waits on a person or on another
 * item, and holding a slot for it starved the backlog — five of them once stopped every dispatch for
 * two hours. The slots are the targets' real workspace capacity, derived, never configured
 * (qits-2573); the {@code max_running} setting that used to cap them is gone (qits-2728).
 *
 * <p><b>Start-refined.</b> With {@code front_desk.delivery.start_refined} on, a desk's FLOW press at
 * REFINED is the scheduling, exactly as a person's is: REFINED → READY_FOR_DEV under the mover
 * {@link Mover#withDeclaredApproval stamped} with the declaration, which {@code PERSON_APPROVAL}
 * accepts in a person's place (every other gate still runs), and {@code preApprovedBy} records
 * {@link #DESK_PRE_APPROVAL}. Every other machine is unchanged. The thread's comment names the rule.
 *
 * <p><b>A desk's FLOW press at REPORTED pre-approves the scheduling under start-refined</b>
 * (qits-1714), as a person's does under qits-1075: with the project's loop on and {@code
 * start_refined} declared, the press writes {@link #DESK_PRE_APPROVAL} onto the row, and {@link
 * PhaseAdvance} spends it when the refine phase lands REFINED — re-reading the declaration then,
 * and scheduling as the desk stamped with it. Without that the item sat REFINED with no desk
 * trigger to fire for it. With {@code start_refined} off the press writes nothing. A desk's PHASE
 * press clears a pending {@link #DESK_PRE_APPROVAL}. A desk press never writes over, nor clears, a
 * person's pre-approval: that is a person's word, and only a person's press takes it back. The
 * project's settings are read once, in the desk's own checks, which stamp the mover with the
 * declaration at REPORTED as well as at REFINED; at REPORTED the stamp schedules nothing (only a
 * REFINED item is scheduled at the press) and is read only by the pre-approval.
 *
 * <h2>Why a bean and not the controller's body</h2>
 *
 * <p>Three doors reach it and must not be three implementations; the old ones add nothing but their
 * own response shape (and, for the epic door, the freeze the older "Start implementation" button
 * always made first) — and both were removed in qits-399, leaving this the one path. It lives in {@code projects.api} for the reason every dispatch did: it
 * needs {@code domain} — the project, the wrapper, the port — and the entities jar depends on {@code
 * domain} nowhere.
 */
@ApplicationScoped
public class EntityDispatch {

  /** An issue is for a person to read, and no agent ever works on one (qits-1819). */
  private static final String ISSUE_NOT_DISPATCHED = "An issue is never dispatched: ";

  private static final Logger LOG = Logger.getLogger(EntityDispatch.class);

  @Inject EntityDispatchService entities;

  /** The move into IMPLEMENTING a press makes — straight through the service, see the javadoc. */
  @Inject WorkEntityService lifecycle;

  /** The entity's thread is written through the comment service, the one writer of comments. */
  @Inject EntityCommentService comments;

  @Inject EntityWorkspaces workspaces;

  @Inject ProjectChangePublisher publisher;

  /** The project's delivery settings, for the desk's refusals (epic qits-1440). */
  @Inject ProjectService projects;

  /** Optional, like every port here. Absent is a 503 naming what is missing. */
  @Inject Instance<WorkspaceAgentDispatch> dispatch;

  /**
   * The turn a running agent is handed when this press moved its status (qits-1559). Optional, and
   * its absence only costs that hand-off — the thread says the agent must be prompted by hand.
   */
  @Inject Instance<WorkspaceAgentTurns> turns;

  @Inject DeskSlots deskSlots;

  /** What holds an item's implementation back (qits-1903): its unmet needs. */
  @Inject UnmetNeeds unmetNeeds;

  /** The agent variant's guide-hash, stated in every dispatched turn (qits-1734). */
  @Inject DevelopmentGuideService guide;

  /** The refinement rooms, read for the refine press's refusal (qits-3459). */
  @Inject RefinementRepository rooms;

  /**
   * What one press did.
   *
   * @param entity the entity as the press left it, the bit written
   * @param phase the phase its status started
   * @param mode what the press recorded
   * @param repositoryId the wrapper's catalog id the workspace stands on
   * @param branch the branch the workspace stands on
   * @param made what qits-workspaces made or adopted
   */
  public record Outcome(
      WorkEntity entity,
      String phase,
      DispatchMode mode,
      String repositoryId,
      String branch,
      WorkspaceAgentDispatch.Dispatch made) {

    /** The unified door's answer. */
    EntityDispatchDto toDto() {
      return new EntityDispatchDto(
          entity.id,
          entity.archetype.name(),
          phase,
          mode,
          made.agentId(),
          made.workspaceRowId(),
          repositoryId,
          branch,
          made.fresh(),
          made.agentLaunch(),
          entity.assignee);
    }
  }

  /** The entity this id names, of any archetype, or a 404. */
  public WorkEntity get(String id) {
    return entities.get(id);
  }

  /**
   * Start the phase {@code id}'s status implies and record {@code mode} on it. See the class
   * javadoc for every refusal and the order they are decided in.
   *
   * @param changedBy the caller, for the audit row and the ticket comment; may be null
   */
  public Outcome dispatch(String id, DispatchMode mode, String changedBy) {
    return dispatch(entities.fresh(id), mode, changedBy); // 404
  }

  /**
   * The same press by id, made by {@code mover} as a door verified it (qits-1075): a person's FLOW
   * press pre-approves the scheduling — see the class javadoc. {@link #dispatch(String,
   * DispatchMode, String)} is this with a {@link Mover#machine}.
   */
  public Outcome dispatch(String id, DispatchMode mode, Mover mover) {
    return dispatch(entities.fresh(id), mode, mover); // 404
  }

  /**
   * The same press by id, naming the {@code rule} it is made under — read for a {@link
   * Mover#isDesk() desk} mover only, which is refused without one (epic qits-1440).
   */
  public Outcome dispatch(String id, DispatchMode mode, Mover mover, String rule) {
    return dispatch(entities.fresh(id), mode, mover, rule); // 404
  }

  /**
   * <b>Every refusal {@link #dispatch} would make, with no side effect</b> (qits-417): an issue, a
   * feature or a task, a block, a status that starts no phase, no workspaces context, no
   * wrapper. Nothing is written and nothing is called out to; reads only (the project and its
   * wrapper, and an epic's tree for its refs). Each refusal is a {@link DispatchRefused} carrying the
   * status and the sentence the press would have answered.
   *
   * @return the phase a press would start now
   */
  public String precheck(WorkEntity entity) {
    return checked(entity).phase().word();
  }

  /**
   * {@link #precheck(WorkEntity)} for a press by {@code mover} in {@code mode}: a {@link
   * Mover#isDesk() desk}'s own refusals first (epic qits-1440, see the class javadoc), then the
   * ones every press makes — with the phase a scheduling press would start where the press is the
   * scheduling. Still no side effect.
   *
   * @return the phase a press would start now
   */
  public String precheck(WorkEntity entity, DispatchMode mode, Mover mover, String rule) {
    Mover effective = deskChecked(entity, mode, mover, rule);
    return (schedulesAtThePress(entity, mode, effective) ? checkedAsScheduled(entity) : checked(entity))
        .phase()
        .word();
  }

  /**
   * The same press over a row the caller already holds — for the old doors, which resolved it
   * through their own archetype's service (and, for the epic door, moved it) first. Passing the row
   * rather than re-reading it by id matters there: a request that read the row before a write made
   * in another transaction would be handed its stale first read back by its own session.
   */
  public Outcome dispatch(WorkEntity entity, DispatchMode mode, String changedBy) {
    return dispatch(entity, mode, Mover.machine(changedBy));
  }

  /** {@link #dispatch(WorkEntity, DispatchMode, String)} by {@code mover} — see the class javadoc. */
  public Outcome dispatch(WorkEntity entity, DispatchMode mode, Mover mover) {
    return dispatch(entity, mode, mover, null);
  }

  /**
   * {@link #dispatch(WorkEntity, DispatchMode, Mover)} naming the {@code rule} a desk presses under
   * (epic qits-1440); ignored for every other mover.
   */
  public Outcome dispatch(WorkEntity entity, DispatchMode mode, Mover pressedBy, String rule) {
    // The desk's refusals come before every other, and a desk whose project declares start_refined
    // comes back stamped with that declaration for the scheduling move.
    Mover mover = deskChecked(entity, mode, pressedBy, rule);
    String changedBy = mover.name();
    boolean schedules = schedulesAtThePress(entity, mode, mover);
    // Every refusal first, with no side effect (a DispatchRefused); everything after this line is
    // the part that writes and calls out, so anything it throws means "outcome unknown" — except
    // the scheduling's own gate refusal, which moves nothing and writes nothing and is a refusal.
    Checked checked = schedules ? checkedAsScheduled(entity) : checked(entity);
    EntityWorkspaces.Target target = checked.target();
    String branch = target.branch();

    // The status this press read, captured before any write, so "did this press move it" (qits-1559)
    // cannot be answered by a row object a write updated in place.
    String readStatus = entity.status;
    WorkEntity recorded = entity;
    if (schedules) {
      recorded = schedule(entity, mover);
    }
    recorded = entities.setDispatchContinues(recorded.id, mode.continues(), changedBy);
    recorded = recordPreApproval(recorded, mode, mover, schedules);
    recorded = startPhase(recorded, changedBy);
    // One qualified-id read names both the workspace and the entity in the agent's first turn, so
    // the session label and the commit subjects the turn asks for cannot disagree (qits-301).
    WorkspaceAgentDispatch.Subject subject = workspaces.subjectOf(recorded);
    PhasePrompts.Started started =
        PhasePrompts.start(
            recorded,
            checked.phase(),
            subject.qualifiedId(),
            guide.renderHash(DevelopmentGuideDefaults.AGENT));

    WorkspaceAgentDispatch.Dispatch made =
        dispatch
            .get()
            .dispatchAgent(target.repositoryId(), branch, subject, started.instruction());

    // qits-1559: an agent already running dropped the turn above; if this press moved the status,
    // nothing else will tell it (the move bypassed PhaseAdvance), so hand it the turn directly.
    boolean moved = schedules || !java.util.Objects.equals(readStatus, recorded.status);
    WorkspaceAgentTurns.Turn handedOn =
        "SKIPPED_RUNNING".equals(made.agentLaunch()) && moved
            ? handOn(recorded, started, branch)
            : null;

    // qits-887: who is on it now is the agent this press put there, whoever pressed — and the
    // answer carries the row as that write left it.
    recorded = entities.setAssignee(recorded.id, made.assignee(), changedBy);

    comments.addComment(
        recorded.id,
        comment(noun(recorded), branch, made, started.phase(), mode, handedOn)
            + (mover.isDesk() ? deskSuffix(rule) : ""),
        changedBy);
    publisher.fire(recorded.projectId, ProjectChangeHint.Topic.of(recorded.archetype));
    LOG.infof(
        "Dispatched agent %s onto %s %s (%s) for the %s phase (%s) in workspace %s on %s",
        made.agentId(),
        noun(recorded),
        recorded.id,
        recorded.slug,
        started.phase(),
        mode,
        made.workspaceRowId(),
        branch);
    return new Outcome(recorded, started.phase(), mode, target.repositoryId(), branch, made);
  }

  /** What a press would do now — the read behind {@code GET /work/{qualifiedId}/dispatch}. */
  public EntityDispatchStateDto state(String id) {
    WorkEntity entity = entities.get(id);
    String nextPhase = PhasePrompts.nextPhase(entity).orElse(null);
    boolean lifecycle = entity.status != null && nextPhaseAware(entity);
    // "A FLOW press would run something" (qits-1075): at REFINED a person's Dispatch schedules the
    // entity and starts implement, so it is dispatchable there although no phase is next.
    boolean flowRuns = nextPhase != null || (lifecycle && isRefined(entity));
    // blocked is what the entity reads as (qits-895); dispatchable reads the EXPLICIT flag alone,
    // because a derived block — an agent waiting for a person — never refuses a press. A tag
    // reserving the work for a person refuses every press (qits-634), so it is not dispatchable;
    // nor is an item a person claimed by writing its assignee (qits-2259), nor a condition, nor an
    // item whose unmet needs hold its implementation (qits-1903).
    EntityBlockState block = EntityBlockState.of(entity);
    return new EntityDispatchStateDto(
        entity.id,
        entity.archetype.name(),
        entity.status,
        nextPhase,
        block.blocked(),
        flowRuns
            && !entity.blocked
            && !isReservedForHuman(entity)
            && !isClaimed(entity)
            && !isCondition(entity)
            && unmetNeeds.holding(entity).isEmpty()
            && roomRefining(entity).isEmpty(),
        lifecycle ? DispatchMode.of(entity.dispatchContinues) : null,
        entity.preApprovedBy,
        block.source(),
        block.reason(),
        block.blockedBy(),
        block.waitingOn());
  }

  // ---- the pieces --------------------------------------------------------------------------

  /**
   * The move a press makes into the "-ING" status of the phase it starts (qits-749): READY_FOR_DEV
   * → IMPLEMENTING for implement, IMPLEMENTED → VERIFYING for verify ({@link
   * EntityStateMachine#startedStatusOf}), judged by the write itself so a row that moved meanwhile
   * is left where it is. Refine starts nothing to move into, and an "-ING" status is already there.
   * Answers the row as it now stands.
   */
  private WorkEntity startPhase(WorkEntity entity, String changedBy) {
    EntityStatus from = EntityStatus.valueOf(entity.status);
    return EntityStateMachine.startedStatusOf(from)
        .flatMap(to -> lifecycle.transitionFrom(entity.archetype, entity.id, from, to, changedBy))
        .map(WorkEntityService.Transition::entity)
        .orElse(entity);
  }

  /**
   * Whether this press is the scheduling itself (qits-1075): a person's FLOW press on an epic or a
   * ticket standing at REFINED. A block is not consulted here — {@link #checkedAsScheduled} refuses
   * it with its own sentence — and neither is anything that refuses the press anyway.
   */
  private static boolean schedulesAtThePress(WorkEntity entity, DispatchMode mode, Mover mover) {
    return mode == DispatchMode.FLOW
        && (mover.isPerson() || (mover.isDesk() && mover.declaredApproval() != null))
        && nextPhaseAware(entity)
        && isRefined(entity);
  }

  private static boolean isRefined(WorkEntity entity) {
    return EntityStatus.REFINED.name().equals(entity.status);
  }

  /**
   * {@link #checked} for a press that will schedule the entity first: the same refusals in the same
   * order, but the phase is the one READY_FOR_DEV starts — implement — because that is where the
   * scheduling leaves it. A block is refused with the block's own sentence, as anywhere else.
   */
  private Checked checkedAsScheduled(WorkEntity entity) {
    refuseIssue(entity);
    if (entity.blocked) {
      throw blockedRefusal(entity);
    }
    refuseReserved(entity);
    refuseClaimed(entity);
    refuseCondition(entity);
    refuseUnmetNeeds(entity);
    return located(entity, Phase.IMPLEMENT);
  }

  /**
   * REFINED → READY_FOR_DEV as the person pressing (qits-1075), through {@link
   * WorkEntityService#transitionFrom} — not a route, so {@link PhaseAdvance} does not see it and
   * pushes nothing; every gate runs. A gate's refusal is this press's 409 in the gate's words, and
   * nothing has moved or been written. A row that is no longer REFINED (somebody moved it a moment
   * ago) is a 409 too: the press was decided on a status the row no longer holds.
   */
  private WorkEntity schedule(WorkEntity entity, Mover mover) {
    try {
      return lifecycle
          .transitionFrom(
              entity.archetype, entity.id, EntityStatus.REFINED, EntityStatus.READY_FOR_DEV, mover)
          .map(WorkEntityService.Transition::entity)
          .orElseThrow(
              () ->
                  new DispatchRefused(
                      409,
                      capitalised(noun(entity))
                          + " "
                          + entity.id
                          + " is no longer REFINED, so this press did not schedule it; press"
                          + " again to dispatch it from where it stands now."));
    } catch (ConflictException refused) {
      throw new DispatchRefused(409, refused.getMessage());
    }
  }

  /**
   * The pre-approval this press leaves on the row (qits-1075): a person's FLOW press at REPORTED
   * grants one in their name; a scheduling press has just spent one, so a pending one goes; a PHASE
   * press clears a pending one; a machine's press, and a person's FLOW press anywhere else, leave
   * the row as it is. The delivery desk is {@link #recordDeskPreApproval}'s. Written only when it
   * changes, so a press that changes nothing audits nothing here.
   */
  private WorkEntity recordPreApproval(
      WorkEntity entity, DispatchMode mode, Mover mover, boolean scheduled) {
    if (mover.isDesk()) {
      return recordDeskPreApproval(entity, mode, mover, scheduled);
    }
    if (!mover.isPerson()) {
      // A machine never grants a pre-approval and never takes a person's away either.
      return entity;
    }
    String now = entity.preApprovedBy;
    String wanted = now;
    if (mode == DispatchMode.PHASE || scheduled) {
      wanted = null;
    } else if (EntityStatus.REPORTED.name().equals(entity.status)) {
      wanted = mover.name();
    }
    if (java.util.Objects.equals(now, wanted)) {
      return entity;
    }
    return entities.setPreApprovedBy(entity.id, wanted, mover.name());
  }

  /**
   * The delivery desk's half of {@link #recordPreApproval}. A scheduling press (start-refined at
   * REFINED, epic qits-1440) records the declaration it was made under, as it always has. A FLOW
   * press at REPORTED under a start-refined declaration — which {@link #deskChecked} stamped onto
   * the mover from the one read of the project's settings — grants {@link #DESK_PRE_APPROVAL}
   * (qits-1714), and a PHASE press clears a pending one. Neither ever writes over or clears a
   * person's pre-approval; everything else leaves the row as it is.
   */
  private WorkEntity recordDeskPreApproval(
      WorkEntity entity, DispatchMode mode, Mover mover, boolean scheduled) {
    String now = entity.preApprovedBy;
    if (scheduled) {
      // Start-refined (epic qits-1440): the declaration the scheduling was made under, on the row.
      return java.util.Objects.equals(now, DESK_PRE_APPROVAL)
          ? entity
          : entities.setPreApprovedBy(entity.id, DESK_PRE_APPROVAL, mover.name());
    }
    if (now != null && !DESK_PRE_APPROVAL.equals(now)) {
      // A person's pre-approval is a person's word: the desk neither overwrites nor clears it.
      return entity;
    }
    String wanted = now;
    if (mode == DispatchMode.PHASE) {
      wanted = null;
    } else if (mover.declaredApproval() != null
        && EntityStatus.REPORTED.name().equals(entity.status)) {
      wanted = DESK_PRE_APPROVAL;
    }
    if (java.util.Objects.equals(now, wanted)) {
      return entity;
    }
    return entities.setPreApprovedBy(entity.id, wanted, mover.name());
  }

  /** What {@link #checked} decided: the phase, and where it runs. */
  private record Checked(Phase phase, EntityWorkspaces.Target target) {}

  /**
   * The refusals, in the order the class javadoc gives them, each a {@link DispatchRefused}. The
   * wrapper's 409 comes out of {@link EntityWorkspaces#require} as a plain {@link DomainException}
   * and is re-thrown as a refusal with its words unchanged; anything else it throws (a database that
   * is gone) is not a refusal and passes through as it is.
   */
  private Checked checked(WorkEntity entity) {
    refuseIssue(entity);
    return located(entity, phaseOrRefuse(entity));
  }

  /** The port and the address — step 4 of the class javadoc — for a phase already decided. */
  private Checked located(WorkEntity entity, Phase phase) {
    if (dispatch.isUnsatisfied()) {
      throw new DispatchRefused(
          503,
          "No workspaces context is configured, so no agent can be dispatched onto "
              + noun(entity)
              + " "
              + entity.id
              + ".");
    }
    EntityWorkspaces.Target target;
    try {
      target = workspaces.require(entity);
    } catch (DispatchRefused refused) {
      throw refused;
    } catch (DomainException refused) {
      throw new DispatchRefused(refused.statusCode(), refused.getMessage());
    }
    return new Checked(phase, target);
  }

  /**
   * <b>An issue is never dispatched onto a workspace</b> (qits-1819): it has no branch, no workspace
   * and no phase prompts — nobody works on one. This refusal is what keeps an in-process caller from
   * ever cutting a workspace for one.
   */
  private static void refuseIssue(WorkEntity entity) {
    if (entity.archetype == Archetype.ISSUE) {
      throw new DispatchRefused(409, ISSUE_NOT_DISPATCHED + entity.id);
    }
  }

  /**
   * Whether a press runs phases on this kind — the state machine's declaration, which the served
   * registry's {@code phases} reads too.
   */
  private static boolean nextPhaseAware(WorkEntity entity) {
    return EntityStateMachine.runsPhases(entity.archetype);
  }

  /**
   * The phase this entity's status starts, or the 409 that says there is none — or that it is
   * blocked. The ticket door's two sentences, kept word for word for a ticket — a person reads them
   * — and said of an epic in the same words with its own noun.
   */
  private Phase phaseOrRefuse(WorkEntity entity) {
    if (!nextPhaseAware(entity)) {
      throw new DispatchRefused(
          409,
          "A "
              + entity.archetype
              + " runs no phase of its own, so there is no phase to dispatch an agent onto —"
              + " dispatch its epic instead.");
    }
    if (EntityStatus.REFINED.name().equals(entity.status)) {
      // qits-887: REFINED starts no phase, and not because the work is over — it waits for a
      // person's scheduling. Its own sentence, before the block's, so the reader is sent to the one
      // move that would let a press through.
      throw new DispatchRefused(
          409,
          capitalised(noun(entity))
              + " "
              + entity.id
              + " is REFINED. "
              + REFINED_WAITS);
    }
    if (entity.blocked) {
      throw blockedRefusal(entity);
    }
    refuseReserved(entity);
    refuseClaimed(entity);
    refuseCondition(entity);
    refuseUnmetNeeds(entity);
    refuseRoomRefining(entity);
    return PhasePrompts.phaseOf(entity)
        .orElseThrow(
            () ->
                new DispatchRefused(
                    409,
                    capitalised(noun(entity))
                        + " "
                        + entity.id
                        + " is "
                        + entity.status
                        + ", so there is no phase left to start — what remains is a person's to"
                        + " decide, and an agent is not dispatched onto work that is over or that"
                        + " was decided against."));
  }

  /** The refusal a blocked entity's press answers, whatever its status. */
  private static DispatchRefused blockedRefusal(WorkEntity entity) {
    return new DispatchRefused(
        409,
        capitalised(noun(entity))
            + " "
            + entity.id
            + " is blocked, so its "
            + entity.status
            + " phase is not started — something is in the way and the "
            + noun(entity)
            + "'s thread says what. Clear the block once that is resolved, then dispatch.");
  }

  /**
   * The refusal a press on an entity tagged {@link WorkTag#RESERVED_FOR_HUMAN} answers (qits-634),
   * whatever its status and whoever pressed: the work is a person's, so no agent is put on it.
   */
  private static void refuseReserved(WorkEntity entity) {
    if (!isReservedForHuman(entity)) {
      return;
    }
    throw new DispatchRefused(
        409,
        capitalised(noun(entity))
            + " "
            + entity.id
            + " is tagged "
            + WorkTag.RESERVED_FOR_HUMAN.display()
            + ", so no agent is dispatched onto it — a person does this work and moves its status"
            + " by hand. Clear the tag if an agent should take it after all, then dispatch.");
  }

  /** Whether {@code entity} carries {@link WorkTag#RESERVED_FOR_HUMAN} (qits-634). */
  static boolean isReservedForHuman(WorkEntity entity) {
    return entity.tags != null && entity.tags.contains(WorkTag.RESERVED_FOR_HUMAN);
  }

  /**
   * The refusal a press on an entity a person claimed answers (qits-2259), whatever its status and
   * whoever pressed: its assignee was written by a person, not by a dispatch, so no agent is put on
   * it and the dispatch's own write never overwrites the claim.
   */
  private static void refuseClaimed(WorkEntity entity) {
    if (!isClaimed(entity)) {
      return;
    }
    throw new DispatchRefused(
        409,
        capitalised(noun(entity))
            + " "
            + entity.id
            + " is assigned to `"
            + entity.assignee
            + "`, so no agent is dispatched onto it. Clear its assignee to hand it to an agent,"
            + " then dispatch.");
  }

  /**
   * Whether a person claimed {@code entity} by writing its assignee (qits-2259) — the row's own
   * record of who wrote it, never a reading of the text: legacy agent identities have no one shape.
   */
  static boolean isClaimed(WorkEntity entity) {
    return entity.assigneeClaimed && entity.assignee != null && !entity.assignee.isBlank();
  }

  /**
   * The refusal a press on an entity tagged {@link WorkTag#CONDITION} answers (qits-1903), whatever
   * its status and whoever pressed: a condition is what other work waits for, not work of its own,
   * so no agent is put on it.
   */
  private void refuseCondition(WorkEntity entity) {
    if (!isCondition(entity)) {
      return;
    }
    throw new DispatchRefused(
        409,
        capitalised(noun(entity))
            + " "
            + nameOf(entity)
            + " is tagged "
            + WorkTag.CONDITION.display()
            + ": other work waits for it, and it is not work of its own. A person or an agent"
            + " moves its status; no agent is dispatched onto it.");
  }

  /** Whether {@code entity} carries {@link WorkTag#CONDITION} (qits-1903). */
  static boolean isCondition(WorkEntity entity) {
    return entity.tags != null && entity.tags.contains(WorkTag.CONDITION);
  }

  /**
   * The refusal a press answers on an entity at REFINED or READY_FOR_DEV whose needs are not all met
   * (qits-1903), naming each with the status it must reach and the one it holds: its implementation
   * waits for them. Refine and verify are never held ({@link UnmetNeeds#gates}).
   */
  private void refuseUnmetNeeds(WorkEntity entity) {
    List<eu.wohlben.qits.entities.control.NeedRef> unmet = unmetNeeds.holding(entity);
    if (unmet.isEmpty()) {
      return;
    }
    throw new DispatchRefused(
        409,
        capitalised(noun(entity))
            + " "
            + nameOf(entity)
            + " needs "
            + UnmetNeeds.describe(unmet)
            + ", so its implementation does not start yet. Dispatch it once those are met, or"
            + " change its needs.");
  }

  /**
   * The refusal a refine press answers on an entity whose refinement room is open (qits-3459),
   * whoever pressed: a person is refining it there, and an agent refining it beside them would
   * overwrite their draft — the reverse of the room's own refusal of an item an agent works.
   */
  private void refuseRoomRefining(WorkEntity entity) {
    Long room = roomRefining(entity).orElse(null);
    if (room == null) {
      return;
    }
    throw new DispatchRefused(
        409,
        capitalised(noun(entity))
            + " "
            + nameOf(entity)
            + " has a refinement room open (refinement "
            + room
            + "), so no agent is dispatched to refine it beside the room — two authors on one"
            + " draft would overwrite each other. Finish refining in the room, or discard it, then"
            + " dispatch.");
  }

  /**
   * The id of {@code entity}'s refinement room when a press would start the refine phase on it —
   * an epic or a ticket at REPORTED — and it has one; empty otherwise, without a read.
   */
  private java.util.Optional<Long> roomRefining(WorkEntity entity) {
    if (!nextPhaseAware(entity) || !EntityStatus.REPORTED.name().equals(entity.status)) {
      return java.util.Optional.empty();
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> rooms.findByEntity(entity.id).map(room -> room.id));
  }

  /**
   * Why a REFINED entity is not dispatched (qits-887) — by a machine, or by a PHASE press; a
   * person's FLOW press schedules it instead (qits-1075).
   */
  static final String REFINED_WAITS =
      "REFINED waits for a person to schedule it (READY_FOR_DEV) before it can be dispatched.";

  // ---- the delivery desk (epic qits-1440) ----------------------------------------------------

  /**
   * What a desk's start-refined scheduling records as {@code preApprovedBy} — and, since qits-1714,
   * what its FLOW press at REPORTED leaves there for {@link PhaseAdvance} to spend at REFINED.
   */
  public static final String DESK_PRE_APPROVAL =
      "delivery desk (start-refined, .config/qits/project.yml)";

  /** The 403 a desk reaching for another project's item answers. */
  static final String DESK_OTHER_PROJECT =
      "The delivery desk may dispatch only the items of its own project.";

  /** The 400 a desk naming no rule answers. */
  static final String DESK_NO_RULE = "The delivery desk names the rule it dispatches under.";

  /** The 409 a desk answers while its project's loop is off. */
  static final String DESK_LOOP_OFF =
      "The delivery loop is off for this project (front_desk.delivery.enabled in"
          + " .config/qits/project.yml).";

  /** What a REFINED refusal adds for a desk whose project does not declare start_refined. */
  static final String DESK_START_REFINED_OFF = "start_refined is off.";

  /**
   * The desk's refusals, in the class javadoc's order and with no side effect; answers the mover
   * the press goes on as — the desk stamped with its project's start-refined declaration where the
   * press is a FLOW press at REFINED (the scheduling) or at REPORTED (the pre-approval, qits-1714)
   * and the project declares it. Any other mover passes through untouched.
   */
  private Mover deskChecked(WorkEntity entity, DispatchMode mode, Mover mover, String rule) {
    if (!mover.isDesk()) {
      return mover;
    }
    if (mover.deskProject() == null || !mover.deskProject().equals(entity.projectId)) {
      throw new DispatchRefused(403, DESK_OTHER_PROJECT);
    }
    if (rule == null || rule.isBlank()) {
      throw new DispatchRefused(400, DESK_NO_RULE);
    }
    DeliverySettings delivery = deliveryOf(entity.projectId);
    if (!delivery.enabled()) {
      throw new DispatchRefused(409, DESK_LOOP_OFF);
    }
    if (entity.archetype == Archetype.ISSUE) {
      throw new DispatchRefused(409, ISSUE_NOT_DISPATCHED + entity.id);
    }
    // Before the slot count (qits-1903): a condition, or an item its needs hold, would not run
    // whatever the slots, and the sentence that names why is the one the desk acts on.
    refuseCondition(entity);
    refuseUnmetNeeds(entity);
    refuseNoSlot(entity);
    if (nextPhaseAware(entity) && isRefined(entity)) {
      if (!delivery.startRefined()) {
        throw new DispatchRefused(
            409,
            capitalised(noun(entity))
                + " "
                + entity.id
                + " is REFINED. "
                + REFINED_WAITS
                + " "
                + DESK_START_REFINED_OFF);
      }
      if (mode == DispatchMode.FLOW) {
        return mover.withDeclaredApproval(DESK_PRE_APPROVAL);
      }
    }
    if (mode == DispatchMode.FLOW
        && delivery.startRefined()
        && EntityStatus.REPORTED.name().equals(entity.status)) {
      // qits-1714: the stamp schedules nothing here (schedulesAtThePress wants REFINED); it is what
      // recordDeskPreApproval reads to leave the pre-approval PhaseAdvance spends at REFINED.
      return mover.withDeclaredApproval(DESK_PRE_APPROVAL);
    }
    return mover;
  }

  /** The project's stored delivery settings, read in a transaction of its own. */
  private DeliverySettings deliveryOf(String projectId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> DeliverySettings.of(projects.get(projectId)));
  }

  /**
   * The desk's slot refusals (qits-2573), in this order, from one {@link DeskSlots} reading of the
   * project besides {@code entity}: a workspace of the project waits (K > 0), then no target can
   * grant a workspace lease (F = 0). A capacity that cannot be read refuses nothing and warns: a
   * dispatch that then lands QUEUED makes K = 1 and stops the next one.
   */
  private void refuseNoSlot(WorkEntity entity) {
    DeskSlots.Reading slots = deskSlots.read(entity.projectId, entity.id);
    if (!slots.waiting().isEmpty()) {
      int waiting = slots.waiting().size();
      throw new DispatchRefused(
          409,
          waiting
              + " of this project's items "
              + (waiting == 1 ? "waits" : "wait")
              + " for a workspace: "
              + slots.waiting().stream().map(this::nameOf).collect(Collectors.joining(", "))
              + ". Dispatch again once "
              + (waiting == 1 ? "its lease is" : "their leases are")
              + " granted.");
    }
    if (!slots.known()) {
      LOG.warnf(
          "The desk's dispatch of %s is not checked against the targets' workspace capacity:"
              + " it could not be read",
          nameOf(entity));
      return;
    }
    if (slots.free() == 0) {
      String why = slots.refusals();
      throw new DispatchRefused(
          409,
          "No target can grant a workspace lease now ("
              + slots.runningText()
              + ")"
              + (why.isEmpty() ? "." : ": " + why + "."));
    }
  }

  /** An item as a refusal names it: its qualified id, else its id. */
  private String nameOf(WorkEntity entity) {
    String qualifiedId = workspaces.qualifiedIdOf(entity);
    return qualifiedId == null ? entity.id : qualifiedId;
  }

  /**
   * Hands the running agent the turn its dispatch dropped (qits-1559), by the entity's row id. Never
   * throws: an absent port or a throwing one is a {@link WorkspaceAgentTurns.Outcome#COULD_NOT}
   * with a reason for the thread, exactly as {@link PhaseAdvance} treats its own delivery.
   */
  private WorkspaceAgentTurns.Turn handOn(
      WorkEntity entity, PhasePrompts.Started started, String branch) {
    if (turns.isUnsatisfied()) {
      LOG.warnf(
          "Could not hand the %s phase of %s %s to its running agent on %s: no delivery port",
          started.phase(), noun(entity), entity.id, branch);
      return new WorkspaceAgentTurns.Turn(
          WorkspaceAgentTurns.Outcome.COULD_NOT, "no delivery port");
    }
    WorkspaceAgentTurns.Turn turn;
    try {
      turn = turns.get().deliver(entity.id, started.instruction());
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not hand the %s phase of %s %s to its running agent on %s: the delivery port threw",
          started.phase(),
          noun(entity),
          entity.id,
          branch);
      return new WorkspaceAgentTurns.Turn(
          WorkspaceAgentTurns.Outcome.COULD_NOT, "the delivery failed unexpectedly");
    }
    if (turn.spoken()) {
      LOG.infof(
          "Handed the %s phase of %s %s to its running agent on %s (%s)",
          started.phase(), noun(entity), entity.id, branch, turn.outcome());
    } else {
      LOG.warnf(
          "Could not hand the %s phase of %s %s to its running agent on %s: %s %s",
          started.phase(), noun(entity), entity.id, branch, turn.outcome(), turn.detail());
    }
    return turn;
  }

  /** What a desk's dispatch comment ends with. */
  private static String deskSuffix(String rule) {
    return " Dispatched by the delivery desk under rule `" + rule + "`.";
  }

  /**
   * What the entity's thread is told. It names the phase and the assignee the press wrote
   * (qits-887), and for a one-phase run says that it stops there, so a reader can tell a flow from a
   * single step. A re-dispatch that found an agent already
   * working says so and names no phase: that agent was started for whatever the status said then.
   * Unless the press moved the status (qits-1559): then {@code handedOn} is the turn handed to that
   * agent, and the comment says the phase was handed over, or that it could not be and why — the
   * status stands either way, so a reader knows to prompt the agent by hand.
   */
  private static String comment(
      String noun,
      String branch,
      WorkspaceAgentDispatch.Dispatch made,
      String phase,
      DispatchMode mode,
      WorkspaceAgentTurns.Turn handedOn) {
    String phaseSuffix =
        mode == DispatchMode.PHASE
            ? " This run stops after that phase: the next one starts when somebody presses again."
            : "";
    if (handedOn != null && handedOn.spoken()) {
      return "An agent was already working on this "
          + noun
          + " on `"
          + branch
          + "`; handed it the "
          + phase
          + " phase. Assignee: `"
          + made.assignee()
          + "`."
          + phaseSuffix;
    }
    if (handedOn != null) {
      String reason = handedOn.detail().isBlank() ? handedOn.outcome().name() : handedOn.detail();
      return "Started the "
          + phase
          + " phase, but its turn could not be handed to the agent already running on `"
          + branch
          + "`: "
          + reason
          + ". The status stands; prompt the agent by hand. Assignee: `"
          + made.assignee()
          + "`."
          + phaseSuffix;
    }
    if ("SKIPPED_RUNNING".equals(made.agentLaunch())) {
      return "An agent is already working on this "
          + noun
          + " on `"
          + branch
          + "`; left it to carry on. Assignee: `"
          + made.assignee()
          + "`."
          + (mode == DispatchMode.PHASE
              ? " It stops after its current phase: the next one starts when somebody presses"
                  + " again."
              : "");
    }
    return "Dispatched a coding agent onto `"
        + branch
        + "` for the "
        + phase
        + " phase. Assignee: `"
        + made.assignee()
        + "`."
        + phaseSuffix;
  }

  private static String noun(WorkEntity entity) {
    return entity.archetype.name().toLowerCase(java.util.Locale.ROOT);
  }

  private static String capitalised(String word) {
    return Character.toUpperCase(word.charAt(0)) + word.substring(1);
  }
}
