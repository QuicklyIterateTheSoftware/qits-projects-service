package eu.wohlben.qits.projects.contracts;

import eu.wohlben.qits.entities.control.DropOutcome;
import eu.wohlben.qits.entities.control.Mover;
import eu.wohlben.qits.entities.api.TestCriteria;
import eu.wohlben.qits.entities.control.EntityStateMachine;
import eu.wohlben.qits.entities.control.EntityWrite;
import eu.wohlben.qits.entities.entity.WorkTag;
import eu.wohlben.qits.entities.control.WorkEntityService;
import eu.wohlben.qits.entities.entity.WorkOutcome;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.entities.entity.EntityStatus;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.entity.BackupOutcome;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import eu.wohlben.qits.projects.entity.ProjectDnsRecord;
import eu.wohlben.qits.projects.entity.ProjectDnsRecordType;
import eu.wohlben.qits.projects.entity.CommitBuildStatus;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestParticipant;
import eu.wohlben.qits.projects.entity.ReleaseRequest.State;
import eu.wohlben.qits.projects.entity.Repository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * <b>The provider states qits-projects answers for</b>: a state name → a setup that seeds through
 * the service layer, with fresh ids, and returns the state's parameters.
 *
 * <p>Two callers. {@link GoldenMasterRecordingTest} runs a state before recording each operation
 * that names it, and a pact verification test's {@code @State} methods delegate here and return
 * {@link Setup#params()}. It is a bean so either can simply {@code @Inject} it.
 *
 * <p><b>Every state is parallel-safe and assumes nothing about the database.</b> Ids are minted
 * fresh by the services themselves; the one value that must be unique service-wide and is not an
 * id — the project slug — carries a random token, which the setup reports in {@link
 * Setup#uniqueTokens()} so a recorder can freeze it ({@code frozen.strings} in the index). Nothing
 * here relies on {@code PlatformStateReset} having truncated anything: the recorder filters every
 * list down to the state's own entities.
 */
@ApplicationScoped
public class ProviderStates {

  @Inject eu.wohlben.qits.projects.control.ReleaseRequestNumbers releaseRequestNumbers;

  /** The development guide's parts, which {@link #THE_DEVELOPMENT_GUIDE_SHIPS} resets. */
  @Inject eu.wohlben.qits.projects.control.AgentSurfaceConfigurationService surfaceConfigurations;

  public static final String A_PROJECT_EXISTS = "a project exists";
  public static final String TWO_PROJECTS_EXIST = "two projects exist";
  public static final String NO_PROJECTS_EXIST = "no projects exist";
  /** The development guide's parts as they ship (qits-1679). */
  public static final String THE_DEVELOPMENT_GUIDE_SHIPS = "the development guide ships";
  public static final String A_PROJECT_WITH_ONE_REPOSITORY = "a project with one repository";
  public static final String A_PROJECT_WITH_3_REPOSITORIES = "a project with 3 repositories";
  public static final String A_REPOSITORY_EXISTS = "a repository exists";
  public static final String A_PROJECT_WITH_REFINED_WORK = "a project with refined work";
  public static final String A_PROJECT_WITH_WORK_TO_BRIEF = "a project with work to brief";
  public static final String A_PROJECT_WITH_NO_WORK = "a project with no work";
  /**
   * A project's ideas (qits-1387): one QUEUED by the epic it inspired, one it enables, and one
   * archived. Params {@code projectId}, {@code ideaId}, {@code enabledIdeaId}, {@code
   * archivedIdeaId}.
   */
  public static final String A_PROJECT_WITH_IDEAS = "a project with ideas";
  /**
   * Three PLANNED ideas in one project, written in order, the first carrying priority 2 and the
   * other two unranked (qits-1791): what the Ideas page's drag and drop reorders. {@code ideaId} is
   * the last of them, the one a drop moves; {@code anchor} the first, ranked one, the idea it is
   * dropped against. Params {@code projectId}, {@code ideaId}, {@code anchor}.
   */
  public static final String THREE_IDEAS = "a project with three ideas, one with a priority";
  public static final String A_PROJECT_WITH_PENDING_RELEASE_REQUESTS =
      "a project with pending release requests";
  public static final String A_PROJECT_WITH_NO_RELEASE_REQUESTS =
      "a project with no release requests";
  // The landing app's release-request pages (epic qits-112): one state per variant of the detail
  // page and its panels, and one project-wide list. Every detail state seeds the same project and
  // the same two real repositories (see #releaseFixture), so its fold, commits and changes are the
  // same shas on every run, and differs only in the request it focuses on.
  public static final String A_RELEASE_REQUEST_AWAITING_APPROVAL =
      "a release request awaiting approval";
  public static final String A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS =
      "a release request awaiting approval while its build runs";
  public static final String AN_APPROVED_RELEASE_REQUEST = "an approved release request";
  public static final String A_DECLINED_RELEASE_REQUEST = "a declined release request";
  public static final String A_RELEASED_RELEASE_REQUEST = "a released release request";

  /**
   * {@link #A_RELEASED_RELEASE_REQUEST} whose release also published the service's image
   * (qits-2146): a consumer shows an image's link only from a recording that holds one.
   */
  public static final String A_RELEASED_RELEASE_REQUEST_THAT_PUBLISHED_AN_IMAGE =
      "a released release request that published an image";
  public static final String A_RELEASE_REQUEST_WHOSE_PUBLISH_FAILED =
      "a release request whose publish failed";
  public static final String A_RELEASE_REQUEST_REJECTED_BY_ITS_BUILD =
      "a release request rejected by its build";
  public static final String A_RELEASE_REQUEST_HELD_BY_A_FAILED_AUTOMATION =
      "a release request held by a failed automation";
  public static final String A_RELEASE_REQUEST_WITH_AN_AUTOMATION_THAT_DOES_NOT_APPLY =
      "a release request with an automation that does not apply";
  public static final String A_RELEASE_REQUEST_WITH_AN_AUTOMATION_CHECKED_BY_QA =
      "a release request with an automation checked by QA";
  /**
   * The request awaiting approval, with its deploy held for a person (qits-2268): {@code
   * deployHold} true, switched by the person at a fixed minute with a reason (qits-2806). What the
   * deploy-hold door's release of the hold is recorded on, for the qits CLI's {@code
   * release-request hold-deploy} and the projects frontend.
   */
  public static final String A_RELEASE_REQUEST_WHOSE_DEPLOY_IS_HELD =
      "a release request whose deploy is held";
  /**
   * qits-2803: a RELEASED request of contract-service whose deploy a person held, with a reason
   * (qits-2806), carrying one ticket's branch — what qits-deployments reads when the held deploy
   * reaches it, to name the holder, quote the reason and relate the issue it files to the ticket. Params {@code projectId}, {@code
   * repositoryId}, {@code requestId}, {@code requestQualifiedId} and {@code qualifiedId} (the
   * ticket).
   */
  public static final String A_RELEASED_REQUEST_WHOSE_DEPLOY_IS_HELD_FOR_A_TICKET =
      "a released request whose deploy is held for a ticket";
  /**
   * Gate 3 (epic qits-897): contract-suite-app's request is held before QA while contract-service's
   * request, upstream of it, has a QA run going — what a person's upstream override lifts (qits-914).
   */
  public static final String A_RELEASE_REQUEST_HELD_BY_AN_UPSTREAM_RELEASE =
      "a release request held by an upstream release";
  /**
   * qits-2995 (epic qits-2913): contract-service's request whose fold carries one dependency bump
   * commit beside an ordinary one, and qits-maintenance's record of what the bump moved — the
   * project's own contract-javalib in two releases, one naming a ticket of the project and one a
   * ticket nobody here knows, and an outside package with no upstream. Params {@code projectId},
   * {@code repositoryId}, {@code requestId}, {@code mergedSha}, {@code bumpSha} and {@code
   * qualifiedId} (the known ticket).
   */
  public static final String A_RELEASE_REQUEST_WHOSE_FOLD_CARRIES_A_DEPENDENCY_BUMP =
      "a release request whose fold carries a dependency bump";
  public static final String A_WITHDRAWN_RELEASE_REQUEST = "a withdrawn release request";
  public static final String A_CONFLICTED_RELEASE_REQUEST = "a conflicted release request";
  public static final String A_REFOLDED_RELEASE_REQUEST = "a refolded release request";
  public static final String A_PROJECT_WITH_RELEASE_REQUESTS_IN_EVERY_STATE =
      "a project with release requests in every state";

  /** Every release-request detail state, in the order the recorder walks them. */
  public static final List<String> RELEASE_REQUEST_DETAILS =
      List.of(
          A_RELEASE_REQUEST_AWAITING_APPROVAL,
          A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS,
          AN_APPROVED_RELEASE_REQUEST,
          A_DECLINED_RELEASE_REQUEST,
          A_RELEASED_RELEASE_REQUEST,
          A_RELEASED_RELEASE_REQUEST_THAT_PUBLISHED_AN_IMAGE,
          A_RELEASE_REQUEST_WHOSE_PUBLISH_FAILED,
          A_RELEASE_REQUEST_REJECTED_BY_ITS_BUILD,
          A_RELEASE_REQUEST_HELD_BY_A_FAILED_AUTOMATION,
          A_WITHDRAWN_RELEASE_REQUEST,
          A_CONFLICTED_RELEASE_REQUEST,
          A_REFOLDED_RELEASE_REQUEST);

  /** The detail states focused on contract-suite-app, whose fold moves a submodule pin. */
  public static final Set<String> RELEASE_REQUEST_ESTATE_DETAILS =
      Set.of(
          A_RELEASE_REQUEST_AWAITING_APPROVAL,
          A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS,
          AN_APPROVED_RELEASE_REQUEST,
          A_DECLINED_RELEASE_REQUEST,
          A_RELEASE_REQUEST_HELD_BY_A_FAILED_AUTOMATION);

  public static final String A_PROJECT_WITH_REPOSITORIES_IN_COMPONENTS =
      "a project with repositories in components";
  public static final String AN_EPIC_WITH_FEATURES_AND_TASKS = "an epic with features and tasks";
  public static final String AN_EPIC_WITH_TASKS_IN_EVERY_STATUS =
      "an epic with tasks in every status";
  public static final String AN_EPIC_WITH_A_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED =
      "an epic with a feature whose tasks are all verified";
  public static final String AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED =
      "an epic with a verified feature whose tasks are all verified";
  public static final String AN_IMPLEMENTING_EPIC_WITH_FEATURES_IN_MIXED_STATUSES =
      "an implementing epic with features in mixed statuses";
  public static final String A_VERIFIED_EPIC = "a verified epic";
  public static final String A_VERIFIED_TICKET = "a verified ticket";
  public static final String A_PROJECT_WITH_WORK_IN_EVERY_STATUS =
      "a project with work in every status";
  public static final String A_TICKET_OF_EVERY_TYPE = "a ticket of every type";
  public static final String A_VERIFIED_EPIC_WITH_EVERY_TASK_IMPLEMENTED =
      "a verified epic with every task implemented";
  public static final String A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED =
      "a done epic with every task implemented";
  public static final String THE_ARCHETYPE_REGISTRY = "the archetype registry";
  public static final String A_TICKET_WITH_A_COMMENT = "a ticket with a comment";

  /**
   * A REPORTED ticket whose agent session has stood waiting for a person past the debounce, and that
   * nobody blocked (qits-895): the derived block, {@code blockSource: AGENT_WAITING}.
   */
  public static final String A_TICKET_ITS_AGENT_IS_WAITING_ON = "a ticket its agent is waiting on";

  /**
   * A REPORTED ticket whose agent session waits on a declared wait (qits-1153): no derived block,
   * {@code waitingOn} set to the wait's label.
   */
  public static final String A_TICKET_ITS_AGENT_WAITS_ON_A_DECLARED_WAIT =
      "a ticket its agent waits on a declared wait";
  public static final String AN_EPIC_WITH_A_SKETCH_TO_INLINE = "an epic with a sketch to inline";
  public static final String A_TICKET_WITH_A_DESIGN = "a ticket with a design";
  public static final String A_REPORTED_TICKET = "a reported ticket";



  /**
   * A READY_FOR_DEV ticket that needs another ticket at VERIFIED, the other only REFINED — so one
   * unmet need — plus an epic whose task in its second feature needs the task of its first feature
   * at IMPLEMENTED, which it is: a met need across features (qits-1903). Params: {@code projectId},
   * {@code qualifiedId} and {@code ticketId} (the waiting ticket), {@code neededQualifiedId} (the
   * ticket it needs), {@code featureQualifiedId} (the second feature, whose children are the
   * waiting task) and {@code taskQualifiedId} (the waiting task).
   */
  public static final String A_TICKET_THAT_NEEDS_ANOTHER = "a ticket that needs another";


  /**
   * A project whose board has agents on it (qits-1815): a REPORTED ticket with two agents — one
   * ACTIVE, one OBSOLETE — a REPORTED epic with one ACTIVE agent, and a REPORTED ticket nobody
   * works on, so {@code GET /projects/{projectId}/work/workspaces} answers two entries — the
   * ticket's, then the epic's, in tree order — and leaves one row out. Params: {@code projectId},
   * {@code ticketId}, {@code epicId}, {@code idleTicketId} (the work entities' UUIDs, each entry's
   * {@code workId}) and {@code ticketQualifiedId}, {@code epicQualifiedId}. The agents are the dispatch port's script, cleared by {@link #cleanUp()}.
   */
  public static final String A_PROJECT_WHOSE_WORK_HAS_WORKSPACES =
      "a project whose work has workspaces";

  /**
   * Three REPORTED root tickets in one project, filed in order, the first carrying priority 2 and
   * the other two unranked (qits-753): what a board's drag and drop reorders. {@code qualifiedId}
   * is the last of them, the one a drop moves; {@code anchor} the first, ranked one, the sibling it
   * is dropped against.
   */
  public static final String THREE_REPORTED_TICKETS = "three reported tickets, one with a priority";

  /**
   * Seven work items in one project, for a long-running agent's picks (qits-2595): a REPORTED BUG
   * at priority 0, then a REPORTED epic at priority 5, then a READY_FOR_DEV IMPROVEMENT ticket at
   * priority 5 (filed after the epic), all three unassigned and takeable; a ticket tagged
   * RESERVED_FOR_HUMAN and a REFINED ticket, both unassigned and neither takeable; and two tickets
   * assigned to {@code developer}, one IMPLEMENTING and one DONE. {@code
   * ?unassigned=true&order=priority&limit=10} answers the BUG, the epic and the improvement.
   */
  public static final String WORK_FOR_A_LONG_RUNNING_AGENT =
      "work for a long-running agent to take and hold";

  /**
   * {@link #WORK_FOR_A_LONG_RUNNING_AGENT}'s seven items under a second name (qits-2595), so the
   * same seed records a second {@code listProjectWork}: a golden master is one file per state and
   * operation. {@code ?assignee=developer&active=true} answers the IMPLEMENTING ticket alone.
   */
  public static final String WORK_A_LONG_RUNNING_AGENT_HOLDS =
      "work a long-running agent holds";
  public static final String A_REFINED_TICKET = "a refined ticket";
  public static final String A_READY_FOR_DEV_TICKET = "a ready for dev ticket";
  public static final String AN_IMPLEMENTING_TICKET = "an implementing ticket";
  public static final String AN_IMPLEMENTED_TICKET = "an implemented ticket";
  public static final String A_VERIFYING_TICKET = "a verifying ticket";
  public static final String A_DROPPED_TICKET = "a dropped ticket";
  public static final String A_REPORTED_EPIC = "a reported epic";
  public static final String A_REFINED_EPIC = "a refined epic";
  public static final String A_READY_FOR_DEV_EPIC = "a ready for dev epic";
  public static final String AN_IMPLEMENTING_EPIC = "an implementing epic";
  public static final String AN_IMPLEMENTED_EPIC = "an implemented epic";
  public static final String A_VERIFYING_EPIC = "a verifying epic";
  public static final String A_DROPPED_EPIC = "a dropped epic";
  public static final String AN_ITEM_THAT_OTHER_ITEMS_NAME_AS_THEIR_SUPERSEDED_BY =
      "an item that other items name as their supersededBy";

  // The landing app's detail page, one state per archetype (and per ticket type). All seven seed
  // the same project — see #workInDetail — and differ only in the entity they focus on.
  public static final String AN_EPIC_IN_DETAIL = "an epic in detail";
  public static final String A_FEATURE_IN_DETAIL = "a feature in detail";
  public static final String A_TASK_IN_DETAIL = "a task in detail";
  public static final String A_BUG_TICKET_IN_DETAIL = "a bug ticket in detail";
  public static final String AN_IMPROVEMENT_TICKET_IN_DETAIL = "an improvement ticket in detail";
  public static final String A_MAINTENANCE_TICKET_IN_DETAIL = "a maintenance ticket in detail";

  /** Each detail state, by the param naming the entity it focuses on. */
  public static final Map<String, String> IN_DETAIL = inDetail();

  /**
   * The ticket states for the status door, by the status each leaves the ticket in. {@link
   * #A_VERIFIED_TICKET} is one of them.
   */
  public static final Map<String, EntityStatus> TICKET_IN_STATUS = ticketsInStatus();

  /** The epic states for the status door, as {@link #TICKET_IN_STATUS}. */
  public static final Map<String, EntityStatus> EPIC_IN_STATUS = epicsInStatus();

  public static final String NO_PROJECT_WITH_THE_GIVEN_ID = "no project with the given id";
  public static final String NO_REPOSITORY_WITH_THE_GIVEN_ID = "no repository with the given id";

  // Round 2 of qits-1149: the states other services' and the CLI's pacts asked for.
  public static final String AN_AGENT_LAUNCH_IMAGE_IN_USE = "an agent launch image in use";
  public static final String A_PROJECT_AND_AN_UNADOPTED_REPOSITORY_ON_THE_GIT_HOST =
      "a project and an unadopted repository on the git host";
  public static final String A_PROJECT_TO_CREATE_A_REPOSITORY_IN =
      "a project to create a repository in";
  public static final String A_REPOSITORY_WITH_A_BRANCH_TO_RELEASE =
      "a repository with a branch to release";
  public static final String A_RELEASE_REQUEST_OPEN_TO_ANOTHER_BRANCH =
      "a release request open to another branch";
  public static final String A_REPOSITORY_WITH_RELEASED_RELEASE_REQUESTS =
      "a repository with released release requests";
  public static final String A_REPOSITORY_WITH_A_RELEASE_NOT_MERGED_TO_MAIN =
      "a repository with a release not merged to main";
  public static final String A_REPOSITORY_WITH_A_TAGGED_RELEASE_WHOSE_REQUEST_WENT_OBSOLETE_MID_PUBLISH =
      "a repository with a tagged release whose request went obsolete mid-publish";
  /**
   * The soft feature freeze (epic qits-1580): an active request frozen at three counted branches
   * (branches naming a work item) and the request queued behind it, holding a fourth.
   */
  public static final String A_FROZEN_RELEASE_REQUEST_WITH_A_QUEUED_NEXT_REQUEST =
      "a frozen release request with a queued next request";
  public static final String THE_ARCHETYPE_REGISTRYS_UPDATE_SCHEMA =
      "the archetype registry's update schema";
  public static final String THE_ARCHETYPE_REGISTRYS_TRANSITION_SCHEMA =
      "the archetype registry's transition schema";
  public static final String A_TICKET_WITH_A_DISPATCHED_AGENT = "a ticket with a dispatched agent";
  public static final String REPOSITORIES_WITH_DECOMMISSIONABLE_TAGS =
      "repositories with decommissionable tags";

  // qits-1572: the front desk's prompt and last-answer doors, proxied to a fake daemon standing
  // behind the real reverse tunnel (agenthost/FakeProjectDaemon), held until cleanUp.
  public static final String A_PROJECT_WHOSE_FRONT_DESK_IS_RUNNING =
      "a project whose front desk is running";

  /** What the front-desk state's daemon answers a prompt: delivered at once. */
  static final String FRONT_DESK_PROMPTED =
      "{\"commandId\":\"desk-command-1\",\"state\":\"RUNNING\",\"delivered\":true,"
          + "\"queued\":false,\"position\":null}";

  /** What it answers for the last answer: one, with its text. */
  static final String FRONT_DESK_LAST_ANSWER =
      "{\"commandId\":\"desk-command-1\",\"sessionId\":\"desk-session-1\","
          + "\"state\":\"RUNNING\",\"text\":\"Two tickets are ready for dev.\","
          + "\"at\":\"2026-01-01T00:00:00Z\"}";

  // qits-2154: the named agents' doors, proxied to a fake daemon of capability 4 standing behind the
  // real reverse tunnel, as the front desk's state does; held until cleanUp.
  public static final String A_PROJECT_WHOSE_NAMED_AGENT_IS_RUNNING =
      "a project whose named agent is running";

  /** What the named-agent state's daemon lists: the UI builder, running. */
  static final String NAMED_AGENTS_LISTED =
      "{\"agents\":[{\"name\":\"ui-builder\",\"key\":\"agent:ui-builder\","
          + "\"surface\":\"project.ui-builder\",\"state\":\"RUNNING\","
          + "\"commandId\":\"ui-builder-command-1\",\"sessionId\":\"ui-builder-session-1\"}]}";

  /** What it answers a prompt to the UI builder: delivered at once. */
  static final String NAMED_AGENT_PROMPTED =
      "{\"commandId\":\"ui-builder-command-1\",\"state\":\"IDLE\",\"delivered\":true,"
          + "\"queued\":false,\"position\":null}";

  /** What it answers for the UI builder's last answer: one, with its text. */
  static final String NAMED_AGENT_LAST_ANSWER =
      "{\"commandId\":\"ui-builder-command-1\",\"sessionId\":\"ui-builder-session-1\","
          + "\"state\":\"IDLE\",\"text\":\"Pitched one snapshot: the header without its"
          + " banner.\",\"at\":\"2026-01-01T00:00:00Z\"}";

  /**
   * qits-2155: the pitch doors. The project's {@code ui-builder} named agent, holding the bearer
   * {@link #PITCH_AGENT_BEARER}; one live pitch with two versions on the project's repository
   * {@code contract-app}, and one archived pitch beside it. Params {@code projectId}, {@code
   * repositoryId}, {@code pitchId} (the live pitch), {@code archivedPitchId} and the {@code
   * authorization} the agent presents (its token subject is in no answer).
   */
  public static final String A_PROJECT_WITH_A_PITCH = "a project with a pitch";

  /** The bearer the pitch state's {@code ui-builder} agent presents. */
  static final String PITCH_AGENT_BEARER = "Bearer contract-ui-builder";

  // qits-1612: the desk trigger read door, over one delivered window of two lines (epic qits-1604).
  public static final String A_PROJECT_WHOSE_DESK_RECEIVED_A_TRIGGER_MESSAGE =
      "a project whose desk received a trigger message";

  /**
   * qits-2039: a delivered window of one {@code desk-mentioned} line (qits-1660), a comment that
   * addressed {@code @desk}, so the line carries its {@code commentId}. Param {@code projectId}.
   */
  public static final String A_PROJECT_WHOSE_DESK_WAS_ADDRESSED_IN_A_COMMENT =
      "a project whose desk was addressed in a comment";

  /**
   * qits-2039: one OPEN ISSUE (qits-1819) in a project of its own. Params {@code projectId}, {@code
   * qualifiedId} (the issue).
   */
  public static final String A_PROJECT_WITH_AN_OPEN_ISSUE = "a project with an open issue";

  /**
   * qits-2538: one REPORTED BUG ticket made from a qits-observability error issue, alone in its
   * project, its {@code errorIssue} {@link #AN_ERROR_ISSUE} — the fingerprint the observability
   * state gives its first issue, so a consumer records both sides with one id. Params {@code
   * projectId}, {@code qualifiedId} (the ticket), {@code errorIssue}.
   */
  public static final String A_TICKET_MADE_FROM_AN_ERROR_ISSUE =
      "a ticket made from an error issue";

  /** The error issue {@link #A_TICKET_MADE_FROM_AN_ERROR_ISSUE}'s ticket names. */
  public static final String AN_ERROR_ISSUE = "0123456789abcdef0123456789abcdef";

  /**
   * qits-2039: two PLANNED ideas, the second ({@code ideaId}) enabled by the first ({@code
   * enablerIdeaId}), which is archived after the link was made. Params {@code projectId}, {@code
   * ideaId}, {@code enablerIdeaId}.
   */
  public static final String AN_IDEA_ENABLED_BY_ANOTHER_IDEA = "an idea enabled by another idea";

  // qits-1720: the branch-delivery read door, over one branch the ledger holds RELEASED.
  public static final String BRANCH_TICKET_QITS_9001_IS_RELEASED_IN_QITS_DEMO_SERVICE =
      "branch ticket/qits-9001 is RELEASED in qits-demo-service";

  // qits-1873: the wrapper-closings read door, over one VERIFIED ticket per verdict.
  public static final String A_PROJECT_WITH_VERIFIED_TICKETS_IN_EVERY_WRAPPER_VERDICT =
      "a project with VERIFIED tickets in every wrapper verdict";

  /**
   * qits-1885: the backup twin reset door. A library on the git host at one seeded commit, whose
   * backup twin — a real bare standing in for the forge — holds a README-only first commit of its
   * own, unrelated to ours: the live qits-bootstrap-javalib case, which the backup refuses for
   * ever. Params {@code projectId}, {@code repositoryId}, and the {@code authorization} a person's
   * qits CLI token is presented as, since the door is a person's (or the project's desk's).
   */
  public static final String A_REPOSITORY_WHOSE_BACKUP_TWIN_HOLDS_UNRELATED_HISTORY =
      "a repository whose backup twin holds unrelated history";

  // qits-1934: every remaining operation of the openapi gets a recorded answer.

  /** A slug no project holds yet, {@code contract-<token>}: what the project create door takes. */
  public static final String A_PROJECT_SLUG_THAT_NAMES_NO_PROJECT =
      "a project slug that names no project";

  /**
   * A project whose front desk can be asked for: the edge's domain is configured, so the desk's
   * spec composes, and qits-system (the suite's fake) queues the lease the ensure asks for.
   */
  public static final String A_PROJECT_WHOSE_FRONT_DESK_CAN_BE_LEASED =
      "a project whose front desk can be leased";

  /**
   * A refinement id no room holds: fixed, never random, because the refusal names it unfrozen
   * inside its message.
   */
  public static final String NO_REFINEMENT_WITH_THE_GIVEN_ID = "no refinement with the given id";

  /** A REPORTED ticket's refinement room holding a saved prompt draft, and nothing else. */
  public static final String A_REFINEMENT_ROOM_WITH_A_PROMPT_DRAFT =
      "a refinement room with a prompt draft";

  /** contract-service whose main's {@code repository.yml} already says {@code archived: true}. */
  public static final String A_REPOSITORY_WHOSE_MAIN_ALREADY_SAYS_IT_IS_ARCHIVED =
      "a repository whose main already says it is archived";

  /** contract-service with one recorded reset of its backup twin, between two fixed shas. */
  public static final String A_REPOSITORY_WHOSE_BACKUP_TWIN_WAS_RESET =
      "a repository whose backup twin was reset";

  /** contract-service holding {@code main} and {@code feature/export}, seeded commits. */
  public static final String A_REPOSITORY_WITH_A_SECOND_BRANCH =
      "a repository with a second branch";

  /** A technical process id no process holds: fixed, as the refinement's is. */
  public static final String NO_TECHNICAL_PROCESS_WITH_THE_GIVEN_ID =
      "no technical process with the given id";

  /**
   * The capability catalogue holding one report (qits-1934): a CLAUDE container on the fixed image
   * {@link #CAPABILITY_IMAGE_VERSION}, as {@link #CAPABILITY_REPORT} says, and no KIMI report, so
   * KIMI answers its shipped fallback. The table is cleared first: it is estate-wide.
   */
  public static final String A_CONTAINER_REPORTED_ITS_HARNESS_CAPABILITIES =
      "a container reported its harness capabilities";

  /**
   * Every agent surface at its shipped default, as a boot leaves the store (qits-1934): every
   * surface row, built-in attachment and revision cleared and seeded afresh, and the MCP catalog,
   * its attachments and its credentials empty. Param {@code surface}, {@code project.work}.
   */
  public static final String EVERY_AGENT_SURFACE_AT_ITS_SHIPPED_DEFAULT =
      "every agent surface at its shipped default";

  /**
   * {@link #EVERY_AGENT_SURFACE_AT_ITS_SHIPPED_DEFAULT}, then {@code project.work} saved once by the
   * seeder, its boot revision dropped: its trail is that one save. Param {@code surface}.
   */
  public static final String AN_AGENT_SURFACE_WITH_A_SAVED_REVISION =
      "an agent surface with a saved revision";

  /**
   * One external MCP server in an otherwise empty catalog (qits-1934): the credential {@code
   * env.WEATHER_TOKEN} set to a placeholder, and the entry {@code weather} presenting it as its
   * Authorization header, attached by no surface. Params {@code catalogKey}, {@code credentialKey}.
   */
  public static final String AN_EXTERNAL_MCP_SERVER_IN_THE_CATALOG =
      "an external MCP server in the catalog";

  /**
   * {@link #AN_EXTERNAL_MCP_SERVER_IN_THE_CATALOG}'s credential, named by a catalog entry (qits-3436):
   * the credential a delete is refused for while the entry names it. The catalog state's own entry
   * takes no credential, so its credential deletes — the answer the {@code qits} CLI's pact holds.
   */
  public static final String AN_MCP_CREDENTIAL_A_CATALOG_ENTRY_NAMES =
      "an MCP credential a catalog entry names";

  /** The image a {@link #A_CONTAINER_REPORTED_ITS_HARNESS_CAPABILITIES} report names: fixed. */
  static final String CAPABILITY_IMAGE_VERSION = "2026.101.0";

  /** The report {@link #A_CONTAINER_REPORTED_ITS_HARNESS_CAPABILITIES} records, as a daemon sends it. */
  static final String CAPABILITY_REPORT =
      "{\"reportedBy\":\"contract-daemon\",\"imageVersion\":\""
          + CAPABILITY_IMAGE_VERSION
          + "\",\"capabilities\":[{\"harness\":\"CLAUDE\","
          + "\"harnessVersion\":\"2.1.0 (Claude Code)\","
          + "\"models\":[\"opus\",\"sonnet\",\"haiku\"],\"modelsEnumerated\":false,"
          + "\"effortSupported\":true,\"effortLevels\":[\"low\",\"medium\",\"high\"],"
          + "\"authenticated\":true,\"authDetail\":\"Signed in.\","
          + "\"probeFailed\":false,\"probeDetail\":\"\"}]}";

  /** The surface the agent-surface states name. */
  static final String CONTRACT_SURFACE = "project.work";

  /** The catalog entry and credential {@link #AN_EXTERNAL_MCP_SERVER_IN_THE_CATALOG} holds. */
  static final String CONTRACT_MCP_KEY = "weather";

  static final String CONTRACT_MCP_CREDENTIAL = "env.WEATHER_TOKEN";

  /** Not a secret: the placeholder value the catalog state's credential holds. */
  static final String CONTRACT_MCP_CREDENTIAL_VALUE = "Bearer contract-placeholder";

  /** The refinement id {@link #NO_REFINEMENT_WITH_THE_GIVEN_ID} names. */
  static final String UNKNOWN_REFINEMENT_ID = "987654321";

  /** The process id {@link #NO_TECHNICAL_PROCESS_WITH_THE_GIVEN_ID} names. */
  static final String UNKNOWN_TECHNICAL_PROCESS_ID = "19340000-0000-4000-8000-000000000404";

  /** The domain {@link #A_PROJECT_WHOSE_FRONT_DESK_CAN_BE_LEASED} configures for the edge. */
  private static final String FRONT_DESK_DOMAIN = "contract.example.test";

  /** The released branch's name, fixed: the read door is addressed by it. */
  static final String RELEASED_BRANCH = "ticket/qits-9001";

  /** The repository it was released in, fixed for the same reason. */
  static final String RELEASED_BRANCH_REPOSITORY = "qits-demo-service";

  /** The trigger state's window, fixed so the recording is the same on every run. */
  static final UUID DESK_TRIGGER_WINDOW = UUID.fromString("16040000-0000-4000-8000-000000000001");

  /** The comment state's window, fixed for the same reason, and apart from the trigger state's. */
  static final UUID DESK_COMMENT_WINDOW = UUID.fromString("16600000-0000-4000-8000-000000000001");

  /**
   * The comment the comment state's line names: fixed, because the line's {@code cause} ({@code
   * comment <first 8>}) carries it unfrozen.
   */
  static final String DESK_COMMENT_ID = "16600000-0000-4000-8000-000000000041";

  /** When the trigger state's window opened; its lines, close and delivery follow it. */
  private static final Instant DESK_TRIGGER_OPENED = Instant.parse("2026-01-01T00:01:00Z");

  /**
   * A person's {@code qits} CLI token ({@link ContractBearers#grantPerson}): what the approve and
   * decline doors take as proof of a person when the call comes from a terminal, not a browser.
   * Its subject is {@code dev}, the name the browser session these doors recorded with carried.
   */
  static final String PERSON_CLI_BEARER = "Bearer qits_tok_contract-person-cli";

  /** The fold the release-request states script the merger to answer, first and after a change. */
  static final String SCRIPTED_FOLD = "5eed5eed5eed5eed5eed5eed5eed5eed5eed0001";

  static final String SCRIPTED_REFOLD = "5eed5eed5eed5eed5eed5eed5eed5eed5eed0002";

  /** The three component repositories {@link #A_PROJECT_WITH_3_REPOSITORIES} creates. */
  static final List<String> THREE_REPOSITORIES =
      List.of("contract-service", "contract-frontend", "contract-daemon");

  /** When the seeded release requests moved: a fixed base, a minute apart per request. */
  private static final Instant SEEDED_AT = Instant.parse("2026-01-01T00:00:00Z");

  /** Who the seeded work items name as their reporter. */
  private static final String SEEDER = "contract-seeder";

  /** The inert record every seeded project carries — a reserved TLD and a documentation address. */
  private static final ProjectDnsRecord DNS =
      new ProjectDnsRecord("example.test.eu", ProjectDnsRecordType.A, "203.0.113.9");

  /**
   * What a state hands back.
   *
   * @param params the state's parameters, keys sorted — what a pact {@code @State} method returns.
   *     A UUID param's frozen number is sticky to the committed {@code golden-masters/index.json}
   *     ({@link Freezer#seed(Map, Map)}): adding or removing a param never renumbers the others
   * @param uniqueTokens random tokens the state had to put into names to keep them unique
   * @param sequenceParams the params whose value is a database sequence number (a refinement's
   *     id), which the recorder freezes to 1, 2, … in this order
   */
  public record Setup(Map<String, String> params, List<String> uniqueTokens, List<String> sequenceParams) {

    public Setup(Map<String, String> params, List<String> uniqueTokens) {
      this(params, uniqueTokens, List.of());
    }
  }

  @Inject ProjectService projectService;

  @Inject WorkEntityService work;

  /** The rows themselves, for a state no move may reach any more (a pre-gate row). */
  @Inject eu.wohlben.qits.entities.persistence.WorkEntityRepository workEntityRows;

  /** The ideas the idea state seeds (qits-1387). */
  @Inject eu.wohlben.qits.entities.control.IdeaService ideas;

  /** What a work item needs (qits-1903), written as the work doors write it. */
  @Inject eu.wohlben.qits.entities.control.NeedService needs;

  @Inject eu.wohlben.qits.entities.control.EntityCommentService comments;

  @Inject eu.wohlben.qits.entities.control.DossierService dossier;

  @Inject eu.wohlben.qits.entities.control.DossierAssetService dossierAssets;

  @Inject eu.wohlben.qits.projects.api.EntityBlocks blocks;

  /** The derived block's door, for the state whose agent is waiting (qits-895). */
  @Inject eu.wohlben.qits.projects.api.AgentWaiting agentWaiting;

  /** Opens a refinement room, for the state whose epic inlines one of its sketches. */
  @Inject eu.wohlben.qits.projects.refinementhost.RefinementService refinements;

  @Inject eu.wohlben.qits.projects.refinementhost.RefinementPromptAttachments attachments;

  /** Writes a design into a room, for the state the `qits work design` commands read. */
  @Inject eu.wohlben.qits.projects.refinementhost.RefinementDesigns designs;

  /**
   * The test suite's dispatch port: a dispatch press records here and starts no agent. An {@code
   * Instance} because a test profile may take the port away ({@code
   * EntityDispatchWithNoWorkspacesTest}), and this bean is in every test application.
   */
  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentDispatch>
      dispatches;

  /** The test suite's turn port, reset with {@link #dispatches} so no earlier test's script leaks. */
  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentTurns>
      turns;

  /** Writes the release fixture's commits; see {@link SeededGit}. */
  @Inject eu.wohlben.qits.projects.control.GitExecutor gitWork;

  @Inject eu.wohlben.qits.projects.control.GitHostAddress gitHost;

  @Inject eu.wohlben.qits.projects.control.GitMirrorRegistry mirrors;

  /** Holds a request's automations note in memory; forgotten again by {@link #cleanUp()}. */
  @Inject eu.wohlben.qits.projects.control.AutomationLedger automationLedger;

  // The release flow's shared fakes. Instances for the reason {@link #dispatches} is one.
  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.releasehost.RecordingReleaseGitHost>
      releaseGitHost;

  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.releasehost.FakeActiveBuilds>
      activeBuilds;

  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.releasehost.FakeReleaseDecisions>
      releaseDecisions;

  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.deploymenthost.FakeDeploymentRequests>
      deploymentRequests;

  @Inject
  jakarta.enterprise.inject.Instance<
          eu.wohlben.qits.projects.releasehost.RecordingBackingBranchMerger>
      merger;

  /** Gate 3's closures (epic qits-897): what is downstream of each repository. */
  @Inject
  jakarta.enterprise.inject.Instance<
          eu.wohlben.qits.projects.maintenancehost.FakeDownstreamComponents>
      downstreamComponents;

  /** What qits-maintenance recorded of each bump (qits-2995); reset by {@link #cleanUp()}. */
  @Inject
  jakarta.enterprise.inject.Instance<
          eu.wohlben.qits.projects.maintenancehost.FakeDependencyChanges>
      dependencyChanges;

  /** Whether a state scripted {@link #dependencyChanges}. */
  private boolean dependencyChangesTouched;

  /** Gate 3's cache of those closures, primed so a display read knows what is upstream. */
  @Inject eu.wohlben.qits.projects.control.UpstreamClosures upstreamClosures;

  /** Whether a state scripted {@link #downstreamComponents}; reset by {@link #cleanUp()}. */
  private boolean downstreamTouched;

  /**
   * Whether a state scripted the agents {@link #dispatches} answers; reset by {@link #cleanUp()},
   * since that script answers every lookup whatever it asks about.
   */
  private boolean agentsTouched;

  /** Opens release requests the way the door does, for the state that adds a source to one. */
  @Inject eu.wohlben.qits.projects.control.ReleaseRequests releaseRequests;

  /** The fake git host's lifecycle port: a bare the bootstrap made, waiting to be adopted. */
  @Inject eu.wohlben.qits.projects.control.GitHostRepositories gitHostRepositories;

  /** Gives a state's wrapper the forge backup url an adopted repository's url is judged against. */
  @Inject eu.wohlben.qits.projects.control.RepositoryService repositoryService;

  /** What a launch would pull: the pins route reads these two and nothing else. */
  @Inject eu.wohlben.qits.projects.deskhost.FrontDeskSpecs agentContainers;


  /** Whether a state scripted the merger, which cleanUp sets back to fresh merges. */
  private boolean mergerTouched;

  /** Repositories whose requests a DOOR opened (ids unknown to the state), removed by cleanUp. */
  private final List<String> requestRepos = new ArrayList<>();

  /** The repository's release-request settings, where {@code manual-review} is declared. */
  private static final String SETTINGS_FILE = ".config/qits/release-requests.yml";

  /** The deployment declaration at a repository's main or tag. */
  private static final String DEPLOYMENTS_FILE = ".config/qits/deployments.yml";

  /** Repositories whose released tags and verdicts {@link #cleanUp()} removes. */
  private final List<String> seededRepos = new ArrayList<>();

  /** Whether a state scripted the decisions or deployments fakes, which cleanUp resets. */
  private boolean fakesTouched;

  /** Turns a state's {@code authorization} param into the identity the edge forwards for it. */
  @Inject ContractBearers bearers;

  /** The trigger state's two sources, which render its window's message as the sweep does. */
  @Inject eu.wohlben.qits.projects.desktriggers.WorkVerifiedSource workVerifiedSource;

  @Inject eu.wohlben.qits.projects.desktriggers.ApprovalNeededSource approvalNeededSource;

  /** The comment state's source, which renders its window's message as the sweep does. */
  @Inject eu.wohlben.qits.projects.desktriggers.DeskMentionedSource deskMentionedSource;

  /** The fake daemon the front-desk state stands up; closed by {@link #cleanUp()}. */
  private eu.wohlben.qits.projects.agenthost.FakeProjectDaemon frontDeskDaemon;

  @Inject io.vertx.core.Vertx vertx;

  @Inject eu.wohlben.qits.projects.agenthost.AgentTunnels tunnels;

  /** This service's own listener, which the fake daemon dials as a real one dials the edge. */
  @Inject io.quarkus.vertx.http.HttpServer httpServer;

  // qits-1934's states.

  /** The desk doors' far side: qits-system's lease doors and the idp's desk tokens, both fakes. */
  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.targethost.FakeSystemLeases>
      systemLeases;

  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.deskhost.FakeFrontDeskTokens>
      frontDeskTokens;

  @Inject eu.wohlben.qits.projects.deskhost.FrontDesks frontDesks;

  /** The pitch state's store (qits-2155), written as the doors write it. */
  @Inject eu.wohlben.qits.projects.control.Pitches pitches;

  /** The processes pull, push and sync start, waited on by {@link #cleanUp()}. */
  @Inject
  jakarta.enterprise.inject.Instance<eu.wohlben.qits.projects.control.TechnicalProcessRegistry>
      processes;

  @Inject eu.wohlben.qits.projects.refinementhost.RefinementPromptDrafts drafts;

  /** The estate-wide agent configuration tables the agent states reset (qits-1934). */
  @Inject eu.wohlben.qits.projects.control.AgentCapabilityCatalogueService capabilityCatalogue;

  @Inject eu.wohlben.qits.projects.control.AgentMcpCatalogService mcpCatalog;

  @Inject eu.wohlben.qits.projects.control.AgentMcpCredentialStore mcpCredentials;

  @Inject eu.wohlben.qits.projects.startup.AgentSurfaceSeed surfaceSeed;

  @Inject eu.wohlben.qits.projects.persistence.AgentHarnessCapabilityRepository capabilityRows;

  @Inject eu.wohlben.qits.projects.persistence.AgentMcpCatalogEntryRepository mcpEntryRows;

  @Inject eu.wohlben.qits.projects.persistence.AgentMcpCredentialRepository mcpCredentialRows;

  @Inject
  eu.wohlben.qits.projects.persistence.AgentSurfaceExternalMcpAttachmentRepository
      externalAttachmentRows;

  @Inject
  eu.wohlben.qits.projects.persistence.AgentSurfaceMcpAttachmentRepository builtInAttachmentRows;

  @Inject eu.wohlben.qits.projects.persistence.AgentSurfaceConfigurationRepository surfaceRows;

  @Inject
  eu.wohlben.qits.projects.persistence.AgentSurfaceConfigurationRevisionRepository revisionRows;

  /** Whether a state reset the agent configuration, which {@link #cleanUp()} then resets again. */
  private boolean agentConfigurationTouched;

  /** Slugs a state handed the create door, whose projects {@link #cleanUp()} deletes again. */
  private final List<String> createdSlugs = new ArrayList<>();

  /** The project whose desk a state let be leased, removed by {@link #cleanUp()}. */
  private String leasedDesk;

  /** Repositories a door may start a background git walk on, settled by {@link #cleanUp()}. */
  private final List<String> settleRepos = new ArrayList<>();

  /** Repositories whose backup reset rows a state wrote, deleted by {@link #cleanUp()}. */
  private final List<String> seededResets = new ArrayList<>();

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();

  /** Release requests and CI verdicts the states wrote, removed again by {@link #cleanUp()}. */
  private final List<String> seededRequests = new ArrayList<>();

  private final List<String> seededVerdicts = new ArrayList<>();

  public ProviderStates() {
    states.put(A_PROJECT_EXISTS, this::aProjectExists);
    states.put(TWO_PROJECTS_EXIST, this::twoProjectsExist);
    states.put(NO_PROJECTS_EXIST, this::noProjectsExist);
    states.put(THE_DEVELOPMENT_GUIDE_SHIPS, this::theDevelopmentGuideShips);
    states.put(A_PROJECT_WITH_ONE_REPOSITORY, this::aProjectWithOneRepository);
    states.put(A_PROJECT_WITH_3_REPOSITORIES, this::aProjectWith3Repositories);
    states.put(A_REPOSITORY_EXISTS, this::aRepositoryExists);
    states.put(A_PROJECT_WITH_REFINED_WORK, this::aProjectWithRefinedWork);
    states.put(A_PROJECT_WITH_WORK_TO_BRIEF, this::aProjectWithWorkToBrief);
    states.put(A_PROJECT_WITH_NO_WORK, this::aProjectWithNoWork);
    states.put(A_PROJECT_WHOSE_WORK_HAS_WORKSPACES, this::aProjectWhoseWorkHasWorkspaces);
    states.put(THREE_REPORTED_TICKETS, this::threeReportedTickets);
    states.put(
        WORK_FOR_A_LONG_RUNNING_AGENT, () -> workForALongRunningAgent(WORK_FOR_A_LONG_RUNNING_AGENT));
    states.put(
        WORK_A_LONG_RUNNING_AGENT_HOLDS,
        () -> workForALongRunningAgent(WORK_A_LONG_RUNNING_AGENT_HOLDS));
    states.put(A_PROJECT_WITH_IDEAS, this::aProjectWithIdeas);
    states.put(THREE_IDEAS, this::threeIdeas);
    states.put(A_PROJECT_WITH_PENDING_RELEASE_REQUESTS, this::aProjectWithPendingReleaseRequests);
    states.put(A_PROJECT_WITH_NO_RELEASE_REQUESTS, this::aProjectWithNoReleaseRequests);
    RELEASE_REQUEST_DETAILS.forEach(name -> states.put(name, () -> releaseRequestInDetail(name)));
    // Not a detail state: recorded for its automations alone, on the detail and the list answer.
    states.put(
        A_RELEASE_REQUEST_WITH_AN_AUTOMATION_THAT_DOES_NOT_APPLY,
        () -> releaseRequestInDetail(A_RELEASE_REQUEST_WITH_AN_AUTOMATION_THAT_DOES_NOT_APPLY));
    // The same, for a kind QA checks instead of the pre-run (qits-1178).
    states.put(
        A_RELEASE_REQUEST_WITH_AN_AUTOMATION_CHECKED_BY_QA,
        () -> releaseRequestInDetail(A_RELEASE_REQUEST_WITH_AN_AUTOMATION_CHECKED_BY_QA));
    states.put(
        A_RELEASE_REQUEST_WHOSE_FOLD_CARRIES_A_DEPENDENCY_BUMP,
        this::aReleaseRequestWhoseFoldCarriesADependencyBump);
    // Not a detail state either: recorded for the deploy hold alone (qits-2268).
    states.put(
        A_RELEASE_REQUEST_WHOSE_DEPLOY_IS_HELD,
        () -> releaseRequestInDetail(A_RELEASE_REQUEST_WHOSE_DEPLOY_IS_HELD));
    states.put(
        A_RELEASED_REQUEST_WHOSE_DEPLOY_IS_HELD_FOR_A_TICKET,
        this::aReleasedRequestWhoseDeployIsHeldForATicket);
    states.put(
        A_RELEASE_REQUEST_HELD_BY_AN_UPSTREAM_RELEASE, this::aReleaseRequestHeldByAnUpstreamRelease);
    states.put(
        A_PROJECT_WITH_RELEASE_REQUESTS_IN_EVERY_STATE, this::aProjectWithReleaseRequestsInEveryState);
    states.put(
        A_PROJECT_WITH_REPOSITORIES_IN_COMPONENTS, this::aProjectWithRepositoriesInComponents);
    states.put(A_PROJECT_WITH_WORK_IN_EVERY_STATUS, this::aProjectWithWorkInEveryStatus);
    states.put(
        AN_ITEM_THAT_OTHER_ITEMS_NAME_AS_THEIR_SUPERSEDED_BY,
        this::anItemThatOtherItemsNameAsTheirSupersededBy);
    states.put(AN_EPIC_WITH_FEATURES_AND_TASKS, this::anEpicWithFeaturesAndTasks);
    states.put(AN_EPIC_WITH_TASKS_IN_EVERY_STATUS, this::anEpicWithTasksInEveryStatus);
    states.put(
        AN_EPIC_WITH_A_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED,
        () ->
            anEpicWithAFeatureWhoseTasksAreAllVerified(
                AN_EPIC_WITH_A_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED));
    states.put(
        AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED,
        () ->
            anEpicWithAFeatureWhoseTasksAreAllVerified(
                AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED));
    states.put(
        AN_IMPLEMENTING_EPIC_WITH_FEATURES_IN_MIXED_STATUSES,
        this::anImplementingEpicWithFeaturesInMixedStatuses);
    states.put(A_VERIFIED_EPIC, this::aVerifiedEpic);
    states.put(A_VERIFIED_TICKET, this::aVerifiedTicket);
    states.put(A_TICKET_OF_EVERY_TYPE, this::aTicketOfEveryType);
    states.put(
        A_VERIFIED_EPIC_WITH_EVERY_TASK_IMPLEMENTED,
        () -> anEpicWithEveryTaskImplemented(A_VERIFIED_EPIC_WITH_EVERY_TASK_IMPLEMENTED));
    states.put(
        A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED,
        () -> anEpicWithEveryTaskImplemented(A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED));
    states.put(THE_ARCHETYPE_REGISTRY, ProviderStates::theArchetypeRegistry);
    states.put(A_TICKET_WITH_A_COMMENT, this::aTicketWithAComment);
    states.put(A_TICKET_ITS_AGENT_IS_WAITING_ON, this::aTicketItsAgentIsWaitingOn);
    states.put(
        A_TICKET_ITS_AGENT_WAITS_ON_A_DECLARED_WAIT, this::aTicketItsAgentWaitsOnADeclaredWait);
    states.put(AN_EPIC_WITH_A_SKETCH_TO_INLINE, this::anEpicWithASketchToInline);
    states.put(A_TICKET_WITH_A_DESIGN, this::aTicketWithADesign);
    states.put(A_TICKET_THAT_NEEDS_ANOTHER, this::aTicketThatNeedsAnother);
    TICKET_IN_STATUS.forEach(
        (name, status) -> {
          if (!name.equals(A_VERIFIED_TICKET)) {
            states.put(name, () -> aTicketIn(name, status));
          }
        });
    EPIC_IN_STATUS.forEach(
        (name, status) -> {
          if (!name.equals(A_VERIFIED_EPIC)) {
            states.put(name, () -> anEpicIn(name, status));
          }
        });
    IN_DETAIL.forEach((name, focus) -> states.put(name, () -> workInDetail(name, focus)));
    states.put(NO_PROJECT_WITH_THE_GIVEN_ID, this::noProjectWithTheGivenId);
    states.put(NO_REPOSITORY_WITH_THE_GIVEN_ID, this::noRepositoryWithTheGivenId);
    states.put(AN_AGENT_LAUNCH_IMAGE_IN_USE, this::anAgentLaunchImageInUse);
    states.put(
        A_PROJECT_AND_AN_UNADOPTED_REPOSITORY_ON_THE_GIT_HOST,
        this::aProjectAndAnUnadoptedRepositoryOnTheGitHost);
    states.put(A_PROJECT_TO_CREATE_A_REPOSITORY_IN, this::aProjectToCreateARepositoryIn);
    states.put(A_REPOSITORY_WITH_A_BRANCH_TO_RELEASE, this::aRepositoryWithABranchToRelease);
    states.put(A_RELEASE_REQUEST_OPEN_TO_ANOTHER_BRANCH, this::aReleaseRequestOpenToAnotherBranch);
    states.put(
        A_REPOSITORY_WITH_RELEASED_RELEASE_REQUESTS,
        () -> aRepositoryWithReleases(A_REPOSITORY_WITH_RELEASED_RELEASE_REQUESTS));
    states.put(
        A_REPOSITORY_WITH_A_RELEASE_NOT_MERGED_TO_MAIN,
        () -> aRepositoryWithReleases(A_REPOSITORY_WITH_A_RELEASE_NOT_MERGED_TO_MAIN));
    states.put(
        A_REPOSITORY_WITH_A_TAGGED_RELEASE_WHOSE_REQUEST_WENT_OBSOLETE_MID_PUBLISH,
        this::aTaggedReleaseObsoletedMidPublish);
    states.put(
        A_FROZEN_RELEASE_REQUEST_WITH_A_QUEUED_NEXT_REQUEST,
        this::aFrozenReleaseRequestWithAQueuedNextRequest);
    states.put(THE_ARCHETYPE_REGISTRYS_UPDATE_SCHEMA, ProviderStates::theArchetypeRegistry);
    states.put(THE_ARCHETYPE_REGISTRYS_TRANSITION_SCHEMA, ProviderStates::theArchetypeRegistry);
    states.put(A_TICKET_WITH_A_DISPATCHED_AGENT, this::aTicketWithADispatchedAgent);
    states.put(
        REPOSITORIES_WITH_DECOMMISSIONABLE_TAGS, this::repositoriesWithDecommissionableTags);
    states.put(A_PROJECT_WHOSE_FRONT_DESK_IS_RUNNING, this::aProjectWhoseFrontDeskIsRunning);
    states.put(A_PROJECT_WHOSE_NAMED_AGENT_IS_RUNNING, this::aProjectWhoseNamedAgentIsRunning);
    states.put(A_PROJECT_WITH_A_PITCH, this::aProjectWithAPitch);
    states.put(
        A_PROJECT_WHOSE_DESK_RECEIVED_A_TRIGGER_MESSAGE,
        this::aProjectWhoseDeskReceivedATriggerMessage);
    states.put(
        A_PROJECT_WHOSE_DESK_WAS_ADDRESSED_IN_A_COMMENT,
        this::aProjectWhoseDeskWasAddressedInAComment);
    states.put(A_PROJECT_WITH_AN_OPEN_ISSUE, this::aProjectWithAnOpenIssue);
    states.put(A_TICKET_MADE_FROM_AN_ERROR_ISSUE, this::aTicketMadeFromAnErrorIssue);
    states.put(AN_IDEA_ENABLED_BY_ANOTHER_IDEA, this::anIdeaEnabledByAnotherIdea);
    states.put(
        BRANCH_TICKET_QITS_9001_IS_RELEASED_IN_QITS_DEMO_SERVICE,
        this::branchTicketQits9001IsReleasedInQitsDemoService);
    states.put(
        A_PROJECT_WITH_VERIFIED_TICKETS_IN_EVERY_WRAPPER_VERDICT,
        this::aProjectWithVerifiedTicketsInEveryWrapperVerdict);
    states.put(
        A_REPOSITORY_WHOSE_BACKUP_TWIN_HOLDS_UNRELATED_HISTORY,
        this::aRepositoryWhoseBackupTwinHoldsUnrelatedHistory);
    states.put(A_PROJECT_SLUG_THAT_NAMES_NO_PROJECT, this::aProjectSlugThatNamesNoProject);
    states.put(A_PROJECT_WHOSE_FRONT_DESK_CAN_BE_LEASED, this::aProjectWhoseFrontDeskCanBeLeased);
    states.put(NO_REFINEMENT_WITH_THE_GIVEN_ID, this::noRefinementWithTheGivenId);
    states.put(A_REFINEMENT_ROOM_WITH_A_PROMPT_DRAFT, this::aRefinementRoomWithAPromptDraft);
    states.put(
        A_REPOSITORY_WHOSE_MAIN_ALREADY_SAYS_IT_IS_ARCHIVED,
        this::aRepositoryWhoseMainAlreadySaysItIsArchived);
    states.put(A_REPOSITORY_WHOSE_BACKUP_TWIN_WAS_RESET, this::aRepositoryWhoseBackupTwinWasReset);
    states.put(A_REPOSITORY_WITH_A_SECOND_BRANCH, this::aRepositoryWithASecondBranch);
    states.put(NO_TECHNICAL_PROCESS_WITH_THE_GIVEN_ID, this::noTechnicalProcessWithTheGivenId);
    states.put(
        A_CONTAINER_REPORTED_ITS_HARNESS_CAPABILITIES,
        this::aContainerReportedItsHarnessCapabilities);
    states.put(
        EVERY_AGENT_SURFACE_AT_ITS_SHIPPED_DEFAULT, this::everyAgentSurfaceAtItsShippedDefault);
    states.put(AN_AGENT_SURFACE_WITH_A_SAVED_REVISION, this::anAgentSurfaceWithASavedRevision);
    states.put(AN_EXTERNAL_MCP_SERVER_IN_THE_CATALOG, this::anExternalMcpServerInTheCatalog);
    states.put(AN_MCP_CREDENTIAL_A_CATALOG_ENTRY_NAMES, this::anMcpCredentialACatalogEntryNames);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    return setup.get();
  }

  /**
   * Removes the release requests the states wrote. <b>Open requests must not outlive a test</b>:
   * {@code ReleaseRequests.sweep()} walks every open row in the database, so one left behind is a
   * door call inside the next class that sweeps. Callers run this after each recording or
   * verification.
   */
  public void cleanUp() {
    if (frontDeskDaemon != null) {
      frontDeskDaemon.close();
      frontDeskDaemon = null;
    }
    settleProcesses();
    SeededGit.deleteAll();
    deleteBackupTwins();
    bearers.reset();
    removeLeasedDesk();
    deleteCreatedProjects();
    deleteSeededResets();
    if (agentConfigurationTouched) {
      agentConfigurationTouched = false;
      resetAgentConfiguration();
    }
    if (fakesTouched) {
      fakesTouched = false;
      releaseDecisions.get().reset();
      deploymentRequests.get().reset();
    }
    if (mergerTouched) {
      mergerTouched = false;
      merger.get().reset();
    }
    if (downstreamTouched) {
      downstreamTouched = false;
      downstreamComponents.get().reset();
    }
    if (dependencyChangesTouched) {
      dependencyChangesTouched = false;
      dependencyChanges.get().reset();
    }
    if (agentsTouched) {
      agentsTouched = false;
      resetDispatchPorts();
    }
    if (!requestRepos.isEmpty()) {
      List<String> repos = List.copyOf(requestRepos);
      requestRepos.clear();
      seededRequests.addAll(
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      ReleaseRequest.<ReleaseRequest>list("repoId in ?1", repos).stream()
                          .map(row -> row.id)
                          .filter(id -> !seededRequests.contains(id))
                          .toList()));
    }
    if (seededRequests.isEmpty() && seededVerdicts.isEmpty() && seededRepos.isEmpty()) {
      return;
    }
    List<String> ids = List.copyOf(seededRequests);
    List<String> runs = List.copyOf(seededVerdicts);
    List<String> repos = List.copyOf(seededRepos);
    seededRequests.clear();
    seededVerdicts.clear();
    seededRepos.clear();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              if (!ids.isEmpty()) {
                // What the release states and the doors they record wrote about each request.
                eu.wohlben.qits.projects.entity.ReleaseRequestSource.delete("requestId in ?1", ids);
                eu.wohlben.qits.projects.entity.ReleaseRequestApproval.delete(
                    "requestId in ?1", ids);
                eu.wohlben.qits.projects.entity.ReleaseRequestAutomationWaiver.delete(
                    "requestId in ?1", ids);
                eu.wohlben.qits.projects.entity.ReleaseRequestUpstreamOverride.delete(
                    "requestId in ?1", ids);
                eu.wohlben.qits.projects.entity.ReleasePipelineRun.delete(
                    "releaseRequestId in ?1", ids);
                ReleaseRequest.delete("id in ?1", ids);
              }
              if (!runs.isEmpty()) CommitBuildStatus.delete("runId in ?1", runs);
              if (!repos.isEmpty()) {
                eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.delete(
                    "repoId in ?1", repos);
                CommitBuildStatus.delete("repoId in ?1", repos);
              }
            });
    ids.forEach(automationLedger::forget);
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /**
   * The state's slug: the name lower-cased, every run of non-alphanumeric characters replaced by
   * {@code -}. It names the state's directory under {@code golden-masters/}.
   */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the states ------------------------------------------------------------------------------

  /**
   * A project whose front desk's daemon is connected and keeps a desk command (qits-1572): a fake
   * daemon ({@code agenthost/FakeProjectDaemon}) dials this service's control socket as the project's
   * and answers {@code front-desk/prompt} with a delivered prompt and {@code front-desk/last-answer}
   * with an answer holding text — every request crossing the real tunnel, so what is recorded is
   * what the doors pass through. The daemon's own contract for the two routes is its repository's;
   * the bodies here are that contract's shape, fixed so the recording is stable.
   */
  private Setup aProjectWhoseFrontDeskIsRunning() {
    String token = token();
    Project project = project(token, A_PROJECT_WHOSE_FRONT_DESK_IS_RUNNING);
    frontDeskDaemon =
        eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.connect(
            vertx,
            tunnels,
            "localhost",
            httpServer.getPort(),
            project.id,
            seen -> {
              if (seen.uri().endsWith("/front-desk/prompt")) {
                return new eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.Reply(
                    200, FRONT_DESK_PROMPTED);
              }
              if (seen.uri().endsWith("/front-desk/last-answer")) {
                return new eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.Reply(
                    200, FRONT_DESK_LAST_ANSWER);
              }
              return new eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.Reply(
                  404, "{\"message\":\"No such endpoint\"}");
            });
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * A project whose named agent {@code ui-builder} is running (qits-2154): a fake daemon announcing
   * capability 4 (named agents) dials this service's control socket as the project's, lists the
   * agent, takes a prompt to it at once and answers its last answer; its desk keeps a command too,
   * so the listing's {@code desk} entry reads from the desk's own last answer. Every request crosses
   * the real tunnel. The bodies are the daemon's contract's shape (its state {@code a daemon whose
   * named agent is running}), fixed so the recording is stable. Params {@code projectId} and {@code
   * name} ({@code ui-builder}).
   */
  private Setup aProjectWhoseNamedAgentIsRunning() {
    String token = token();
    Project project = project(token, A_PROJECT_WHOSE_NAMED_AGENT_IS_RUNNING);
    frontDeskDaemon =
        eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.connect(
            vertx,
            tunnels,
            "localhost",
            httpServer.getPort(),
            project.id,
            eu.wohlben.qits.projects.agenthost.AgentDaemonRegistry.NAMED_AGENTS_CAPABILITY,
            seen -> {
              String uri = seen.uri();
              String body =
                  uri.endsWith("/named-agents")
                      ? NAMED_AGENTS_LISTED
                      : uri.endsWith("/named-agents/ui-builder/prompt")
                          ? NAMED_AGENT_PROMPTED
                          : uri.endsWith("/named-agents/ui-builder/last-answer")
                              ? NAMED_AGENT_LAST_ANSWER
                              : uri.endsWith("/front-desk/last-answer")
                                  ? FRONT_DESK_LAST_ANSWER
                                  : null;
              return body == null
                  ? new eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.Reply(
                      404, "{\"message\":\"No such endpoint\"}")
                  : new eu.wohlben.qits.projects.agenthost.FakeProjectDaemon.Reply(200, body);
            });
    return new Setup(params("projectId", project.id, "name", "ui-builder"), List.of(token));
  }

  /**
   * See {@link #A_PROJECT_WITH_A_PITCH}. The named agent's row is written straight to the table with
   * a token subject of its own (no idp mint), and the bearer is granted as that subject: a {@code
   * qits:agent} token with the project's {@code project} claim, which is all a named agent's token
   * is. The pitches are written through {@code Pitches}, as the doors write them, with fixed values
   * so every answer records the same; ids and instants are frozen.
   */
  private Setup aProjectWithAPitch() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_A_PITCH);
    String repoId =
        projectService
            .createRepository(project.id, null, "contract-app", RepositoryArchetype.FRONTEND)
            .repository()
            .id;
    String subject = "tok-ui-builder-" + token;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var agent = new eu.wohlben.qits.projects.entity.NamedAgent();
              agent.projectId = project.id;
              agent.name = eu.wohlben.qits.projects.control.NamedAgents.UI_BUILDER;
              agent.surface = eu.wohlben.qits.projects.control.AgentSurfaceDefaults.PROJECT_UI_BUILDER;
              agent.tokenSubject = subject;
              agent.createdAt = java.time.Instant.now();
              agent.persist();
            });
    bearers.grant(
        PITCH_AGENT_BEARER,
        subject,
        Map.of("project", project.id, "groups", List.of("qits:agent")),
        "qits:agent");
    var live =
        pitches.create(
            new eu.wohlben.qits.projects.control.Pitches.NewPitch(
                project.id,
                eu.wohlben.qits.projects.control.NamedAgents.UI_BUILDER,
                repoId,
                "/work",
                "work/board-desktop-light.html",
                "DATA",
                "DESKTOP",
                "LIGHT",
                "2026.1113.1",
                "A calmer board header",
                "The banner folds into the toolbar.",
                "<main><h1>Board</h1></main>",
                "First cut",
                subject));
    String pitchId = live.pitch().id.toString();
    pitches.addVersion(
        live.pitch().id, "<main><h1>Board</h1><nav>Filters</nav></main>", "Filters beside the title");
    var archived =
        pitches.create(
            new eu.wohlben.qits.projects.control.Pitches.NewPitch(
                project.id,
                eu.wohlben.qits.projects.control.NamedAgents.UI_BUILDER,
                repoId,
                "/work",
                "work/board-phone.html",
                "NO_DATA",
                "PHONE",
                null,
                "2026.1113.1",
                "An empty board that explains itself",
                null,
                "<main><p>Nothing yet</p></main>",
                null,
                subject));
    pitches.archive(archived.pitch().id);
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", repoId,
            "pitchId", pitchId,
            "archivedPitchId", archived.pitch().id.toString(),
            "authorization", PITCH_AGENT_BEARER),
        List.of(token));
  }

  /**
   * A project whose delivery desk was sent one desk trigger message and took it (qits-1612, epic
   * qits-1604): one DELIVERED window holding a {@code work-verified} line (a ticket of the project
   * moved to VERIFIED) and an {@code approval-needed} line (a release request waiting on the desk),
   * its message rendered by the shipped sources exactly as the sweep renders it at the close.
   * Written straight to the two tables rather than driven through the listener and the sweep: the
   * read is what is recorded, and every id and instant is fixed so it records the same each run.
   * The window's fixed id is deleted first (its lines go with it), so the state runs twice in one
   * database.
   */
  private Setup aProjectWhoseDeskReceivedATriggerMessage() {
    String token = token();
    Project project = project(token, A_PROJECT_WHOSE_DESK_RECEIVED_A_TRIGGER_MESSAGE);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.projects.entity.DeskTriggerWindow.delete("id", DESK_TRIGGER_WINDOW);
              var window = new eu.wohlben.qits.projects.entity.DeskTriggerWindow();
              window.id = DESK_TRIGGER_WINDOW;
              window.projectId = project.id;
              window.openedAt = DESK_TRIGGER_OPENED;
              window.closesAt = DESK_TRIGGER_OPENED.plusSeconds(15 * 60);
              window.closedAt = window.closesAt.plusSeconds(5);
              window.state = eu.wohlben.qits.projects.entity.DeskTriggerWindowState.DELIVERED;
              window.attempts = 1;
              window.lastAttemptAt = window.closedAt.plusSeconds(1);
              window.lastStatus = 200;
              window.acceptedAt = window.lastAttemptAt;
              window.commandId = "desk-command-1";
              var verified =
                  deskTriggerEvent(
                      "16040000-0000-4000-8000-000000000011",
                      workVerifiedSource.id(),
                      project.slug + "-1580",
                      "16040000-0000-4000-8000-000000000021",
                      "Desk triggers read door",
                      "tok-workspace-agent-contract",
                      "16040000-0000-4000-8000-000000000031",
                      null,
                      DESK_TRIGGER_OPENED);
              var approval =
                  deskTriggerEvent(
                      "16040000-0000-4000-8000-000000000012",
                      approvalNeededSource.id(),
                      "contract-service-rr-7",
                      "16040000-0000-4000-8000-000000000022",
                      "Release qits-1580; waits on manual-review: a person approves",
                      "fold 5eed5eed",
                      "16040000-0000-4000-8000-000000000032",
                      null,
                      DESK_TRIGGER_OPENED.plusSeconds(60));
              window.message =
                  eu.wohlben.qits.projects.desktriggers.DeskTriggerMessage.render(
                      project.slug,
                      // A fixed guide-hash (qits-1734): the real one moves with every edit to the
                      // guide's shipped text, which would churn this golden master for nothing.
                      "0000000000000000",
                      window,
                      Map.of(
                          workVerifiedSource,
                          List.of(
                              eu.wohlben.qits.projects.desktriggers.DeskTriggerEventRow.of(
                                  verified)),
                          approvalNeededSource,
                          List.of(
                              eu.wohlben.qits.projects.desktriggers.DeskTriggerEventRow.of(
                                  approval))));
              window.persist();
              verified.windowId = window.id;
              approval.windowId = window.id;
              verified.persist();
              approval.persist();
            });
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * qits-2039: a project whose delivery desk was addressed in a comment ({@code @desk}, qits-1660)
   * and took the message: one DELIVERED window holding one {@code desk-mentioned} line about a
   * seeded ticket, carrying the comment's id as {@code DeskMentionedSource.qualify} writes it, its
   * cause {@code comment <first 8>}. Seeded as {@link
   * #aProjectWhoseDeskReceivedATriggerMessage()} is, with ids and instants of its own; the comment
   * id is fixed rather than a real comment's, since the cause carries it unfrozen.
   */
  private Setup aProjectWhoseDeskWasAddressedInAComment() {
    String token = token();
    Project project = project(token, A_PROJECT_WHOSE_DESK_WAS_ADDRESSED_IN_A_COMMENT);
    String ticket = ticket(project, "Desk mentions carry their comment");
    String ticketQualifiedId = qualified(project, ticket);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.projects.entity.DeskTriggerWindow.delete("id", DESK_COMMENT_WINDOW);
              var window = new eu.wohlben.qits.projects.entity.DeskTriggerWindow();
              window.id = DESK_COMMENT_WINDOW;
              window.projectId = project.id;
              window.openedAt = DESK_TRIGGER_OPENED;
              window.closesAt = DESK_TRIGGER_OPENED.plusSeconds(15 * 60);
              window.closedAt = window.closesAt.plusSeconds(5);
              window.state = eu.wohlben.qits.projects.entity.DeskTriggerWindowState.DELIVERED;
              window.attempts = 1;
              window.lastAttemptAt = window.closedAt.plusSeconds(1);
              window.lastStatus = 200;
              window.acceptedAt = window.lastAttemptAt;
              window.commandId = "desk-command-1";
              var mentioned =
                  deskTriggerEvent(
                      "16600000-0000-4000-8000-000000000011",
                      deskMentionedSource.id(),
                      ticketQualifiedId,
                      ticket,
                      "Desk mentions carry their comment; from " + SEEDER,
                      "comment " + DESK_COMMENT_ID.substring(0, 8),
                      "16600000-0000-4000-8000-000000000031",
                      DESK_COMMENT_ID,
                      DESK_TRIGGER_OPENED);
              window.message =
                  eu.wohlben.qits.projects.desktriggers.DeskTriggerMessage.render(
                      project.slug,
                      // A fixed guide-hash, as the trigger state's (qits-1734).
                      "0000000000000000",
                      window,
                      Map.of(
                          deskMentionedSource,
                          List.of(
                              eu.wohlben.qits.projects.desktriggers.DeskTriggerEventRow.of(
                                  mentioned))));
              window.persist();
              mentioned.windowId = window.id;
              mentioned.persist();
            });
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * qits-2039: one OPEN ISSUE (qits-1819), filed through the work service as the desk files one,
   * alone in its project. {@code qualifiedId} names it.
   */
  private Setup aProjectWithAnOpenIssue() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_AN_OPEN_ISSUE);
    String issue =
        work.create(
                Archetype.ISSUE,
                project.id,
                EntityWrite.epic(
                    "Lift the runner lease",
                    "The CI runner's lease on target one is stuck; a person lifts it."),
                SEEDER)
            .entity()
            .id;
    return new Setup(
        params("projectId", project.id, "qualifiedId", qualified(project, issue)),
        List.of(token));
  }

  /**
   * qits-2538: one REPORTED BUG ticket, filed through the work service, naming {@link
   * #AN_ERROR_ISSUE} as the error issue it was made from. {@code qualifiedId} names it.
   */
  private Setup aTicketMadeFromAnErrorIssue() {
    String token = token();
    Project project = project(token, A_TICKET_MADE_FROM_AN_ERROR_ISSUE);
    String ticket =
        work.create(
                Archetype.TICKET,
                project.id,
                EntityWrite.ticket(
                        "Export answers 500 for an empty quarter",
                        "The CSV export answers 500 when the range holds no invoice.",
                        null,
                        "BUG",
                        null)
                    .withErrorIssue(AN_ERROR_ISSUE, false),
                SEEDER)
            .entity()
            .id;
    return new Setup(
        params(
            "projectId",
            project.id,
            "qualifiedId",
            qualified(project, ticket),
            "errorIssue",
            AN_ERROR_ISSUE),
        List.of(token));
  }

  /**
   * qits-2039: {@code ideaId} is enabled by {@code enablerIdeaId}, which was archived after the
   * link was made, so the read of {@code ideaId} answers an archived {@code enabledByIdea}.
   */
  private Setup anIdeaEnabledByAnotherIdea() {
    String token = token();
    Project project = project(token, AN_IDEA_ENABLED_BY_ANOTHER_IDEA);
    String enabler =
        ideas.create(project.id, "Faster builds", "Cache the dependencies.", null, SEEDER).id;
    String idea = ideas.create(project.id, "Share the build cache", null, enabler, SEEDER).id;
    ideas.archive(enabler, "The cache epic covers it.", SEEDER);
    return new Setup(
        params("enablerIdeaId", enabler, "ideaId", idea, "projectId", project.id),
        List.of(token));
  }

  /**
   * A branch the delivery ledger holds RELEASED (qits-1720): {@code ticket/qits-9001} in a project's
   * {@code qits-demo-service}, released as {@code 2026.1028.123714} by {@code
   * qits-demo-service-rr-3} — what {@code qits wait} and {@code qits release-request delivery} read
   * back by branch. The project and the repository are real rows; the ledger row is written
   * straight to {@code branch_delivery}, as {@code control/BranchDeliveries} writes it at the
   * release, with its fold, version and instant fixed so it records the same each run. The branch
   * name is fixed too, and a branch read without {@code project} must find it in one project only,
   * so every row of it a previous run left is deleted first.
   */
  private Setup branchTicketQits9001IsReleasedInQitsDemoService() {
    String token = token();
    Project project = project(token, BRANCH_TICKET_QITS_9001_IS_RELEASED_IN_QITS_DEMO_SERVICE);
    String repoId = UUID.randomUUID().toString();
    String requestId = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.projects.entity.BranchDelivery.delete("branch", RELEASED_BRANCH);
              Project owner = Project.findById(project.id);
              Repository repository = new Repository();
              repository.id = repoId;
              repository.project = owner;
              repository.mainBranch = "main";
              repository.archetype = eu.wohlben.qits.projects.entity.RepositoryArchetype.SERVICE;
              repository.persist();
              var alias = new eu.wohlben.qits.projects.entity.RepositoryName();
              alias.project = owner;
              alias.repository = repository;
              alias.name = RELEASED_BRANCH_REPOSITORY;
              alias.persist();
              var row = new eu.wohlben.qits.projects.entity.BranchDelivery();
              row.projectId = project.id;
              row.repoId = repoId;
              row.repoName = RELEASED_BRANCH_REPOSITORY;
              row.branch = RELEASED_BRANCH;
              row.step = "RELEASED";
              row.requestId = requestId;
              row.qualifiedId = RELEASED_BRANCH_REPOSITORY + "-rr-3";
              row.foldSha = SCRIPTED_FOLD;
              row.version = "2026.1028.123714";
              row.changedAt = SEEDED_AT;
              row.persist();
            });
    return new Setup(
        params("projectId", project.id, "repoId", repoId, "requestId", requestId),
        List.of(token));
  }

  /**
   * The wrapper-closings read (qits-1873): a project whose wrapper (the {@code <slug>-<slug>} it
   * was created with, archetype PROJECT) carries one VERIFIED ticket per verdict, in ticket order — {@code -1} with no
   * ledger row (NO_REQUEST), {@code -2} JOINED on a PENDING request not folded yet (IN_FLIGHT,
   * approval NOT_REQUIRED), {@code -3} LIVE on a FINALIZED request at {@code 2026.1105.120000}
   * (CLOSING), {@code -4} WITHDRAWN with its request withdrawn as the empty wrapper (CLOSING) and
   * {@code -5} WITHDRAWN on a request a person withdrew (UNPROVEN) — and a sixth ticket, REFINED,
   * which the read leaves out. The requests are seeded rows at fixed minutes in the fresh wrapper,
   * so they are its {@code -rr-1} to {@code -rr-4}; the ledger rows are written straight to
   * {@code branch_delivery} as {@code BranchDeliveries} writes them, at a fixed instant. No git is
   * read and no ending is told, so nothing moves a ticket to DONE. Its work ({@code listProjectWork})
   * and the IN_FLIGHT ticket ({@code getWork}, param {@code qualifiedId}) are recorded too, so a
   * consumer draws its Acceptance view and a ticket page from the same tickets the closings name.
   */
  private Setup aProjectWithVerifiedTicketsInEveryWrapperVerdict() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_VERIFIED_TICKETS_IN_EVERY_WRAPPER_VERDICT);
    // The wrapper the project was created with, <slug>-<slug>: the project's one PROJECT repository.
    String wrapperId = projectService.findWrapper(project.id).orElseThrow().id;
    String wrapperName = project.slug + "-" + project.slug;
    seededRepos.add(wrapperId);
    List<String> tickets = new ArrayList<>();
    for (String title :
        List.of(
            "Nothing asked for yet",
            "Riding a pending wrapper request",
            "Live with its wrapper release",
            "Withdrawn as the empty wrapper",
            "Withdrawn by a person")) {
      String ticket = ticket(project, title);
      walk(Archetype.TICKET, ticket, EntityStatus.VERIFIED);
      tickets.add(qualified(project, ticket));
    }
    String refined = ticket(project, "Not verified yet");
    walk(Archetype.TICKET, refined, EntityStatus.REFINED);
    String pending =
        releaseRow(
            project, wrapperId, wrapperName, "Release the pending ticket", State.PENDING, 1,
            null, row -> {});
    String finalized =
        releaseRow(
            project, wrapperId, wrapperName, "Release the live ticket", State.FINALIZED, 2,
            madeUpSha(2), row -> row.version = "2026.1105.120000");
    String empty =
        releaseRow(
            project, wrapperId, wrapperName, "Release the empty wrapper", State.WITHDRAWN, 3,
            madeUpSha(3),
            row -> row.detail = eu.wohlben.qits.projects.control.ReleaseRequests.EMPTY_WRAPPER_WITHDRAWN);
    String withdrawn =
        releaseRow(
            project, wrapperId, wrapperName, "Release the withdrawn ticket", State.WITHDRAWN,
            4, madeUpSha(4), row -> row.detail = "Withdrawn by " + SEEDER);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              closingRow(
                  project, wrapperId, wrapperName, tickets.get(1), "JOINED", pending, null, null);
              closingRow(
                  project, wrapperId, wrapperName, tickets.get(2), "LIVE", finalized,
                  madeUpSha(2), "2026.1105.120000");
              closingRow(
                  project, wrapperId, wrapperName, tickets.get(3), "WITHDRAWN", empty,
                  madeUpSha(3), null);
              closingRow(
                  project, wrapperId, wrapperName, tickets.get(4), "WITHDRAWN", withdrawn,
                  madeUpSha(4), null);
            });
    // qualifiedId: the IN_FLIGHT ticket, the one a consumer's ticket page reads (getWork).
    return new Setup(
        params("projectId", project.id, "qualifiedId", tickets.get(1)), List.of(token));
  }

  /** One wrapper ledger row of the closings state, in the caller's transaction. */
  private static void closingRow(
      Project project,
      String wrapperId,
      String wrapperName,
      String ticket,
      String step,
      String requestId,
      String foldSha,
      String version) {
    var row = new eu.wohlben.qits.projects.entity.BranchDelivery();
    row.projectId = project.id;
    row.repoId = wrapperId;
    row.repoName = wrapperName;
    row.branch = "ticket/" + ticket;
    row.step = step;
    row.requestId = requestId;
    row.qualifiedId = ReleaseRequest.<ReleaseRequest>findById(requestId).qualifiedId;
    row.foldSha = foldSha;
    row.version = version;
    row.changedAt = SEEDED_AT;
    row.persist();
  }

  /** One line of the trigger state's window, admitted when it occurred. */
  private static eu.wohlben.qits.projects.entity.DeskTriggerEvent deskTriggerEvent(
      String id,
      String source,
      String itemRef,
      String itemId,
      String label,
      String cause,
      String eventId,
      String commentId,
      Instant at) {
    var event = new eu.wohlben.qits.projects.entity.DeskTriggerEvent();
    event.id = UUID.fromString(id);
    event.source = source;
    event.itemRef = itemRef;
    event.itemId = itemId;
    event.label = label;
    event.cause = cause;
    event.eventId = UUID.fromString(eventId);
    event.commentId = commentId;
    event.occurredAt = at;
    event.admittedAt = at;
    return event;
  }

  private Setup aProjectExists() {
    String token = token();
    Project project = project(token, A_PROJECT_EXISTS);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * Two projects, {@code qits} ({@code projectId}) and {@code telemetry} ({@code secondProjectId}),
   * for a picker that shows more than one. The first holds two repositories in the {@code qits-ci}
   * component and three work items (a REFINED epic and ticket, a REPORTED ticket), so its
   * per-project reads have something to count; the second holds nothing. Slugs are {@code
   * <name>-<token>}, as every seeded slug carries a token.
   */
  private Setup twoProjectsExist() {
    String first = token();
    String second = token();
    Project qits = project("qits", "qits-" + first, TWO_PROJECTS_EXIST);
    Project telemetry = project("telemetry", "telemetry-" + second, TWO_PROJECTS_EXIST);
    projectService.createRepository(qits.id, null, "qits-ci-service", RepositoryArchetype.SERVICE, "qits-ci");
    projectService.createRepository(qits.id, null, "qits-ci-frontend", RepositoryArchetype.FRONTEND, "qits-ci");
    String epic = create(Archetype.EPIC, qits, EntityWrite.epic("Unified SPA", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String ticket = ticket(qits, "Picker shows every project");
    ticket(qits, "Cards load their lines lazily");
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.TICKET, ticket, "REFINED", SEEDER);
    return new Setup(
        params("projectId", qits.id, "secondProjectId", telemetry.id), List.of(first, second));
  }

  /**
   * Seeds nothing. A pact verification runs it after {@code PlatformStateReset} has emptied the
   * projects tables, so the list is empty there; the recorder filters the list to the state's own
   * entries, of which there are none.
   */
  private Setup noProjectsExist() {
    return new Setup(params(), List.of());
  }

  /** Every guide part at its shipped text, whatever a test stored before. */
  private Setup theDevelopmentGuideShips() {
    for (String key : eu.wohlben.qits.projects.control.DevelopmentGuideDefaults.KEYS) {
      surfaceConfigurations.save(
          key, eu.wohlben.qits.projects.control.AgentSurfaceDefaults.shippedDefault(key), null);
    }
    return new Setup(params(), List.of());
  }

  /** One component repository: the listing holds it and the project's wrapper. */
  private Setup aProjectWithOneRepository() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_ONE_REPOSITORY);
    projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * Three blank component repositories on the (fake) git host, each added to the wrapper by the
   * same create flow the REST door runs — so the listing's {@code wrapper} view is read off a real
   * {@code .gitmodules}.
   */
  private Setup aProjectWith3Repositories() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_3_REPOSITORIES);
    for (String name : THREE_REPOSITORIES) {
      projectService.createRepository(project.id, null, name, statedArchetype(name));
    }
    return new Setup(params("projectId", project.id), List.of(token));
  }

  private Setup aRepositoryExists() {
    String token = token();
    Project project = project(token, A_REPOSITORY_EXISTS);
    var created = projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE);
    // The pull, push and sync doors start a git walk in the background: cleanUp waits it out.
    settleRepos.add(created.repository().id);
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", created.repository().id,
            "repoName", "contract-service"),
        List.of(token));
  }

  /**
   * Five work items: three REFINED (an epic and two tickets), one ticket still REPORTED and one
   * DONE, so a status filter has something to leave out on both sides. Created and moved through
   * the service layer in a fixed order, so their numbers are fixed too.
   */
  private Setup aProjectWithRefinedWork() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_REFINED_WORK);
    String epic = create(Archetype.EPIC, project, EntityWrite.epic("Refined epic", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String first = ticket(project, "Refined ticket");
    String second = ticket(project, "Second refined ticket");
    ticket(project, "Reported ticket");
    String done = ticket(project, "Done ticket");
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.TICKET, first, "REFINED", SEEDER);
    work.transition(Archetype.TICKET, second, "REFINED", SEEDER);
    walk(Archetype.TICKET, done, EntityStatus.DONE);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * A REFINED epic and a REPORTED ticket, named by qualified id, plus a qualified id of the same
   * project naming nothing (qits-1897): the briefs read answers the two in the order they are named
   * and leaves the third out. {@code ticketQualifiedId} and {@code epicQualifiedId} name the two,
   * {@code unknownQualifiedId} the miss.
   */
  private Setup aProjectWithWorkToBrief() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_WORK_TO_BRIEF);
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Brief the work items a page references", "Seeded work.")
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    String ticket = ticket(project, "Show a referenced item's status beside its link");
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    return new Setup(
        params(
            "projectId",
            project.id,
            "epicQualifiedId",
            qualified(project, epic),
            "ticketQualifiedId",
            qualified(project, ticket),
            "unknownQualifiedId",
            eu.wohlben.qits.projects.api.QualifiedEntityIds.render(project.slug, 999)),
        List.of(token));
  }

  /**
   * One ticket that two others were dropped in favour of (outcome SUPERSEDED, {@code supersededBy}
   * naming it), and one ticket dropped as OBSOLETE that names nothing: the work list filtered by
   * {@code supersededBy} answers the two (the CLI's "what did this replace", qits-1149). {@code
   * entityId} is the successor's qualified id.
   */
  private Setup anItemThatOtherItemsNameAsTheirSupersededBy() {
    String token = token();
    Project project = project(token, AN_ITEM_THAT_OTHER_ITEMS_NAME_AS_THEIR_SUPERSEDED_BY);
    String successor = ticket(project, "Retry the deploy when the database refuses connections");
    for (String title :
        List.of("Deploys fail on a refused connection", "Retry the migration on boot")) {
      String replaced = ticket(project, title);
      work.transition(
          Archetype.TICKET,
          replaced,
          "DROPPED",
          Mover.person(SEEDER),
          DropOutcome.of(WorkOutcome.SUPERSEDED, successor));
    }
    String obsolete = ticket(project, "Document the old deploy script");
    work.transition(
        Archetype.TICKET,
        obsolete,
        "DROPPED",
        Mover.person(SEEDER),
        DropOutcome.of(WorkOutcome.OBSOLETE, null));
    return new Setup(
        params("projectId", project.id, "entityId", qualified(project, successor)),
        List.of(token));
  }

  /** A project and nothing in it: every work list answers empty. */
  /**
   * One epic and one ticket in each status, READY_FOR_DEV, IMPLEMENTING, VERIFYING and DROPPED
   * included: the Work
   * page's board, backlog and archive all have something to show. Each item is moved through the
   * lifecycle to its status, through IMPLEMENTING and VERIFYING wherever its path passes them
   * (qits-749). Plus one scheduled (READY_FOR_DEV) epic whose
   * one feature holds a task marked implementing and not implemented, so a feature and a task in
   * the IMPLEMENTING column are on the record too.
   */
  private Setup aProjectWithWorkInEveryStatus() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_WORK_IN_EVERY_STATUS);
    Map<String, List<String>> paths = new LinkedHashMap<>();
    paths.put("Reported", List.of());
    paths.put("Refined", List.of("REFINED"));
    paths.put("Ready for dev", List.of("REFINED", "READY_FOR_DEV"));
    paths.put("Implementing", List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTING"));
    paths.put("Implemented", List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTING", "IMPLEMENTED"));
    paths.put("Verifying", List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTING", "IMPLEMENTED", "VERIFYING"));
    paths.put(
        "Verified", List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTING", "IMPLEMENTED", "VERIFYING", "VERIFIED"));
    paths.put(
        "Done",
        List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTING", "IMPLEMENTED", "VERIFYING", "VERIFIED", "DONE"));
    paths.put("Dropped", List.of("DROPPED"));
    for (Map.Entry<String, List<String>> path : paths.entrySet()) {
      String epic =
          create(Archetype.EPIC, project, EntityWrite.epic(path.getKey() + " epic", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
      String ticket = ticket(project, path.getKey() + " ticket");
      for (String status : path.getValue()) {
        // A drop says why (qits-248): the archive's items went away by themselves.
        DropOutcome drop =
            "DROPPED".equals(status)
                ? DropOutcome.of(WorkOutcome.OBSOLETE, null)
                : DropOutcome.NONE;
        work.transition(Archetype.EPIC, epic, status, Mover.person(SEEDER), drop);
        work.transition(Archetype.TICKET, ticket, status, Mover.person(SEEDER), drop);
      }
    }
    String repositoryId = repository(project, "contract-service");
    String started =
        create(Archetype.EPIC, project, EntityWrite.epic("Started epic", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String feature =
        node(Archetype.FEATURE, started, EntityWrite.feature("Started feature", "Seeded."));
    String task =
        node(Archetype.TASK, feature, EntityWrite.task(repositoryId, "Started task", "Seeded."));
    work.transition(Archetype.EPIC, started, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, started, "READY_FOR_DEV", Mover.person(SEEDER));
    // The tool's own path: stamps the task and its feature, and moves the epic to IMPLEMENTING.
    work.markImplementing(task, SEEDER);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * A READY_FOR_DEV epic (refined and scheduled, so its markers move — qits-887) with two features:
   * one implemented (one of its two tasks implemented too), one
   * not (with one open task). The implemented feature runs ahead of its epic, so the epic's lane on
   * a board spans two columns, and so does the feature's. Children are created while the epic is still REPORTED, as the domain demands.
   * {@code qualifiedId} names the open feature (READY_FOR_DEV with its epic), whose page the landing
   * app renders (qits-2095).
   */
  private Setup anEpicWithFeaturesAndTasks() {
    String token = token();
    Project project = project(token, AN_EPIC_WITH_FEATURES_AND_TASKS);
    String repositoryId = repository(project, "contract-service");
    String epic = create(Archetype.EPIC, project, EntityWrite.epic("Nested epic", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String done = node(Archetype.FEATURE, epic, EntityWrite.feature("Shipped feature", "Seeded."));
    String shippedTask =
        node(Archetype.TASK, done, EntityWrite.task(repositoryId, "First shipped task", "Seeded."));
    node(Archetype.TASK, done, EntityWrite.task(repositoryId, "Second shipped task", "Seeded."));
    String open = node(Archetype.FEATURE, epic, EntityWrite.feature("Open feature", "Seeded."));
    node(Archetype.TASK, open, EntityWrite.task(repositoryId, "Open task", "Seeded."));
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    implemented(shippedTask);
    implemented(done);
    return new Setup(
        params("projectId", project.id, "qualifiedId", qualified(project, open)),
        List.of(token));
  }

  /**
   * <b>One epic whose tasks stand in every status</b> (qits-763): a feature and a task hold the one
   * lifecycle of their own, so a board draws each task in its own column rather than its epic's. One
   * feature with nine tasks, one per word, each brought there the way the platform moves one:
   * created while the epic is REPORTED, carried to REFINED by the epic's freeze and to READY_FOR_DEV
   * by its scheduling (qits-887), then — the REPORTED one moved back by its own door before the
   * scheduling, the IMPLEMENTING one through {@code mark_task_implementing} (which also moves its
   * feature and the epic to IMPLEMENTING), the REFINED one moved back by its own door once the epic
   * is under way, the IMPLEMENTED one through its marker, the three beyond through their marker and
   * then their own moves, and the DROPPED one dropped. The epic stays IMPLEMENTING: verifying three of its tasks moved nothing above them.
   */
  private Setup anEpicWithTasksInEveryStatus() {
    String token = token();
    Project project = project(token, AN_EPIC_WITH_TASKS_IN_EVERY_STATUS);
    String repositoryId = repository(project, "contract-service");
    String epic =
        create(Archetype.EPIC, project, EntityWrite.epic("Epic in flight", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String feature =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Feature in flight", "Seeded."));
    Map<EntityStatus, String> tasks = new LinkedHashMap<>();
    for (EntityStatus status : EntityStateMachine.states()) {
      String title = status.name().charAt(0) + status.name().substring(1).toLowerCase(Locale.ROOT);
      tasks.put(
          status,
          node(
              Archetype.TASK,
              feature,
              EntityWrite.task(repositoryId, title + " task", "Seeded.")));
    }
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.TASK, tasks.get(EntityStatus.REPORTED), "REPORTED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    work.markImplementing(tasks.get(EntityStatus.IMPLEMENTING), SEEDER);
    work.transition(Archetype.TASK, tasks.get(EntityStatus.REFINED), "REFINED", SEEDER);
    for (EntityStatus status :
        List.of(
            EntityStatus.IMPLEMENTED,
            EntityStatus.VERIFYING,
            EntityStatus.VERIFIED,
            EntityStatus.DONE)) {
      String task = tasks.get(status);
      implemented(task);
      walk(Archetype.TASK, task, status);
    }
    work.transition(
        Archetype.TASK,
        tasks.get(EntityStatus.DROPPED),
        "DROPPED",
        SEEDER,
        DropOutcome.of(WorkOutcome.WONT_DO, null));
    return new Setup(params("epicId", epic, "projectId", project.id), List.of(token));
  }

  /**
   * <b>An IMPLEMENTING epic with a feature whose tasks are all VERIFIED</b>: a board draws that
   * feature's row with empty lanes. A second feature keeps one REFINED task (moved back by its own
   * door once the epic is under way) and one IMPLEMENTING task, for contrast. The epic is scheduled
   * (READY_FOR_DEV, which carries its pieces), and the IMPLEMENTING task moves it to IMPLEMENTING;
   * each verified task gets its marker and then its own moves, which move nothing above it.
   *
   * <p>The feature keeps its own status: READY_FOR_DEV, titled "Feature pending verification". For
   * {@link #AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED} it is titled "Verified
   * feature" and, after its tasks, gets its own marker and moves to VERIFIED too.
   */
  private Setup anEpicWithAFeatureWhoseTasksAreAllVerified(String state) {
    boolean featureVerified =
        state.equals(AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED);
    String token = token();
    Project project = project(token, state);
    String repositoryId = repository(project, "contract-service");
    String epic =
        create(Archetype.EPIC, project, EntityWrite.epic("Epic in flight", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String verified =
        node(
            Archetype.FEATURE,
            epic,
            EntityWrite.feature(
                featureVerified ? "Verified feature" : "Feature pending verification",
                "Seeded."));
    List<String> verifiedTasks = new ArrayList<>();
    for (String ordinal : List.of("First", "Second", "Third")) {
      verifiedTasks.add(
          node(
              Archetype.TASK,
              verified,
              EntityWrite.task(repositoryId, ordinal + " verified task", "Seeded.")));
    }
    String open =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Open feature", "Seeded."));
    String refinedTask =
        node(Archetype.TASK, open, EntityWrite.task(repositoryId, "Refined task", "Seeded."));
    String started =
        node(
            Archetype.TASK,
            open,
            EntityWrite.task(repositoryId, "Implementing task", "Seeded."));
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    work.markImplementing(started, SEEDER);
    work.transition(Archetype.TASK, refinedTask, "REFINED", SEEDER);
    for (String task : verifiedTasks) {
      implemented(task);
      walk(Archetype.TASK, task, EntityStatus.VERIFIED);
    }
    if (featureVerified) {
      implemented(verified);
      walk(Archetype.FEATURE, verified, EntityStatus.VERIFIED);
    }
    return new Setup(params("epicId", epic, "projectId", project.id), List.of(token));
  }

  /**
   * <b>An IMPLEMENTING epic with features in mixed statuses</b>: a VERIFIED feature with one
   * VERIFIED task, an IMPLEMENTED feature with one VERIFIED task, a REFINED feature with one REFINED
   * task, and an IMPLEMENTING feature with one IMPLEMENTING and one VERIFYING task. Each feature is
   * moved on its own: task moves move nothing above them, except the first IMPLEMENTING task, which
   * moves its feature and the epic to IMPLEMENTING.
   */
  private Setup anImplementingEpicWithFeaturesInMixedStatuses() {
    String token = token();
    Project project = project(token, AN_IMPLEMENTING_EPIC_WITH_FEATURES_IN_MIXED_STATUSES);
    String repositoryId = repository(project, "contract-service");
    String epic = epicWithFeaturesInMixedStatuses(project, repositoryId);
    return new Setup(params("epicId", epic, "projectId", project.id), List.of(token));
  }

  /**
   * Seeds the IMPLEMENTING epic of {@link #AN_IMPLEMENTING_EPIC_WITH_FEATURES_IN_MIXED_STATUSES}
   * in {@code project} and returns its id.
   */
  private String epicWithFeaturesInMixedStatuses(Project project, String repositoryId) {
    String epic =
        create(
            Archetype.EPIC, project, EntityWrite.epic("Epic with mixed features", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String verifiedFeature =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Verified feature", "Seeded."));
    String verifiedTask =
        node(
            Archetype.TASK,
            verifiedFeature,
            EntityWrite.task(repositoryId, "Verified task", "Seeded."));
    String implementedFeature =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Implemented feature", "Seeded."));
    String taskOfImplemented =
        node(
            Archetype.TASK,
            implementedFeature,
            EntityWrite.task(
                repositoryId, "Verified task of an implemented feature", "Seeded."));
    String refinedFeature =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Refined feature", "Seeded."));
    String refinedTask =
        node(
            Archetype.TASK,
            refinedFeature,
            EntityWrite.task(repositoryId, "Refined task", "Seeded."));
    String implementingFeature =
        node(
            Archetype.FEATURE, epic, EntityWrite.feature("Implementing feature", "Seeded."));
    String implementingTask =
        node(
            Archetype.TASK,
            implementingFeature,
            EntityWrite.task(repositoryId, "Implementing task", "Seeded."));
    String verifyingTask =
        node(
            Archetype.TASK,
            implementingFeature,
            EntityWrite.task(repositoryId, "Verifying task", "Seeded."));
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    work.markImplementing(implementingTask, SEEDER);
    // The epic's scheduling carried every piece to READY_FOR_DEV (qits-887); the REFINED pair is
    // moved back by its own doors once the epic is under way.
    work.transition(Archetype.TASK, refinedTask, "REFINED", SEEDER);
    work.transition(Archetype.FEATURE, refinedFeature, "REFINED", SEEDER);
    for (String task : List.of(verifiedTask, taskOfImplemented)) {
      implemented(task);
      walk(Archetype.TASK, task, EntityStatus.VERIFIED);
    }
    implemented(verifyingTask);
    walk(Archetype.TASK, verifyingTask, EntityStatus.VERIFYING);
    implemented(verifiedFeature);
    walk(Archetype.FEATURE, verifiedFeature, EntityStatus.VERIFIED);
    implemented(implementedFeature);
    walk(Archetype.FEATURE, implementedFeature, EntityStatus.IMPLEMENTED);
    return epic;
  }

  /**
   * Seeds an epic with one feature and its tasks, each moved to {@code target} along the walk:
   * the epic is made REFINED and scheduled (READY_FOR_DEV), then the tasks, then the feature, then
   * the epic itself are moved.
   */
  private String epicWithEverything(
      Project project, String repositoryId, String title, String prefix, EntityStatus target) {
    String epic = create(Archetype.EPIC, project, EntityWrite.epic(title, "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String feature =
        node(Archetype.FEATURE, epic, EntityWrite.feature(prefix + " feature", "Seeded."));
    List<String> tasks = new ArrayList<>();
    for (String ordinal : List.of("First", "Second")) {
      tasks.add(
          node(
              Archetype.TASK,
              feature,
              EntityWrite.task(
                  repositoryId,
                  ordinal + " " + prefix.toLowerCase() + " task",
                  "Seeded.")));
    }
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    for (String task : tasks) {
      implemented(task);
      walk(Archetype.TASK, task, target);
    }
    implemented(feature);
    walk(Archetype.FEATURE, feature, target);
    walk(Archetype.EPIC, epic, target);
    return epic;
  }

  /**
   * A VERIFIED epic with one feature and one task, ready to be moved to DONE. The task and the
   * feature are verified before the epic is (qits-2267: {@code CHILDREN_VERIFIED}).
   */
  private Setup aVerifiedEpic() {
    String token = token();
    Project project = project(token, A_VERIFIED_EPIC);
    String repositoryId = repository(project, "contract-service");
    String epic = create(Archetype.EPIC, project, EntityWrite.epic("Verified epic", "Seeded.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String feature = node(Archetype.FEATURE, epic, EntityWrite.feature("A feature", "Seeded."));
    String task =
        node(Archetype.TASK, feature, EntityWrite.task(repositoryId, "A task", "Seeded."));
    walk(Archetype.EPIC, epic, EntityStatus.IMPLEMENTED);
    walk(Archetype.TASK, task, EntityStatus.VERIFIED);
    walk(Archetype.FEATURE, feature, EntityStatus.VERIFIED);
    walk(Archetype.EPIC, epic, EntityStatus.VERIFIED);
    return new Setup(
        params("epicId", epic, "projectId", project.id, "qualifiedId", qualified(project, epic)),
        List.of(token));
  }

  private static Map<String, EntityStatus> ticketsInStatus() {
    Map<String, EntityStatus> out = new LinkedHashMap<>();
    out.put(A_REPORTED_TICKET, EntityStatus.REPORTED);
    out.put(A_REFINED_TICKET, EntityStatus.REFINED);
    out.put(A_READY_FOR_DEV_TICKET, EntityStatus.READY_FOR_DEV);
    out.put(AN_IMPLEMENTING_TICKET, EntityStatus.IMPLEMENTING);
    out.put(AN_IMPLEMENTED_TICKET, EntityStatus.IMPLEMENTED);
    out.put(A_VERIFYING_TICKET, EntityStatus.VERIFYING);
    out.put(A_VERIFIED_TICKET, EntityStatus.VERIFIED);
    out.put(A_DROPPED_TICKET, EntityStatus.DROPPED);
    return Collections.unmodifiableMap(out);
  }

  private static Map<String, EntityStatus> epicsInStatus() {
    Map<String, EntityStatus> out = new LinkedHashMap<>();
    out.put(A_REPORTED_EPIC, EntityStatus.REPORTED);
    out.put(A_REFINED_EPIC, EntityStatus.REFINED);
    out.put(A_READY_FOR_DEV_EPIC, EntityStatus.READY_FOR_DEV);
    out.put(AN_IMPLEMENTING_EPIC, EntityStatus.IMPLEMENTING);
    out.put(AN_IMPLEMENTED_EPIC, EntityStatus.IMPLEMENTED);
    out.put(A_VERIFYING_EPIC, EntityStatus.VERIFYING);
    out.put(A_VERIFIED_EPIC, EntityStatus.VERIFIED);
    out.put(A_DROPPED_EPIC, EntityStatus.DROPPED);
    return Collections.unmodifiableMap(out);
  }

  /** The registry is the model itself and needs no seed. */
  private static Setup theArchetypeRegistry() {
    return new Setup(params(), List.of());
  }

  /**
   * A BUG ticket in {@code status}, walked there one step at a time (DROPPED: dropped while
   * REPORTED). It carries an impetus, a description and, from IMPLEMENTED on, the implementer's
   * comment — the shape of a real ticket's page. The dispatch ports are reset, so a dispatch press
   * answers the recording port's default and starts no agent.
   */
  private Setup aTicketIn(String state, EntityStatus status) {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, state);
    String ticket =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                "Database runs out of connection slots during deploys",
                "A new container fails its migration at boot: the database refuses the connection.",
                "Raise the database's connection limit, so two pools fit during a rolling deploy."
                    + " Verify by deploying again.",
                "BUG",
                null).withAcceptanceCriteria(TestCriteria.CRITERIA));
    moveTo(Archetype.TICKET, ticket, status);
    if (status != EntityStatus.DROPPED
        && EntityStateMachine.isAtOrPast(status, EntityStatus.IMPLEMENTED)) {
      comments.addComment(ticket, "Released and deployed. The connection limit is now 300.", SEEDER);
    }
    return new Setup(
        params(
            "projectId", project.id, "qualifiedId", qualified(project, ticket), "ticketId", ticket),
        List.of(token));
  }

  /** An epic with no children in {@code status}, walked there as {@link #aTicketIn} is. */
  private Setup anEpicIn(String state, EntityStatus status) {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, state);
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Work item actions", "Seeded work: the page's moves and dispatches.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    moveTo(Archetype.EPIC, epic, status);
    return new Setup(
        params("epicId", epic, "projectId", project.id, "qualifiedId", qualified(project, epic)),
        List.of(token));
  }

  private void moveTo(Archetype archetype, String id, EntityStatus status) {
    if (status == EntityStatus.DROPPED) {
      // Decided against (qits-248): the outcome the work page's Drop most often records.
      work.transition(
          archetype,
          id,
          status.name(),
          Mover.person(SEEDER),
          DropOutcome.of(WorkOutcome.WONT_DO, null));
    } else {
      walk(archetype, id, status);
    }
  }

  private void resetDispatchPorts() {
    if (dispatches.isResolvable()) {
      dispatches.get().reset();
    }
    if (turns.isResolvable()) {
      turns.get().reset();
    }
  }

  /**
   * {@link #A_PROJECT_WHOSE_WORK_HAS_WORKSPACES}: three REPORTED rows and the agents qits-workspaces
   * would name on two of them, scripted on the test suite's dispatch port. Fixed agent ids and row
   * ids, so only the work entities' UUIDs vary from run to run.
   */
  private Setup aProjectWhoseWorkHasWorkspaces() {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, A_PROJECT_WHOSE_WORK_HAS_WORKSPACES);
    String ticket = ticket(project, "Checkout times out under load");
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Invoice exports", "Seeded work.")
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    String idle = ticket(project, "Search forgets the last filter");
    if (dispatches.isResolvable()) {
      agentsTouched = true;
      dispatches
          .get()
          .willFind(
              eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentDispatch.active(
                  "agent-41", 41L, "repo-1", ticket, "ticket/" + qualified(project, ticket)),
              eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentDispatch.inState(
                  "agent-40",
                  40L,
                  "repo-1",
                  ticket,
                  "ticket/" + qualified(project, ticket),
                  "OBSOLETE",
                  Instant.parse("2026-01-01T00:00:00Z")),
              eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentDispatch.active(
                  "agent-42", 42L, "repo-1", epic, "epic/" + qualified(project, epic)));
    }
    return new Setup(
        params(
            "projectId", project.id,
            "ticketId", ticket,
            "epicId", epic,
            "idleTicketId", idle,
            "ticketQualifiedId", qualified(project, ticket),
            "epicQualifiedId", qualified(project, epic)),
        List.of(token));
  }

  /** {@link #THREE_REPORTED_TICKETS}: the ranked first ticket is the anchor, the last the mover. */
  private Setup threeReportedTickets() {
    String token = token();
    Project project = project(token, THREE_REPORTED_TICKETS);
    String first = ticket(project, "Checkout times out under load");
    ticket(project, "Invoice totals round the wrong way");
    String third = ticket(project, "Search forgets the last filter");
    work.update(Archetype.TICKET, first, EntityWrite.epic(null, null).withPriority(2, false), SEEDER);
    return new Setup(
        params(
            "anchor", qualified(project, first),
            "projectId", project.id,
            "qualifiedId", qualified(project, third),
            "ticketId", third),
        List.of(token));
  }

  /**
   * {@link #WORK_FOR_A_LONG_RUNNING_AGENT} and {@link #WORK_A_LONG_RUNNING_AGENT_HOLDS}: one seed,
   * filed in the order the backlog order's createdAt tie-break reads.
   */
  private Setup workForALongRunningAgent(String state) {
    String token = token();
    Project project = project(token, state);
    ticket(project, "Checkout times out under load");
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Invoices in every currency", "Seeded work.")
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    work.update(Archetype.EPIC, epic, EntityWrite.epic(null, null).withPriority(5, false), SEEDER);
    String feature =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket("Export the ledger as CSV", "Seeded work.", null, "IMPROVEMENT", null)
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    work.update(
        Archetype.TICKET, feature, EntityWrite.epic(null, null).withPriority(5, false), SEEDER);
    walk(Archetype.TICKET, feature, EntityStatus.READY_FOR_DEV);
    String reserved = ticket(project, "Rotate the payment provider's signing key");
    work.update(
        Archetype.TICKET,
        reserved,
        EntityWrite.epic(null, null).withTags(Set.of(WorkTag.RESERVED_FOR_HUMAN)),
        SEEDER);
    String refined = ticket(project, "Search forgets the last filter");
    work.transition(Archetype.TICKET, refined, "REFINED", SEEDER);
    String held = heldTicket(project, "Totals round the wrong way");
    walk(Archetype.TICKET, held, EntityStatus.IMPLEMENTING);
    String done = heldTicket(project, "Receipts lose their line breaks");
    walk(Archetype.TICKET, done, EntityStatus.DONE);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /** A REPORTED BUG ticket assigned to {@code developer} from its filing on. */
  private String heldTicket(Project project, String title) {
    return create(
        Archetype.TICKET,
        project,
        EntityWrite.ticket(title, "Seeded work.", null, "BUG", "developer")
            .withAcceptanceCriteria(TestCriteria.CRITERIA));
  }

  /** A VERIFIED ticket, ready to be moved to DONE. */
  private Setup aVerifiedTicket() {
    String token = token();
    Project project = project(token, A_VERIFIED_TICKET);
    String ticket = ticket(project, "Verified ticket");
    walk(Archetype.TICKET, ticket, EntityStatus.VERIFIED);
    return new Setup(
        params(
            "projectId", project.id, "qualifiedId", qualified(project, ticket), "ticketId", ticket),
        List.of(token));
  }

  /**
   * A REPORTED BUG ticket with one comment on its thread, for the thread's writes on the work family
   * (qits-969): the comment is the {@code commentId} param an edit and a delete address, under the
   * ticket's {@code qualifiedId}.
   */
  /**
   * {@link #A_TICKET_ITS_AGENT_IS_WAITING_ON}: the session's Stop is reported as stamped two
   * minutes ago, past the 60s debounce, so the derived block stands the moment the state is set up.
   */
  private Setup aTicketItsAgentIsWaitingOn() {
    String token = token();
    Project project = project(token, A_TICKET_ITS_AGENT_IS_WAITING_ON);
    String ticket = ticket(project, "Export waits on a question nobody answered");
    agentWaiting.report(
        work.get(Archetype.TICKET, ticket),
        true,
        "Stop",
        null,
        "contract-session",
        java.time.Instant.now().minusSeconds(120));
    return new Setup(
        params("projectId", project.id, "qualifiedId", qualified(project, ticket), "ticketId", ticket),
        List.of(token));
  }

  /**
   * {@link #A_TICKET_ITS_AGENT_WAITS_ON_A_DECLARED_WAIT}: the same session frame two minutes ago,
   * naming a declared wait — past the debounce, and still not blocked.
   */
  private Setup aTicketItsAgentWaitsOnADeclaredWait() {
    String token = token();
    Project project = project(token, A_TICKET_ITS_AGENT_WAITS_ON_A_DECLARED_WAIT);
    String ticket = ticket(project, "Export waits for its release");
    agentWaiting.report(
        work.get(Archetype.TICKET, ticket),
        true,
        "Wait",
        "release-request 42; ci-run 7",
        "contract-session",
        java.time.Instant.now().minusSeconds(120));
    return new Setup(
        params("projectId", project.id, "qualifiedId", qualified(project, ticket), "ticketId", ticket),
        List.of(token));
  }

  /**
   * The comment is the caller's own: only a comment's author may edit it (qits-1448), and the
   * recording and the pact verification both call as the {@code %test} dev user, so the {@code
   * editWorkComment} door answers 200 for its author rather than 403 for somebody else.
   */
  private Setup aTicketWithAComment() {
    String token = token();
    Project project = project(token, A_TICKET_WITH_A_COMMENT);
    String ticket = ticket(project, "Export fails for an empty quarter");
    String comment =
        comments.addComment(ticket, "It answers 500 when the range holds no invoice.", DEV_USER).id;
    return new Setup(
        params(
            "commentId", comment,
            "projectId", project.id,
            "qualifiedId", qualified(project, ticket),
            "ticketId", ticket),
        List.of(token));
  }

  /** See {@link #A_TICKET_THAT_NEEDS_ANOTHER}. */
  private Setup aTicketThatNeedsAnother() {
    String token = token();
    Project project = project(token, A_TICKET_THAT_NEEDS_ANOTHER);
    String needed = ticket(project, "Shared work-id renderer");
    String waiting = ticket(project, "Render work ids in the list");
    String repositoryId = repository(project, "contract-service");
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Ordered plan", "Seeded work.")
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    String first = node(Archetype.FEATURE, epic, EntityWrite.feature("First part", "Seeded."));
    String firstTask =
        node(Archetype.TASK, first, EntityWrite.task(repositoryId, "First step", "Seeded."));
    String second =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Second part", "Seeded."));
    String secondTask =
        node(Archetype.TASK, second, EntityWrite.task(repositoryId, "Next step", "Seeded."));
    needs.replace(
        waiting,
        List.of(
            new eu.wohlben.qits.entities.control.NeedService.Stated(
                qualified(project, needed), needed, "VERIFIED")));
    needs.replace(
        secondTask,
        List.of(
            new eu.wohlben.qits.entities.control.NeedService.Stated(
                qualified(project, firstTask), firstTask, "IMPLEMENTED")));
    walk(Archetype.TICKET, needed, EntityStatus.REFINED);
    walk(Archetype.TICKET, waiting, EntityStatus.READY_FOR_DEV);
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    implemented(firstTask);
    return new Setup(
        params(
            "featureQualifiedId", qualified(project, second),
            "neededQualifiedId", qualified(project, needed),
            "projectId", project.id,
            "qualifiedId", qualified(project, waiting),
            "taskQualifiedId", qualified(project, secondTask),
            "ticketId", waiting),
        List.of(token));
  }

  /**
   * A REPORTED epic whose refinement room holds one sketch, for the inline door of the work family
   * (qits-970): the sketch is the {@code sketchId} param, the epic the {@code qualifiedId}. The room
   * is opened the way the refine press opens it, against the suite's refinement fakes.
   */
  private Setup anEpicWithASketchToInline() {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, AN_EPIC_WITH_A_SKETCH_TO_INLINE);
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Export invoices for the accountants", "Seeded.")
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    long room = refinements.findOrCreate(epic).id;
    String sketch =
        attachments
            .add(
                room,
                "Export data flow",
                "SKETCH",
                java.util.Base64.getEncoder().encodeToString(FIGURE_PNG))
            .id;
    // The room is a sequence param (qits-1934): its prompt-attachment doors are addressed by it.
    return new Setup(
        params(
            "epicId", epic,
            "projectId", project.id,
            "qualifiedId", qualified(project, epic),
            "refinementId", Long.toString(room),
            "sketchId", sketch),
        List.of(token),
        List.of("refinementId"));
  }

  /**
   * A REPORTED ticket whose refinement room holds one design, for {@code qits work design}
   * (qits-1174): the room is the {@code refinementId} param — a database sequence number, so a
   * sequence param — and the design the {@code designId} param, at version 0.
   *
   * <p>The room's own doors are recorded here too (qits-1383): the open finds this room, the ensure
   * asks for its session ({@code ensure-container} is its alias) and the discard tears it down —
   * each interaction sets the state up afresh, so the discard takes nothing from the others.
   */
  private Setup aTicketWithADesign() {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, A_TICKET_WITH_A_DESIGN);
    String ticket =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                    "Export invoices as CSV",
                    "The accountants copy every invoice by hand at the quarter's close.",
                    "Add a CSV export to the invoice list.",
                    "IMPROVEMENT",
                    null)
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    long room = refinements.findOrCreate(ticket).id;
    String design =
        designs.put(
                room,
                null,
                "Export button",
                "<!doctype html><html><body><button style=\"padding:8px\">Export CSV</button>"
                    + "</body></html>",
                null,
                null,
                false,
                SEEDER)
            .id;
    return new Setup(
        params(
            "designId", design,
            "projectId", project.id,
            "qualifiedId", qualified(project, ticket),
            "refinementId", Long.toString(room),
            "ticketId", ticket),
        List.of(token),
        List.of("refinementId"));
  }

  /** The qualified id of entity {@code id} in {@code project}: {@code <slug>-<number>}. */
  private String qualified(Project project, String id) {
    return eu.wohlben.qits.projects.api.QualifiedEntityIds.render(
        project.slug, work.find(id).number);
  }

  /**
   * Three REFINED tickets, one of each type: BUG, IMPROVEMENT and MAINTENANCE (the type the
   * platform files for a stuck release request; seeded here through the service layer).
   */
  private Setup aTicketOfEveryType() {
    String token = token();
    Project project = project(token, A_TICKET_OF_EVERY_TYPE);
    for (String type : List.of("BUG", "IMPROVEMENT", "MAINTENANCE")) {
      String title = type.charAt(0) + type.substring(1).toLowerCase(Locale.ROOT) + " ticket";
      String ticket =
          create(Archetype.TICKET, project, EntityWrite.ticket(title, "Seeded work.", null, type, null).withAcceptanceCriteria(TestCriteria.CRITERIA));
      work.transition(Archetype.TICKET, ticket, "REFINED", SEEDER);
    }
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * An epic whose work is complete: one feature with two tasks, all three implemented while the
   * epic is READY_FOR_DEV, then the epic moved to VERIFIED, or on to DONE for {@link
   * #A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED}. The children are created while the epic is still
   * REPORTED, as the domain demands.
   *
   * <p>Since qits-2267 ({@code CHILDREN_VERIFIED}) no move puts an epic at VERIFIED over pieces
   * still IMPLEMENTED. The DONE epic therefore verifies its tasks and its feature before it is
   * verified and accepted (the acceptance closes them, so the answer is the same). The VERIFIED
   * epic is a row from before that gate, which the board still has to draw: it is walked to
   * VERIFYING and its status written straight onto the row, past the move.
   */
  private Setup anEpicWithEveryTaskImplemented(String state) {
    String token = token();
    Project project = project(token, state);
    String repositoryId = repository(project, "contract-service");
    boolean done = state.equals(A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED);
    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic(done ? "Done epic" : "Verified epic", "Seeded work.").withAcceptanceCriteria(TestCriteria.CRITERIA));
    String feature =
        node(Archetype.FEATURE, epic, EntityWrite.feature("Shipped feature", "Seeded."));
    List<String> tasks = new ArrayList<>();
    for (String title : List.of("First shipped task", "Second shipped task")) {
      tasks.add(
          node(Archetype.TASK, feature, EntityWrite.task(repositoryId, title, "Seeded.")));
    }
    // Task markers move only while the epic is READY_FOR_DEV or IMPLEMENTING.
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    tasks.forEach(this::implemented);
    implemented(feature);
    walk(Archetype.EPIC, epic, EntityStatus.VERIFYING);
    if (done) {
      for (String task : tasks) {
        walk(Archetype.TASK, task, EntityStatus.VERIFIED);
      }
      walk(Archetype.FEATURE, feature, EntityStatus.VERIFIED);
      walk(Archetype.EPIC, epic, EntityStatus.DONE);
    } else {
      QuarkusTransaction.requiringNew()
          .run(() -> workEntityRows.findById(epic).status = EntityStatus.VERIFIED.name());
    }
    return new Setup(params("projectId", project.id), List.of(token));
  }

  private static Map<String, String> inDetail() {
    Map<String, String> out = new LinkedHashMap<>();
    out.put(AN_EPIC_IN_DETAIL, "epicId");
    out.put(A_FEATURE_IN_DETAIL, "featureId");
    out.put(A_TASK_IN_DETAIL, "taskId");
    out.put(A_BUG_TICKET_IN_DETAIL, "bugTicketId");
    out.put(AN_IMPROVEMENT_TICKET_IN_DETAIL, "improvementTicketId");
    out.put(A_MAINTENANCE_TICKET_IN_DETAIL, "maintenanceTicketId");
    return Collections.unmodifiableMap(out);
  }

  /** A person on the threads, and an agent. */
  private static final String PERSON = "dana.weber";

  /** The {@code %test} dev user every recorded and verified call is made as. */
  private static final String DEV_USER = "dev";

  private static final String AGENT = "qits-agent";

  /** A 1x1 PNG: the figure's bytes. The content route serves them; no golden master holds them. */
  private static final byte[] FIGURE_PNG =
      java.util.Base64.getDecoder()
          .decode(
              "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

  /**
   * <b>One project's work, rich enough for the detail page of every archetype</b> (epic qits-112).
   * The six detail states seed this same project and differ only in {@code focus}, the param
   * whose entity the page shows; its qualified id is the {@code qualifiedId} param. Every state
   * returns every entity's id, so all of them freeze each entity to the same id.
   *
   * <ul>
   *   <li>An IMPLEMENTING epic (Markdown description with headings, a list and code; three
   *       comments; a dossier of three pages, one inlining a figure). Its first feature is
   *       IMPLEMENTED with both tasks IMPLEMENTED; its second is IMPLEMENTING, and holds one
   *       IMPLEMENTING task and one still REFINED. Each holds its own status (qits-763), moved by
   *       the marker doors. Each task names a repository. Nothing here needs anything: the needs
   *       are {@code a ticket that needs another}'s, and the consumers pin {@code needs: []} here.
   *   <li>A BUG ticket, IMPLEMENTING, assigned and blocked (the reason lands on its thread), with a
   *       dossier of two pages. An IMPROVEMENT ticket, REFINED, with an empty dossier. A
   *       MAINTENANCE ticket, REPORTED, with one page and no comments. A second epic, VERIFIED, and
   *       a DONE bug stand beside them.
   * </ul>
   */
  private Setup workInDetail(String state, String focus) {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, state);
    String service =
        projectService.createRepository(project.id, null, "billing-service", RepositoryArchetype.SERVICE, "billing")
            .repository()
            .id;
    String frontend =
        projectService.createRepository(project.id, null, "billing-frontend", RepositoryArchetype.FRONTEND, "billing")
            .repository()
            .id;

    String epic =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic(
                "Export invoices for the accountants",
                """
                ## Why
                Accounting copies every invoice into their tool by hand, about 400 a quarter.

                ## What
                - a **CSV export** of a date range, in the column order the tool imports
                - a **PDF export** of one invoice, for the audit folder

                ## Example
                ```
                GET /billing/api/invoices/export?from=2026-10-01&to=2026-12-31&format=csv
                ```
                """).withAcceptanceCriteria(TestCriteria.CRITERIA));
    String csv =
        node(
            Archetype.FEATURE,
            epic,
            EntityWrite.feature(
                "CSV export",
                "Stream a date range of invoices as CSV, one row per line item."));
    String stream =
        node(
            Archetype.TASK,
            csv,
            EntityWrite.task(
                service,
                "Stream invoices as CSV",
                "Add `GET /invoices/export?format=csv`. Stream the rows; do not load the range."));
    String button =
        node(
            Archetype.TASK,
            csv,
            EntityWrite.task(
                frontend,
                "Download button on the invoice list",
                "A button above the list that downloads the filtered range as CSV."));
    String pdf =
        node(
            Archetype.FEATURE,
            epic,
            EntityWrite.feature(
                "PDF export",
                "Render one invoice as an A4 PDF, in the same layout as the printed one."));
    String render =
        node(
            Archetype.TASK,
            pdf,
            EntityWrite.task(
                service,
                "Render one invoice as PDF",
                "Render server-side; embed the fonts so the archive stays readable."));
    String preview =
        node(
            Archetype.TASK,
            pdf,
            EntityWrite.task(
                frontend,
                "Preview the PDF before download",
                "Show the rendered PDF in a dialog, with a download button."));
    dossierPage(
        epic,
        null,
        "Scope",
        """
        ## In scope
        - invoices and credit notes
        - one date range per export

        ## Out of scope
        - exports of payments; the bank statement covers them
        """);
    String figure = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                dossierAssets.copyFrom(
                    epic,
                    figure,
                    eu.wohlben.qits.entities.entity.DossierAsset.Kind.IMAGE,
                    FIGURE_PNG,
                    "image/png",
                    "Export data flow"));
    String flowPage =
        dossierPage(
            epic,
            null,
            "Data flow",
            "The export reads the invoices once and streams them out:\n\n"
                + "![Export data flow]("
                + eu.wohlben.qits.entities.control.DossierAssetService.contentUrl(epic, figure)
                + ")\n\n"
                + "1. the list sends its filter\n"
                + "2. the service streams the rows\n"
                + "3. the browser saves the file\n");
    dossierPage(
        epic,
        null,
        "Rollout",
        "Ship the CSV export first. The PDF export follows once the accountants confirm the"
            + " columns.");

    String taxes =
        create(
            Archetype.EPIC,
            project,
            EntityWrite.epic("Tax rates per country", "Bill each country at its own VAT rate.").withAcceptanceCriteria(TestCriteria.CRITERIA));

    String bug =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                "Invoice totals are off by one cent",
                "An accountant found three invoices whose total is one cent above the sum of their"
                    + " lines.",
                """
                ## Cause
                Each line is rounded before the sum, so rounding errors add up.

                ## Fix
                Sum the exact amounts and round **once**, half up:
                ```java
                total = lines.stream().map(Line::amount).reduce(ZERO, BigDecimal::add)
                    .setScale(2, RoundingMode.HALF_UP);
                ```
                """,
                "BUG",
                PERSON).withAcceptanceCriteria(TestCriteria.CRITERIA));
    dossierPage(
        null,
        bug,
        "Reproduction",
        """
        1. Create an invoice with three lines of 0.335 EUR each.
        2. Read its total: **1.02 EUR**. The lines add up to 1.005, which rounds once to 1.01.
        """);
    dossierPage(
        null,
        bug,
        "Affected invoices",
        "| Invoice | Total | Expected |\n|---|---|---|\n| 2026-0412 | 1.01 | 1.00 |\n"
            + "| 2026-0418 | 20.04 | 20.03 |\n| 2026-0533 | 7.11 | 7.10 |\n");

    String improvement =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                "Remember the last export format",
                "Accountants pick CSV every time; the list forgets it.",
                "Keep the chosen export format per user and preselect it next time.",
                "IMPROVEMENT",
                null).withAcceptanceCriteria(TestCriteria.CRITERIA));

    String maintenance =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                "Release request for billing-service is stuck",
                "The release request for billing-service has waited on its gates for 6 hours.",
                null,
                "MAINTENANCE",
                null).withAcceptanceCriteria(TestCriteria.CRITERIA));
    dossierPage(
        null,
        maintenance,
        "What the platform saw",
        "The fold built green, and the deployment never reported the version live.\n\n"
            + "- requested: `2026.1003.90000`\n- last gate: `deployment`\n");

    String creditNotes =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                "Credit notes show the wrong sign",
                "A credit note of 50 EUR prints as 50 EUR, not -50 EUR.",
                "Print credit note amounts negative.",
                "BUG",
                null).withAcceptanceCriteria(TestCriteria.CRITERIA));

    // Work: the epic's markers, then every status. Task markers move only while the epic is
    // READY_FOR_DEV or IMPLEMENTING; marking a task implementing moves the epic to IMPLEMENTING.
    work.transition(Archetype.EPIC, epic, "REFINED", SEEDER);
    work.transition(Archetype.EPIC, epic, "READY_FOR_DEV", Mover.person(SEEDER));
    work.markImplementing(stream, AGENT);
    implemented(stream);
    work.markImplementing(button, AGENT);
    implemented(button);
    implemented(csv);
    work.markImplementing(render, AGENT);
    walk(Archetype.EPIC, taxes, EntityStatus.VERIFIED);
    walk(Archetype.TICKET, bug, EntityStatus.IMPLEMENTING);
    work.transition(Archetype.TICKET, improvement, "REFINED", SEEDER);
    walk(Archetype.TICKET, creditNotes, EntityStatus.DONE);

    // Threads, oldest first. The block's reason lands on the bug's thread as the last remark.
    comments.addComment(
        epic, "Accounting needs the export before the Q4 close on 15 December.", PERSON);
    comments.addComment(
        epic,
        "Refined into two features. CSV comes first: the accountants' tool imports it today."
            + " The PDF export depends on it for the column order.",
        AGENT);
    comments.addComment(epic, "Agreed. Start with the CSV export.", PERSON);
    comments.addComment(
        pdf, "Started on the renderer. The preview waits for it.", AGENT);
    comments.addComment(
        button, "Implemented and released in billing-frontend `2026.1001.140000`.", AGENT);
    comments.addComment(
        bug, "Three invoices from October are affected; see the dossier.", PERSON);
    comments.addComment(
        bug, "The fix is ready, but the expected totals need finance's sign-off.", AGENT);
    blocks.apply(
        work.find(bug),
        true,
        "Waiting for finance to confirm the expected totals of the affected invoices.",
        AGENT);
    comments.addComment(improvement, "Per user, not per browser, please.", PERSON);

    Map<String, String> ids = new TreeMap<>();
    ids.put("epicId", epic);
    ids.put("featureId", pdf);
    ids.put("taskId", button);
    ids.put("bugTicketId", bug);
    ids.put("improvementTicketId", improvement);
    ids.put("maintenanceTicketId", maintenance);
    ids.put("projectId", project.id);
    // The rest are named so every answer freezes them alike: a consumer joins the listing's entries
    // and a page's figure to the other answers by id.
    ids.put("taxesEpicId", taxes);
    ids.put("creditNoteTicketId", creditNotes);
    ids.put("csvFeatureId", csv);
    ids.put("csvTaskId", stream);
    ids.put("pdfTaskId", render);
    ids.put("previewTaskId", preview);
    ids.put("serviceRepositoryId", service);
    ids.put("frontendRepositoryId", frontend);
    ids.put("figureAssetId", figure);
    ids.put("figurePageId", flowPage);
    ids.put(
        "qualifiedId",
        eu.wohlben.qits.projects.api.QualifiedEntityIds.render(
            project.slug, work.find(ids.get(focus)).number));
    return new Setup(Collections.unmodifiableMap(ids), List.of(token));
  }

  /** A dossier page on an epic or a ticket, as the person on the threads writes it. */
  private String dossierPage(String epicId, String ticketId, String title, String body) {
    var owner =
        epicId != null
            ? eu.wohlben.qits.entities.entity.DossierOwner.epic(epicId)
            : eu.wohlben.qits.entities.entity.DossierOwner.ticket(ticketId);
    return dossier.create(owner, title, body, PERSON).id;
  }

  private String repository(Project project, String name) {
    return projectService
        .createRepository(project.id, null, name, statedArchetype(name))
        .repository()
        .id;
  }

  /**
   * The kind a state states for the repository it creates. A create no longer reads the kind off
   * the name (qits-1834), so every state says it outright — and says what the published golden
   * masters already record for these names, which is why this is a table and not a default.
   */
  private static RepositoryArchetype statedArchetype(String name) {
    RepositoryArchetype stated = STATED_ARCHETYPES.get(name);
    if (stated == null) {
      throw new IllegalArgumentException("No archetype is stated for '" + name + "'");
    }
    return stated;
  }

  private static final Map<String, RepositoryArchetype> STATED_ARCHETYPES =
      Map.of(
          "contract-service", RepositoryArchetype.SERVICE,
          "contract-frontend", RepositoryArchetype.FRONTEND,
          "contract-daemon", RepositoryArchetype.DAEMON,
          "billing-daemon", RepositoryArchetype.DAEMON);

  private String node(Archetype archetype, String parent, EntityWrite write) {
    return work.create(archetype, parent, write, SEEDER).entity().id;
  }

  /**
   * Moves an epic, a ticket or a task forward one step at a time along the walk until it is {@code
   * target}, through IMPLEMENTING and VERIFYING (qits-749) rather than over them — the way the
   * platform itself moves work, so a seeded VERIFIED row got there the way a real one does.
   */
  private void walk(Archetype archetype, String id, EntityStatus target) {
    List<EntityStatus> walk = EntityStateMachine.walk();
    // Read in a transaction of its own: outside one the seeder keeps one persistence context, and a
    // row it read before a cascade or a marker moved it answers the old status. Before qits-887 a
    // stale REFINED walked a marked task IMPLEMENTED → IMPLEMENTING and back by accident; now that
    // step is READY_FOR_DEV, which no IMPLEMENTED row may move to.
    String current = QuarkusTransaction.requiringNew().call(() -> work.find(id).status);
    int from = walk.indexOf(EntityStatus.valueOf(current));
    for (int step = from + 1; step <= walk.indexOf(target); step++) {
      work.transition(archetype, id, walk.get(step).name(), Mover.person(SEEDER));
    }
  }

  /** Marks a feature or task implemented now, as an edit of its marker. */
  private void implemented(String id) {
    work.update(work.find(id).archetype, id, EntityWrite.implementedAt(Instant.now()), SEEDER);
  }

  /** {@link #THREE_IDEAS}: the ranked first idea is the anchor, the last the mover. */
  private Setup threeIdeas() {
    String token = token();
    Project project = project(token, THREE_IDEAS);
    String first = ideas.create(project.id, "Faster builds", null, null, SEEDER).id;
    ideas.create(project.id, "Fewer flaky tests", null, null, SEEDER);
    String third = ideas.create(project.id, "Smaller images", null, null, SEEDER).id;
    ideas.update(
        first,
        new eu.wohlben.qits.entities.control.IdeaService.IdeaEdit(null, null, false, null, false)
            .withPriority(2, false),
        SEEDER);
    return new Setup(
        params("anchor", first, "ideaId", third, "projectId", project.id), List.of(token));
  }

  private Setup aProjectWithIdeas() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_IDEAS);
    String idea =
        ideas
            .create(
                project.id,
                "Faster builds",
                "Cache the dependencies between runs.\n\nShare the cache across runners.",
                null,
                SEEDER)
            .id;
    String enabled =
        ideas.create(project.id, "Share the build cache", null, idea, SEEDER).id;
    String archived = ideas.create(project.id, "Nightly rebuilds", null, null, SEEDER).id;
    ideas.archive(archived, "The cache makes them unnecessary.", SEEDER);
    String epic =
        work.create(
                Archetype.EPIC,
                project.id,
                EntityWrite.epic("Cache the build dependencies", "A shared dependency cache.")
                    .withInspiredBy(idea, false),
                SEEDER)
            .entity()
            .id;
    return new Setup(
        params(
            "projectId",
            project.id,
            // The epic the first idea inspired (qits-2039): its getWork answers inspiredBy.
            "qualifiedId",
            qualified(project, epic),
            "ideaId",
            idea,
            "enabledIdeaId",
            enabled,
            "archivedIdeaId",
            archived),
        List.of(token));
  }

  private Setup aProjectWithNoWork() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_NO_WORK);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * Two repositories and six release requests, one per situation the release menu shows: waiting
   * on its gates (PENDING, CI not answered), folded and ready (READY, CI passed), rejected by CI
   * (REJECTED, CI failed), unable to fold (CONFLICTED), released and waiting on its deployment
   * (RELEASED, still open work), and one FINALIZED — which the default list carries as its tail but
   * which is no longer pending. The CI answers are qits-ci's verdicts in the build-status ledger, at
   * the request's folded sha. The rows are written straight to the
   * table, as {@code ProjectReleaseRequestsTest} does for finished ones: driving them through the
   * gates would make the fixture depend on the state machine's timing. Each moved at its own fixed
   * minute, so the list's order (most recently moved first) is fixed too.
   */
  private Setup aProjectWithPendingReleaseRequests() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_PENDING_RELEASE_REQUESTS);
    String service =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE).repository().id;
    String frontend =
        projectService.createRepository(project.id, null, "contract-frontend", RepositoryArchetype.FRONTEND).repository().id;
    request(project, service, "contract-service", "Finalized release", State.FINALIZED, 1, null);
    request(project, frontend, "contract-frontend", "Cannot fold", State.CONFLICTED, 2, null);
    request(project, frontend, "contract-frontend", "Rejected by CI", State.REJECTED, 3, "FAILURE");
    request(project, service, "contract-service", "Folded and ready", State.READY, 4, "SUCCESS");
    request(project, frontend, "contract-frontend", "Released, deploying", State.RELEASED, 5, null);
    request(project, service, "contract-service", "Waiting on its gates", State.PENDING, 6, null);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /** A project with a repository and no release request: the menu's empty list. */
  private Setup aProjectWithNoReleaseRequests() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_NO_RELEASE_REQUESTS);
    projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * Four repositories in two components, the way a wrapper groups them ({@code
   * components/<component>/<name>}): {@code contract} holds a service and a frontend, {@code
   * billing} a daemon and a javalib. Each has a forge twin but the javalib, and their last backups
   * differ — SUCCEEDED, FAILED (with a detail), AUTH_REQUIRED, and never — so a reader sees every
   * backup state at once. The outcomes are written straight to the rows at a fixed time: a real
   * backup is a push to a forge the suite does not have.
   */
  private Setup aProjectWithRepositoriesInComponents() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_REPOSITORIES_IN_COMPONENTS);
    backedUp(project, "contract-service", "contract", BackupOutcome.SUCCEEDED, null);
    backedUp(
        project, "contract-frontend", "contract", BackupOutcome.FAILED, "the forge refused the push");
    backedUp(project, "billing-daemon", "billing", BackupOutcome.AUTH_REQUIRED, null);
    projectService.createRepository(project.id, null, "billing-javalib", RepositoryArchetype.LIBRARY, "billing");
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /** Creates {@code name} under {@code component}, with a forge twin and a last backup. */
  private void backedUp(
      Project project, String name, String component, BackupOutcome outcome, String detail) {
    String id =
        projectService
            .createRepository(project.id, null, name, statedArchetype(name), component)
            .repository()
            .id;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Repository row = Repository.findById(id);
              row.url = "https://forge.example.test/contract/" + name + ".git";
              row.lastBackupOutcome = outcome;
              row.lastBackupAt = SEEDED_AT;
              row.lastBackupDetail = detail;
            });
  }

  // --- release requests ------------------------------------------------------------------------

  /** The release every seeded fold is diffed against: the tag on both repositories' first commit. */
  private static final String BASE_VERSION = "2026.101.100000";

  /** The version a released seeded request carries. */
  private static final String RELEASED_VERSION = "2026.101.100500";

  /** Where the suite pins contract-service — the house grammar, components/<component>/<name>. */
  static final String ESTATE_SUBMODULE = "components/contract/contract-service";

  /** The suite's settings: a person approves every release of it. */
  private static final String MANUAL_REVIEW = "manual-review: true\n";

  /** The deployment declaration: its presence is the DEPLOYMENT gate and the deploy phase. */
  private static final String DEPLOYMENTS = "services:\n  contract-service: {}\n";

  /** The contract-service commits every detail state seeds, oldest first. */
  private record ServiceShas(String base, String export, String readme, String rounding, String fold) {}

  /**
   * What every release-request detail state seeds: a project with two real repositories on the git
   * host, both with the same history on every run.
   *
   * <ul>
   *   <li>{@code contract-service} — {@code main} released as {@value #BASE_VERSION}, then {@code
   *       feature/export} (two commits: a new file and a README change) and {@code fix/rounding}
   *       (one change), folded by one octopus merge on {@code release/fold}. It deploys.
   *   <li>{@code contract-suite-app} — an app pinning contract-service as a submodule at {@value
   *       #ESTATE_SUBMODULE}: {@code main} pins the service's base, {@code bump/contract-service}
   *       moves the pin to the service's fold, {@code docs/approval} changes the README, and the
   *       two are folded the same way. A person approves its releases ({@code manual-review}).
   * </ul>
   */
  private record ReleaseFixture(
      Project project,
      String token,
      String serviceId,
      String estateId,
      ServiceShas service,
      String estateFold) {}

  private ReleaseFixture releaseFixture(String state) {
    String token = token();
    Project project = project(token, state);
    String serviceId =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE, "contract")
            .repository()
            .id;
    String estateId =
        projectService.createRepository(project.id, null, "contract-suite-app", RepositoryArchetype.APP).repository().id;
    seededRepos.add(serviceId);
    seededRepos.add(estateId);
    ServiceShas service;
    String estateFold;
    try {
      service =
          state.equals(A_REFOLDED_RELEASE_REQUEST)
              ? seedRefoldedService(serviceId)
              : seedService(serviceId);
      estateFold = seedEstate(estateId, service.base(), service.fold());
    } catch (Exception e) {
      throw new IllegalStateException("Could not seed the release fixture's repositories", e);
    }
    eu.wohlben.qits.projects.releasehost.RecordingReleaseGitHost host = releaseGitHost.get();
    host.gatedTreeFor(estateId, "refs/heads/main", Map.of(SETTINGS_FILE, MANUAL_REVIEW));
    host.gatedTreeFor(serviceId, "refs/heads/main", Map.of(DEPLOYMENTS_FILE, DEPLOYMENTS));
    // A gate re-asked by a door (approve, decline, waive) reads whether CI runs are in flight; the
    // probe is a shared fake, so it is told here rather than left to whichever test ran last.
    activeBuilds.get().answer(java.util.Optional.of(0));
    return new ReleaseFixture(project, token, serviceId, estateId, service, estateFold);
  }

  private ServiceShas seedService(String repoId) throws Exception {
    SeededGit repo = SeededGit.init(gitWork, gitHost.fetchUrl(repoId));
    String readme = "# contract-service\n\nInvoices for the contract project.\n";
    repo.write(Map.of("README.md", readme, "src/invoice.txt", "Totals round half up.\n"));
    String base = repo.commit(1, "Import the invoice service");
    repo.tag(BASE_VERSION);
    repo.branch("feature/export", "main");
    repo.write(Map.of("src/export.txt", "Export a quarter of invoices as CSV.\n"));
    String export = repo.commit(2, "Add the CSV export");
    repo.write(Map.of("README.md", readme + "\nExport a quarter as CSV: see src/export.txt.\n"));
    String readmeSha = repo.commit(3, "Describe the export in the README");
    repo.branch("fix/rounding", "main");
    repo.write(Map.of("src/invoice.txt", "Totals round half to even.\n"));
    String rounding = repo.commit(4, "Round totals half to even");
    repo.branch("release/fold", "main");
    String fold =
        repo.merge(5, "Release the CSV export and the rounding fix", "feature/export", "fix/rounding");
    repo.push("main", "feature/export", "fix/rounding", "release/fold");
    goCold(repoId);
    return new ServiceShas(base, export, readmeSha, rounding, fold);
  }

  /**
   * contract-service as a re-folded request leaves it: the backing branch is a chain of fold
   * merges, the way qits-githost builds it when sources move after the first fold. {@code
   * release/fold} starts as a merge of the two branches, then takes fix/rounding's second commit,
   * then feature/export's second commit — three fold merges, each with the previous fold as its
   * first parent. In the answer: {@code export} and {@code readme} are feature/export's two commits,
   * {@code rounding} is fix/rounding's tip and {@code fold} the newest fold.
   */
  private ServiceShas seedRefoldedService(String repoId) throws Exception {
    SeededGit repo = SeededGit.init(gitWork, gitHost.fetchUrl(repoId));
    String readme = "# contract-service\n\nInvoices for the contract project.\n";
    repo.write(Map.of("README.md", readme, "src/invoice.txt", "Totals round half up.\n"));
    String base = repo.commit(1, "Import the invoice service");
    repo.tag(BASE_VERSION);
    repo.branch("feature/export", "main");
    repo.write(Map.of("src/export.txt", "Export a quarter of invoices as CSV.\n"));
    String export = repo.commit(2, "Add the CSV export");
    repo.branch("fix/rounding", "main");
    repo.write(Map.of("src/invoice.txt", "Totals round half to even.\n"));
    repo.commit(3, "Round totals half to even");
    repo.branch("release/fold", "feature/export");
    String summary = "Release the CSV export and the rounding fix";
    repo.merge(4, summary, "fix/rounding");
    repo.checkout("fix/rounding");
    repo.write(
        Map.of("src/invoice.txt", "Totals round half to even, negative totals too.\n"));
    String rounding = repo.commit(5, "Round negative totals too");
    repo.checkout("release/fold");
    repo.merge(6, summary, "fix/rounding");
    repo.checkout("feature/export");
    repo.write(Map.of("README.md", readme + "\nExport a quarter as CSV: see src/export.txt.\n"));
    String readmeSha = repo.commit(7, "Describe the export in the README");
    repo.checkout("release/fold");
    String fold = repo.merge(8, summary, "feature/export");
    repo.push("main", "feature/export", "fix/rounding", "release/fold");
    goCold(repoId);
    return new ServiceShas(base, export, readmeSha, rounding, fold);
  }

  private String seedEstate(String repoId, String servicePin, String serviceFold) throws Exception {
    SeededGit repo = SeededGit.init(gitWork, gitHost.fetchUrl(repoId));
    String readme = "# contract-suite-app\n\nThe contract suite: one pin per component.\n";
    repo.write(
        Map.of(
            ".gitmodules",
            "[submodule \"contract-service\"]\n\tpath = "
                + ESTATE_SUBMODULE
                + "\n\turl = ../contract-service.git\n\tbranch = main\n\tignore = all\n"
                + "\tupdate = merge\n",
            "README.md",
            readme));
    repo.gitlink(ESTATE_SUBMODULE, servicePin);
    repo.commit(1, "Declare the suite");
    repo.tag(BASE_VERSION);
    repo.branch("bump/contract-service", "main");
    repo.gitlink(ESTATE_SUBMODULE, serviceFold);
    repo.commit(2, "Bump contract-service to its export release");
    repo.branch("docs/approval", "main");
    repo.write(Map.of("README.md", readme + "\nA person approves every release of the suite.\n"));
    repo.commit(3, "Say who approves a suite release");
    repo.branch("release/fold", "main");
    String fold =
        repo.merge(
            4, "Release the export across the suite", "bump/contract-service", "docs/approval");
    repo.push("main", "bump/contract-service", "docs/approval", "release/fold");
    goCold(repoId);
    return fold;
  }

  /** Drops a repository's mirror, so the next read clones what was just pushed. */
  private void goCold(String repoId) throws java.io.IOException {
    java.nio.file.Path mirror = mirrors.of(repoId).gitDir();
    if (!java.nio.file.Files.exists(mirror)) {
      return;
    }
    try (var paths = java.nio.file.Files.walk(mirror)) {
      for (java.nio.file.Path path :
          paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        java.nio.file.Files.deleteIfExists(path);
      }
    }
  }

  /**
   * One release request in detail, by the variant the state names — see {@link
   * #RELEASE_REQUEST_DETAILS}. The params are the project, the request's repository, the request
   * and, where it has one, its fold ({@code mergedSha}): what the detail page's route and its
   * decisions carry.
   */
  private Setup releaseRequestInDetail(String state) {
    ReleaseFixture f = releaseFixture(state);
    Project project = f.project();
    String estate = f.estateId();
    String service = f.serviceId();
    String estateFold = f.estateFold();
    String serviceFold = f.service().fold();
    String estateSummary = "Release the export across the suite";
    String serviceSummary = "Release the CSV export and the rounding fix";
    String repoId;
    String fold;
    String id;
    switch (state) {
      case A_RELEASE_REQUEST_AWAITING_APPROVAL -> {
        repoId = estate;
        fold = estateFold;
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.PENDING, 10, fold,
                row -> row.detail = "Waiting for a person to approve " + shortSha(fold));
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationsFresh(id, fold);
      }
      case A_RELEASE_REQUEST_WHOSE_DEPLOY_IS_HELD -> {
        repoId = estate;
        fold = estateFold;
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.PENDING, 10, fold,
                row -> {
                  row.detail = "Waiting for a person to approve " + shortSha(fold);
                  row.deployHold = true;
                  row.deployHoldBy = PERSON;
                  row.deployHoldAt = SEEDED_AT.plusSeconds(60L * 13);
                  row.deployHoldReason = "The export waits for the owner to try it first.";
                });
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationsFresh(id, fold);
      }
      case A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS -> {
        repoId = estate;
        fold = estateFold;
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.PENDING, 10, fold,
                row -> row.detail = "Waiting for a CI verdict for " + shortSha(fold));
        estateSources(id);
        phaseRun(id, estate, "RELEASE_REQUEST", "RUNNING", 11, null);
        automationsFresh(id, fold);
      }
      case AN_APPROVED_RELEASE_REQUEST -> {
        repoId = estate;
        fold = estateFold;
        id = releaseRow(project, estate, "contract-suite-app", estateSummary, State.READY, 10, fold, row -> {});
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationsFresh(id, fold);
        decision(
            id, fold, eu.wohlben.qits.projects.entity.ReleaseRequestApproval.Decision.APPROVED,
            "Read the diff: the pin moves to the export release.", 13);
      }
      case A_DECLINED_RELEASE_REQUEST -> {
        repoId = estate;
        fold = estateFold;
        String note = "The README promises an approval policy nobody has signed off yet.";
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.REJECTED, 10, fold,
                row -> row.detail = "Declined by " + PERSON + ": " + note);
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationsFresh(id, fold);
        decision(
            id, fold, eu.wohlben.qits.projects.entity.ReleaseRequestApproval.Decision.DECLINED,
            note, 13);
      }
      case A_RELEASED_RELEASE_REQUEST,
          A_RELEASED_RELEASE_REQUEST_THAT_PUBLISHED_AN_IMAGE,
          A_RELEASE_REQUEST_WHOSE_PUBLISH_FAILED -> {
        boolean image = state.equals(A_RELEASED_RELEASE_REQUEST_THAT_PUBLISHED_AN_IMAGE);
        boolean published = image || state.equals(A_RELEASED_RELEASE_REQUEST);
        repoId = service;
        fold = serviceFold;
        id =
            releaseRow(
                project, service, "contract-service", serviceSummary, State.RELEASED, 10, fold,
                row -> row.version = RELEASED_VERSION);
        serviceSources(id);
        verdict(project, service, "contract-service", id, fold, "SUCCESS", 12);
        phaseRun(id, service, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        String publishRun =
            phaseRun(id, service, "RELEASE", published ? "SUCCESS" : "FAILED", 14, 15);
        releasedTag(
            service, id, fold, publishRun,
            published
                ? eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.PublishState.PASSED
                : eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.PublishState.FAILED,
            published
                ? null
                : "The release run failed publishing the npm package: the registry refused the"
                    + " upload.");
        // What the tag declares and what qits-ci decided to publish at it.
        releaseGitHost
            .get()
            .treeFor(
                service,
                "refs/tags/" + RELEASED_VERSION,
                Map.of(
                    eu.wohlben.qits.projects.releasehost.RecordingReleaseGitHost.RELEASE_CONFIG,
                    eu.wohlben.qits.projects.releasehost.RecordingReleaseGitHost
                        .GATING_RELEASE_CONFIG,
                    DEPLOYMENTS_FILE,
                    DEPLOYMENTS));
        fakesTouched = true;
        if (published) {
          var decisions =
              new java.util.ArrayList<eu.wohlben.qits.projects.control.ReleaseDecisions.Decision>();
          if (image) {
            decisions.add(
                new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision(
                    "docker", "qits/contract-service", "published", null));
          }
          decisions.add(
              new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision(
                  "maven", "eu.wohlben.qits:contract-service", "published", null));
          decisions.add(
              new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision(
                  "npm", "@contract/service-golden-masters", "published", null));
          decisions.add(
              new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision(
                  "maven", "eu.wohlben.qits:contract-service-pacts", "unchanged", BASE_VERSION));
          releaseDecisions
              .get()
              .decisions(
                  decisions.toArray(
                      new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision[0]));
          deploymentRequests.get().answerStatus(UUID.randomUUID().toString(), "STARTING");
        } else {
          releaseDecisions
              .get()
              .decisions(
                  new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision(
                      "maven", "eu.wohlben.qits:contract-service", "published", null),
                  new eu.wohlben.qits.projects.control.ReleaseDecisions.Decision(
                      "npm", "@contract/service-golden-masters", "pending", null));
          deploymentRequests.get().answerNothingYet();
        }
      }
      case A_RELEASE_REQUEST_REJECTED_BY_ITS_BUILD -> {
        repoId = service;
        fold = serviceFold;
        String run = UUID.randomUUID().toString();
        id =
            releaseRow(
                project, service, "contract-service", serviceSummary, State.REJECTED, 10, fold,
                row -> {
                  row.rejectingRunId = run;
                  row.detail = "Run " + run + " finished FAILURE for " + fold;
                });
        serviceSources(id);
        // qits-2039: the ticket filed because the red verdict found nobody watching, as
        // ReleaseRequests.fileUnattendedGateTicket links it.
        String gateTicket = ticket(project, "Release request rejected by its build");
        String rejected = id;
        QuarkusTransaction.requiringNew()
            .run(
                () ->
                    ReleaseRequest.<ReleaseRequest>findById(rejected).gateTicketId = gateTicket);
        verdictOf(run, project, service, "contract-service", id, fold, "FAILURE", 12);
        phaseRunWithId(run, id, service, "RELEASE_REQUEST", "FAILED", 11, 12);
      }
      case A_RELEASE_REQUEST_HELD_BY_A_FAILED_AUTOMATION -> {
        // REJECTED by the automations since qits-1199, as the gate leaves it: the state keeps its
        // name because consumers' pacts name it, and a waiver of the fold reopens it.
        repoId = estate;
        fold = estateFold;
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.REJECTED, 10, fold,
                row -> {
                  row.rejectingGate = "automations";
                  row.detail =
                      "Estate pins failed at "
                          + shortSha(fold)
                          + "; push, re-run, or waive this fold";
                });
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationLedger.record(
            id,
            new eu.wohlben.qits.projects.control.AutomationLedger.Note(
                fold,
                eu.wohlben.qits.projects.control.AutomationLedger.State.FAILED,
                List.of(
                    automation(
                        "estate-pins", "Estate pins", "FAILED", fold,
                        "contract-service is pinned at a commit its main does not contain.",
                        new eu.wohlben.qits.projects.control.AutomationLedger.Failure(
                            2,
                            "registry.example.test/qits/maintenance:2026.101.90000",
                            1,
                            "error: contract-service: " + shortSha(serviceFold)
                                + " is not on main")),
                    automation("screenshot-baselines", "Screenshot baselines", "FRESH", fold, null, null)),
                "Estate pins failed",
                null));
      }
      case A_RELEASE_REQUEST_WITH_AN_AUTOMATION_THAT_DOES_NOT_APPLY -> {
        // One kind applies and runs; the other does not apply and says why. qits-maintenance
        // lists both, and the request waits for the one that applies.
        repoId = estate;
        fold = estateFold;
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.PENDING, 10, fold,
                row ->
                    row.detail =
                        "Waiting for automations at " + shortSha(fold) + ": Estate pins running");
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationLedger.record(
            id,
            new eu.wohlben.qits.projects.control.AutomationLedger.Note(
                fold,
                eu.wohlben.qits.projects.control.AutomationLedger.State.PENDING,
                List.of(
                    automation("estate-pins", "Estate pins", "RUNNING", fold, null, null),
                    new eu.wohlben.qits.projects.control.AutomationLedger.Automation(
                        "screenshot-baselines",
                        "Screenshot baselines",
                        eu.wohlben.qits.projects.control.AutomationLedger.NOT_APPLICABLE,
                        "the fold carries no package.json",
                        List.of(),
                        null,
                        null,
                        null,
                        null)),
                null,
                null));
      }
      case A_RELEASE_REQUEST_WITH_AN_AUTOMATION_CHECKED_BY_QA -> {
        // One kind runs before QA; QA checks the other (DEFERRED), which holds nothing. The far
        // side sends no sentence for it, so the request shows its own: "checked by QA".
        repoId = estate;
        fold = estateFold;
        id =
            releaseRow(
                project, estate, "contract-suite-app", estateSummary, State.PENDING, 10, fold,
                row ->
                    row.detail =
                        "Waiting for automations at " + shortSha(fold) + ": Estate pins running");
        estateSources(id);
        verdict(project, estate, "contract-suite-app", id, fold, "SUCCESS", 12);
        phaseRun(id, estate, "RELEASE_REQUEST", "SUCCESS", 11, 12);
        automationLedger.record(
            id,
            new eu.wohlben.qits.projects.control.AutomationLedger.Note(
                fold,
                eu.wohlben.qits.projects.control.AutomationLedger.State.PENDING,
                List.of(
                    automation("estate-pins", "Estate pins", "RUNNING", fold, null, null),
                    new eu.wohlben.qits.projects.control.AutomationLedger.Automation(
                        "screenshot-baselines",
                        "Screenshot baselines",
                        eu.wohlben.qits.projects.control.AutomationLedger.DEFERRED,
                        null,
                        List.of(),
                        null,
                        null,
                        null,
                        null)),
                null,
                null));
      }
      case A_WITHDRAWN_RELEASE_REQUEST -> {
        repoId = service;
        fold = serviceFold;
        id =
            releaseRow(
                project, service, "contract-service", serviceSummary, State.WITHDRAWN, 10, fold,
                row ->
                    row.detail =
                        "Withdrawn by " + PERSON + ": the export moves to next quarter's release");
        serviceSources(id);
        verdict(project, service, "contract-service", id, fold, "SUCCESS", 12);
        phaseRun(id, service, "RELEASE_REQUEST", "SUCCESS", 11, 12);
      }
      case A_CONFLICTED_RELEASE_REQUEST -> {
        repoId = service;
        fold = null;
        ServiceShas shas = f.service();
        id =
            releaseRow(
                project, service, "contract-service", serviceSummary, State.CONFLICTED, 10, null,
                row -> {
                  row.detail = "The sources cannot be folded: src/invoice.txt, README.md";
                  row.conflictDetail =
                      conflict(
                          row.backingBranch(),
                          new String[] {
                            "src/invoice.txt", "refs/heads/fix/rounding", shas.rounding(),
                            shas.base(), shas.export(), shas.rounding()
                          },
                          new String[] {
                            "README.md", "refs/heads/feature/export", shas.readme(),
                            shas.base(), null, shas.readme()
                          });
                });
        serviceSources(id);
      }
      case A_REFOLDED_RELEASE_REQUEST -> {
        repoId = service;
        fold = serviceFold;
        id =
            releaseRow(
                project, service, "contract-service", serviceSummary, State.READY, 10, fold,
                row -> {});
        serviceSources(id);
        verdict(project, service, "contract-service", id, fold, "SUCCESS", 12);
        phaseRun(id, service, "RELEASE_REQUEST", "SUCCESS", 11, 12);
      }
      default -> throw new IllegalArgumentException("No release request variant for " + state);
    }
    Map<String, String> params = new TreeMap<>();
    params.put("projectId", project.id);
    params.put("repositoryId", repoId);
    params.put("requestId", id);
    if (fold != null) {
      params.put("mergedSha", fold);
    }
    if (state.equals(A_RELEASE_REQUEST_AWAITING_APPROVAL)
        || state.equals(A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS)) {
      // A person decides these: the CLI's approve and decline send their qits CLI token.
      bearers.grantPerson(PERSON_CLI_BEARER, "dev");
      params.put("authorization", PERSON_CLI_BEARER);
    }
    return new Setup(Collections.unmodifiableMap(params), List.of(f.token()));
  }

  /**
   * {@link #A_RELEASE_REQUEST_WHOSE_FOLD_CARRIES_A_DEPENDENCY_BUMP}: contract-service released as
   * {@value #BASE_VERSION}, then {@code maintenance/bump} (one {@code bump(…): 2 dependencies}
   * commit moving two pins) and {@code feature/export} (an ordinary commit), folded by one octopus
   * merge on {@code release/fold}. contract-javalib is the project's own, so the releases it pulled
   * in are labelled with this project's slug; the ticket the first names is a ticket of the
   * project, the second's is unknown here. Every commit is seeded through {@link SeededGit}, so the
   * shas are the same on every run.
   */
  private Setup aReleaseRequestWhoseFoldCarriesADependencyBump() {
    String token = token();
    Project project = project(token, A_RELEASE_REQUEST_WHOSE_FOLD_CARRIES_A_DEPENDENCY_BUMP);
    String service =
        projectService
            .createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE, "contract")
            .repository()
            .id;
    String library =
        projectService
            .createRepository(project.id, null, "contract-javalib", RepositoryArchetype.LIBRARY, "contract")
            .repository()
            .id;
    seededRepos.add(service);
    seededRepos.add(library);
    String bump;
    String fold;
    try {
      SeededGit repo = SeededGit.init(gitWork, gitHost.fetchUrl(service));
      repo.write(
          Map.of(
              "README.md", "# contract-service\n\nInvoices for the contract project.\n",
              "service/pom.xml", "<project><version>2026.101.90000</version></project>\n"));
      repo.commit(1, "Import the invoice service");
      repo.tag(BASE_VERSION);
      repo.branch("maintenance/bump", "main");
      repo.write(Map.of("service/pom.xml", "<project><version>2026.101.95000</version></project>\n"));
      bump = repo.commit(2, "bump(contract-1): 2 dependencies");
      repo.branch("feature/export", "main");
      repo.write(Map.of("src/export.txt", "Export a quarter of invoices as CSV.\n"));
      repo.commit(3, "Add the CSV export");
      repo.branch("release/fold", "main");
      fold =
          repo.merge(
              4, "Release the dependency bump and the CSV export", "maintenance/bump",
              "feature/export");
      repo.push("main", "maintenance/bump", "feature/export", "release/fold");
      goCold(service);
    } catch (Exception e) {
      throw new IllegalStateException("Could not seed contract-service", e);
    }
    releaseGitHost.get().gatedTreeFor(service, "refs/heads/main", Map.of(DEPLOYMENTS_FILE, DEPLOYMENTS));
    activeBuilds.get().answer(java.util.Optional.of(0));
    String ticket = ticket(project, "Round totals half to even");
    String qualifiedId = qualified(project, ticket);
    String id =
        releaseRow(
            project, service, "contract-service", "Release the dependency bump and the CSV export",
            State.READY, 10, fold, row -> {});
    source(id, "main", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 9);
    source(id, "maintenance/bump", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 10);
    source(id, "feature/export", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 11);
    dependencyChangesTouched = true;
    dependencyChanges
        .get()
        .record(
            new eu.wohlben.qits.projects.control.DependencyChanges.Commit(
                bump,
                List.of(
                    new eu.wohlben.qits.projects.control.DependencyChanges.Dependency(
                        "maven",
                        "service/pom.xml",
                        "eu.wohlben.qits:contract-javalib",
                        "2026.101.90000",
                        "2026.101.95000",
                        "contract-javalib",
                        List.of(
                            new eu.wohlben.qits.projects.control.DependencyChanges.Version(
                                "2026.101.93000", "contract-javalib-rr-4", List.of(qualifiedId),
                                true),
                            new eu.wohlben.qits.projects.control.DependencyChanges.Version(
                                "2026.101.95000", "contract-javalib-rr-5",
                                List.of("retired-7"), true))),
                    new eu.wohlben.qits.projects.control.DependencyChanges.Dependency(
                        "maven",
                        "pom.xml",
                        "io.quarkus.platform:quarkus-bom",
                        "3.40.0",
                        "3.40.1",
                        null,
                        List.of()))));
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", service,
            "requestId", id,
            "mergedSha", fold,
            "bumpSha", bump,
            "qualifiedId", qualifiedId),
        List.of(token));
  }

  /**
   * <b>Gate 3 holding a request</b> (epic qits-897): the release fixture, with contract-service
   * upstream of contract-suite-app (the suite pins the service). contract-service's request has a
   * QA run RUNNING at its fold, so it is building; contract-suite-app's request is PENDING at its
   * fold with no QA verdict, held before QA with the upstream named. Its params are the held
   * request's ({@code requestId}, {@code mergedSha}, ...) plus {@code upstreamRequestId}, the
   * building request's uuid — what a person's override names (qits-914) — and the {@code
   * authorization} a person's qits CLI token is presented as.
   */
  private Setup aReleaseRequestHeldByAnUpstreamRelease() {
    ReleaseFixture f = releaseFixture(A_RELEASE_REQUEST_HELD_BY_AN_UPSTREAM_RELEASE);
    Project project = f.project();
    String estate = f.estateId();
    String service = f.serviceId();
    String estateFold = f.estateFold();
    String serviceFold = f.service().fold();
    String upstream =
        releaseRow(
            project, service, "contract-service", "Release the CSV export and the rounding fix",
            State.PENDING, 8, serviceFold,
            row -> row.detail = "Waiting for a CI verdict for " + shortSha(serviceFold));
    serviceSources(upstream);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var run = new eu.wohlben.qits.projects.entity.ReleasePipelineRun();
              run.runId = UUID.randomUUID().toString();
              run.releaseRequestId = upstream;
              run.repoId = service;
              run.phase = eu.wohlben.qits.projects.control.ReleasePipelineRuns.PHASE_RELEASE_REQUEST;
              run.status = "RUNNING";
              run.commitSha = serviceFold;
              run.startedAt = SEEDED_AT.plusSeconds(60L * 9);
              run.updatedAt = run.startedAt;
              run.persist();
            });
    String upstreamQualified =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>findById(upstream).qualifiedId);
    String id =
        releaseRow(
            project, estate, "contract-suite-app", "Release the export across the suite",
            State.PENDING, 10, estateFold,
            row -> row.detail = "Waiting for upstream releases: " + upstreamQualified);
    estateSources(id);
    automationsFresh(id, estateFold);
    // What is downstream of each: the suite of the service, nothing of the suite. The fake answers
    // a deciding read; the cache is primed for the display reads, which never ask.
    downstreamComponents.get().answerFor(service, java.util.Optional.of(List.of("contract-suite-app")));
    downstreamComponents.get().answerFor(estate, java.util.Optional.of(List.of()));
    downstreamTouched = true;
    upstreamClosures.record(service, List.of("contract-suite-app"));
    upstreamClosures.record(estate, List.of());
    bearers.grantPerson(PERSON_CLI_BEARER, "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("projectId", project.id);
    params.put("repositoryId", estate);
    params.put("requestId", id);
    params.put("mergedSha", estateFold);
    params.put("upstreamRequestId", upstream);
    params.put("authorization", PERSON_CLI_BEARER);
    return new Setup(Collections.unmodifiableMap(params), List.of(f.token()));
  }

  /**
   * The release list across a project (the landing app's release-requests page): three
   * repositories and one request in each state the default list shows — waiting for a person
   * (with a BLOCKING branch on it), ready, rejected by CI, unable to fold, failed at execution,
   * released and finalized. Each moved at its own minute, so the order is fixed. Params name the
   * request awaiting approval, which the page can withdraw — by uuid and by qualified id ({@code
   * requestQualifiedId}). No git is read: the shas are made up.
   */
  private Setup aProjectWithReleaseRequestsInEveryState() {
    String token = token();
    Project project = project(token, A_PROJECT_WITH_RELEASE_REQUESTS_IN_EVERY_STATE);
    String service =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE, "contract")
            .repository()
            .id;
    String frontend =
        projectService.createRepository(project.id, null, "contract-frontend", RepositoryArchetype.FRONTEND, "contract")
            .repository()
            .id;
    String estate =
        projectService.createRepository(project.id, null, "contract-suite-app", RepositoryArchetype.APP).repository().id;
    seededRepos.add(service);
    seededRepos.add(frontend);
    seededRepos.add(estate);
    releaseGitHost.get().gatedTreeFor(estate, "refs/heads/main", Map.of(SETTINGS_FILE, MANUAL_REVIEW));
    activeBuilds.get().answer(java.util.Optional.of(0));

    String finalized =
        releaseRow(
            project, service, "contract-service", "Release the invoice service", State.FINALIZED,
            1, madeUpSha(1), row -> row.version = "2026.101.100100");
    verdict(project, service, "contract-service", finalized, madeUpSha(1), "SUCCESS", 1);
    String released =
        releaseRow(
            project, frontend, "contract-frontend", "Release the invoice screens", State.RELEASED,
            2, madeUpSha(2), row -> row.version = "2026.101.100200");
    verdict(project, frontend, "contract-frontend", released, madeUpSha(2), "SUCCESS", 2);
    // The released one is deployed: its QA and publish runs are mirrored, its tag published and
    // went live, so the list answer draws its pipeline and every gate including the rollback one.
    releaseGitHost
        .get()
        .gatedTreeFor(frontend, "refs/heads/main", Map.of(DEPLOYMENTS_FILE, DEPLOYMENTS));
    phaseRun(released, frontend, "RELEASE_REQUEST", "SUCCESS", 2, 2);
    String publishRun = phaseRun(released, frontend, "RELEASE", "SUCCESS", 2, 3);
    liveTag(frontend, released, "2026.101.100200", madeUpSha(20), publishRun, 4);
    String failed =
        releaseRow(
            project, frontend, "contract-frontend", "Release the PDF download", State.FAILED, 3,
            madeUpSha(3),
            row -> {
              row.detail = "The release could not push its tag: the git host refused the push.";
              row.retryable = true;
            });
    verdict(project, frontend, "contract-frontend", failed, madeUpSha(3), "SUCCESS", 3);
    releaseRow(
        project, frontend, "contract-frontend", "Release the dark theme", State.CONFLICTED, 4, null,
        row -> {
          row.detail = "The sources cannot be folded: src/theme.css";
          row.conflictDetail =
              conflict(
                  row.backingBranch(),
                  new String[] {
                    "src/theme.css", "refs/heads/feature/dark-theme", madeUpSha(41),
                    madeUpSha(40), madeUpSha(42), madeUpSha(41)
                  });
        });
    String rejectingRun = UUID.randomUUID().toString();
    String rejected =
        releaseRow(
            project, service, "contract-service", "Release the CSV export", State.REJECTED, 5,
            madeUpSha(5),
            row -> {
              row.rejectingRunId = rejectingRun;
              row.detail = "Run " + rejectingRun + " finished FAILURE for " + madeUpSha(5);
            });
    verdictOf(rejectingRun, project, service, "contract-service", rejected, madeUpSha(5), "FAILURE", 5);
    String ready =
        releaseRow(
            project, service, "contract-service", "Release the rounding fix", State.READY, 6,
            madeUpSha(6), row -> {});
    verdict(project, service, "contract-service", ready, madeUpSha(6), "SUCCESS", 6);
    String waiting =
        releaseRow(
            project, estate, "contract-suite-app", "Release the export across the suite",
            State.PENDING, 7, madeUpSha(7),
            row -> row.detail = "Waiting for a person to approve " + shortSha(madeUpSha(7)));
    verdict(project, estate, "contract-suite-app", waiting, madeUpSha(7), "SUCCESS", 7);
    source(waiting, "main", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 6);
    source(
        waiting, "bump/contract-service", eu.wohlben.qits.projects.entity.ReleasePriority.BLOCKING, 7);
    // Two of its three automations are fresh and one is still running: "Automations 2/3".
    automationLedger.record(
        waiting,
        new eu.wohlben.qits.projects.control.AutomationLedger.Note(
            madeUpSha(7),
            eu.wohlben.qits.projects.control.AutomationLedger.State.PENDING,
            List.of(
                automation("estate-pins", "Estate pins", "FRESH", madeUpSha(7), null, null),
                automation(
                    "screenshot-baselines", "Screenshot baselines", "FRESH", madeUpSha(7), null, null),
                automation(
                    "entity-diagram",
                    "Entity diagram",
                    "PENDING",
                    madeUpSha(7),
                    "Run in flight",
                    null)),
            null,
            null));
    // The qualified id beside the uuid, for the project-scoped single read (qits-1203). Not
    // tokenized: the repository is new, so its first request is always contract-suite-app-rr-1.
    String waitingQualifiedId =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>findById(waiting).qualifiedId);
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", estate,
            "requestId", waiting,
            "requestQualifiedId", waitingQualifiedId),
        List.of(token));
  }

  /** A 40-hex sha no repository holds, for rows whose git is never read. */
  private static String madeUpSha(int n) {
    return String.format("%040x", n);
  }

  /** The house abbreviation ReleaseRequests uses in every sentence it writes. */
  private static String shortSha(String sha) {
    return sha.length() <= 10 ? sha : sha.substring(0, 10);
  }

  /**
   * A release request row written straight to the table, as {@link #request} does: driving it
   * through the gates would make the fixture depend on the state machine's timing.
   */
  private String releaseRow(
      Project project,
      String repoId,
      String repoName,
      String summary,
      State state,
      int minute,
      String mergedSha,
      java.util.function.Consumer<ReleaseRequest> more) {
    Instant when = SEEDED_AT.plusSeconds(60L * minute);
    String id =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row = new ReleaseRequest();
                  row.id = UUID.randomUUID().toString();
                  row.repoId = repoId;
                  row.projectId = project.id;
                  row.repoName = repoName;
                  row.state = state;
                  row.mergedSha = mergedSha;
                  row.createdAt = when;
                  row.armedAt = when;
                  row.updatedAt = when;
                  // Named first, so a customizer that reads the backing branch sees it.
                  row.name(releaseRequestNumbers.next(row.repoId));
                  more.accept(row);
                  row.persist();
                  seededParticipant(row.id, when);
                  return row.id;
                });
    seededRequests.add(id);
    return id;
  }

  /**
   * The soft feature freeze (epic qits-1580): contract-service's active request holds {@code main}
   * and three counted branches — the platform's threshold, since neither the project nor the
   * repository declares one ({@code featureFreeze.source} PLATFORM), so it is frozen — and the
   * request queued behind it holds {@code main} and a fourth, PENDING, unfolded, saying what it waits
   * for. No source joined past the freeze, so every {@code explicitJoin} is false. Rows written
   * straight to the table at fixed minutes, as the other list states write theirs: the {@code
   * feature} flags are what a source was stamped with when it was added, and the active one is
   * not folded yet either, so no gate read depends on the state machine's timing. {@code requestId}
   * names the frozen request, {@code queuedRequestId} and {@code queuedRequestQualifiedId} the queued
   * one.
   */
  private Setup aFrozenReleaseRequestWithAQueuedNextRequest() {
    String token = token();
    Project project = project(token, A_FROZEN_RELEASE_REQUEST_WITH_A_QUEUED_NEXT_REQUEST);
    String repoId =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE).repository().id;
    seededRepos.add(repoId);
    String active =
        releaseRow(
            project, repoId, "contract-service", "Release the CSV export", State.PENDING, 1, null,
            row -> {});
    source(active, "main", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 2, false);
    source(active, "ticket/contract-11", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 3, true);
    source(active, "ticket/contract-12", eu.wohlben.qits.projects.entity.ReleasePriority.HIGH, 4, true);
    source(active, "epic/contract-13", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 5, true);
    String activeQualifiedId =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>findById(active).qualifiedId);
    String queued =
        releaseRow(
            project, repoId, "contract-service", "Release the PDF export", State.PENDING, 6, null,
            row -> {
              row.queuedBehind = active;
              row.detail =
                  eu.wohlben.qits.projects.control.ReleaseRequests.queuedDetail(activeQualifiedId);
            });
    source(queued, "main", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 7, false);
    source(queued, "ticket/contract-14", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 8, true);
    String queuedQualifiedId =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>findById(queued).qualifiedId);
    // A move out of the frozen request (qits-1665) refolds it: the fold is scripted, so the
    // recorded answer names the same sha on every run.
    mergerTouched = true;
    merger
        .get()
        .answer(
            eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
                SCRIPTED_FOLD, List.of()));
    return new Setup(
        params(
            "projectId",
            project.id,
            "repositoryId",
            repoId,
            "requestId",
            active,
            "queuedRequestId",
            queued,
            "queuedRequestQualifiedId",
            queuedQualifiedId),
        List.of(token));
  }

  /** The suite request's branches: main, the bump (urgent) and the README change (not). */
  private void estateSources(String requestId) {
    source(requestId, "main", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 9);
    source(
        requestId, "bump/contract-service", eu.wohlben.qits.projects.entity.ReleasePriority.HIGH, 10);
    source(requestId, "docs/approval", eu.wohlben.qits.projects.entity.ReleasePriority.LOW, 11);
  }

  /** The service request's branches: main, the export (urgent) and the rounding fix. */
  private void serviceSources(String requestId) {
    source(requestId, "main", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 9);
    source(requestId, "feature/export", eu.wohlben.qits.projects.entity.ReleasePriority.HIGH, 10);
    source(requestId, "fix/rounding", eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 11);
  }

  private void source(
      String requestId, String branch, eu.wohlben.qits.projects.entity.ReleasePriority priority, int minute) {
    source(requestId, branch, priority, minute, false);
  }

  /** A named source stamped {@code feature} (epic qits-1580), as a classification would have. */
  private void source(
      String requestId,
      String branch,
      eu.wohlben.qits.projects.entity.ReleasePriority priority,
      int minute,
      boolean feature) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var source = new eu.wohlben.qits.projects.entity.ReleaseRequestSource();
              source.id = UUID.randomUUID().toString();
              source.requestId = requestId;
              source.kind = eu.wohlben.qits.projects.entity.ReleaseRequestSource.Kind.BRANCH;
              source.name = branch;
              source.priority = priority;
              source.addedAt = SEEDED_AT.plusSeconds(60L * minute);
              source.addedBy = SEEDER;
              source.feature = feature;
              source.persist();
            });
  }

  /** qits-ci's verdict about the fold, in the build-status ledger. */
  private void verdict(
      Project project, String repoId, String repoName, String requestId, String sha, String status, int minute) {
    verdictOf(UUID.randomUUID().toString(), project, repoId, repoName, requestId, sha, status, minute);
  }

  private void verdictOf(
      String runId,
      Project project,
      String repoId,
      String repoName,
      String requestId,
      String sha,
      String status,
      int minute) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              CommitBuildStatus verdict = new CommitBuildStatus();
              verdict.runId = runId;
              verdict.repoId = repoId;
              verdict.projectId = project.id;
              verdict.repoName = repoName;
              verdict.branch =
                  ReleaseRequest.<ReleaseRequest>findByIdOptional(requestId)
                      .map(ReleaseRequest::backingBranch)
                      .orElse(ReleaseRequest.BACKING_BRANCH_PREFIX + requestId);
              verdict.commitSha = sha;
              verdict.status = status;
              verdict.finishedAt = SEEDED_AT.plusSeconds(60L * minute);
              verdict.persist();
            });
    seededVerdicts.add(runId);
  }

  /** A phase run as qits-ci reported it; {@code finished} null for one still running. */
  private String phaseRun(
      String requestId, String repoId, String phase, String status, int started, Integer finished) {
    return phaseRunWithId(
        UUID.randomUUID().toString(), requestId, repoId, phase, status, started, finished);
  }

  private String phaseRunWithId(
      String runId,
      String requestId,
      String repoId,
      String phase,
      String status,
      int started,
      Integer finished) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var run = new eu.wohlben.qits.projects.entity.ReleasePipelineRun();
              run.runId = runId;
              run.releaseRequestId = requestId;
              run.repoId = repoId;
              run.phase = phase;
              run.status = status;
              run.startedAt = SEEDED_AT.plusSeconds(60L * started);
              run.finishedAt = finished == null ? null : SEEDED_AT.plusSeconds(60L * finished);
              run.updatedAt = SEEDED_AT.plusSeconds(60L * (finished == null ? started : finished));
              run.persist();
            });
    return runId;
  }

  /** A person's decision about the fold. */
  private void decision(
      String requestId,
      String fold,
      eu.wohlben.qits.projects.entity.ReleaseRequestApproval.Decision decision,
      String note,
      int minute) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var approval = new eu.wohlben.qits.projects.entity.ReleaseRequestApproval();
              approval.id = UUID.randomUUID().toString();
              approval.requestId = requestId;
              approval.mergedSha = fold;
              approval.decision = decision;
              approval.actor = PERSON;
              approval.note = note;
              approval.decidedAt = SEEDED_AT.plusSeconds(60L * minute);
              approval.persist();
            });
  }

  /** The request's own released tag, not yet merged to main. */
  private void releasedTag(
      String repoId,
      String requestId,
      String releasedSha,
      String publishRunId,
      eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.PublishState publish,
      String publishDetail) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var tag = new eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge();
              tag.id = UUID.randomUUID().toString();
              tag.repoId = repoId;
              tag.tagName = RELEASED_VERSION;
              tag.releasedSha = releasedSha;
              tag.releaseRequestId = requestId;
              tag.releasedAt = SEEDED_AT.plusSeconds(60L * 13);
              tag.publishState = publish;
              tag.publishDetail = publishDetail;
              tag.publishRunId = publishRunId;
              tag.persist();
            });
  }

  /** A released tag that published and went live, not yet merged to main. */
  private void liveTag(
      String repoId, String requestId, String version, String releasedSha, String publishRunId, int minute) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var tag = new eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge();
              tag.id = UUID.randomUUID().toString();
              tag.repoId = repoId;
              tag.tagName = version;
              tag.releasedSha = releasedSha;
              tag.releaseRequestId = requestId;
              tag.releasedAt = SEEDED_AT.plusSeconds(60L * minute);
              tag.publishState =
                  eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.PublishState.PASSED;
              tag.publishRunId = publishRunId;
              tag.deploymentActiveAt = SEEDED_AT.plusSeconds(60L * (minute + 1));
              tag.persist();
            });
  }

  /** Every automation fresh at the fold: the gate passed. */
  private void automationsFresh(String requestId, String fold) {
    automationLedger.record(
        requestId,
        new eu.wohlben.qits.projects.control.AutomationLedger.Note(
            fold,
            eu.wohlben.qits.projects.control.AutomationLedger.State.FRESH,
            List.of(
                automation("estate-pins", "Estate pins", "FRESH", fold, null, null),
                automation("screenshot-baselines", "Screenshot baselines", "FRESH", fold, null, null)),
            null,
            null));
  }

  private static eu.wohlben.qits.projects.control.AutomationLedger.Automation automation(
      String kind,
      String label,
      String state,
      String fold,
      String detail,
      eu.wohlben.qits.projects.control.AutomationLedger.Failure failure) {
    return new eu.wohlben.qits.projects.control.AutomationLedger.Automation(
        kind,
        label,
        state,
        detail,
        List.of("bump-" + UUID.randomUUID()),
        "maintenance/" + kind,
        fold,
        SEEDED_AT.plusSeconds(60L * 12),
        failure);
  }

  /**
   * The conflict a CONFLICTED row carries, as the fold wrote it: per path {@code {path, head,
   * headSha, base, ours, theirs}}, every one a file conflict on content. A null side is a deletion.
   */
  private static String conflict(String target, String[]... paths) {
    var node = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    node.put("target", target);
    var conflicts = node.putArray("conflicts");
    for (String[] p : paths) {
      var entry = conflicts.addObject();
      entry.put("path", p[0]);
      entry.put("head", p[1]);
      entry.put("headSha", p[2]);
      entry.put("reason", "content");
      entry.put("kind", "file");
      entry.put("base", p[3]);
      entry.put("ours", p[4]);
      entry.put("theirs", p[5]);
    }
    return node.toString();
  }

  private void request(
      Project project,
      String repoId,
      String repoName,
      String summary,
      ReleaseRequest.State state,
      int minute,
      String ciVerdict) {
    Instant when = SEEDED_AT.plusSeconds(60L * minute);
    // A folded request has a sha; qits-ci's verdict for it lives in the ledger, keyed by that sha.
    String sha = ciVerdict == null ? null : String.format("%040d", minute);
    String id =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  ReleaseRequest row = new ReleaseRequest();
                  row.id = UUID.randomUUID().toString();
                  row.repoId = repoId;
                  row.projectId = project.id;
                  row.repoName = repoName;
                  row.state = state;
                  if (state == ReleaseRequest.State.CONFLICTED) {
                    row.conflictDetail = "package.json: both branches changed it";
                    row.detail = "The sources cannot be folded.";
                  }
                  if (state == ReleaseRequest.State.RELEASED
                      || state == ReleaseRequest.State.FINALIZED) {
                    row.version = "2026.101." + (100000 + minute);
                  }
                  row.mergedSha = sha;
                  row.createdAt = when;
                  row.armedAt = when;
                  row.updatedAt = when;
                  row.name(releaseRequestNumbers.next(row.repoId));
                  row.persist();
                  seededParticipant(row.id, when);
                  if (ciVerdict != null) {
                    CommitBuildStatus verdict = new CommitBuildStatus();
                    verdict.runId = UUID.randomUUID().toString();
                    verdict.repoId = repoId;
                    verdict.projectId = project.id;
                    verdict.repoName = repoName;
                    verdict.branch = row.backingBranch();
                    verdict.commitSha = sha;
                    verdict.status = ciVerdict;
                    verdict.finishedAt = when;
                    verdict.persist();
                    seededVerdicts.add(verdict.runId);
                  }
                  return row.id;
                });
    seededRequests.add(id);
  }

  private String ticket(Project project, String title) {
    return create(
        Archetype.TICKET,
        project,
        EntityWrite.ticket(title, "Seeded work.", null, "BUG", null).withAcceptanceCriteria(TestCriteria.CRITERIA));
  }

  private String create(Archetype archetype, Project project, EntityWrite write) {
    return work.create(archetype, project.id, write, SEEDER).entity().id;
  }

  /** {@code repoName} for the name lookup, which answers the same 404 for either half missing. */
  private Setup noProjectWithTheGivenId() {
    return new Setup(
        params("projectId", UUID.randomUUID().toString(), "repoName", "contract-service"),
        List.of());
  }

  private Setup noRepositoryWithTheGivenId() {
    return new Setup(params("repositoryId", UUID.randomUUID().toString()), List.of());
  }

  // --- round 2 of qits-1149: the states other services' and the CLI's pacts asked for ----------

  /**
   * The pins answer the process's own boot config, so nothing is seeded. The versions are the
   * pinned agent and refinement images, which move with every dependency bump: they are reported
   * as unique tokens, so the recording freezes them and does not churn on a bump.
   */
  private Setup anAgentLaunchImageInUse() {
    List<String> versions =
        java.util.stream.Stream.of(
                agentContainers.imageVersion(),
                eu.wohlben.qits.workspacedaemon.protocol.WorkspaceImage.VERSION)
            .filter(version -> version != null && !version.isBlank())
            .distinct()
            .toList();
    return new Setup(params(), versions);
  }

  /**
   * A project, and a bare the git host serves under a storage id this service has never seen —
   * what the bootstrap leaves before it adopts. {@code repositoryId} is that storage id (it carries
   * the unique token), {@code repoName} the name to register it under.
   */
  private Setup aProjectAndAnUnadoptedRepositoryOnTheGitHost() {
    String token = token();
    Project project = project(token, A_PROJECT_AND_AN_UNADOPTED_REPOSITORY_ON_THE_GIT_HOST);
    // The estate's wrapper is backed up to a forge, and the url the bootstrap hands over is judged
    // against it (qits-3432): a twin on that forge, in the wrapper's organisation.
    repositoryService.attachBackupRemote(
        projectService.findWrapper(project.id).orElseThrow().id,
        "https://forge.example.test/contract/" + project.slug + "-" + project.slug + ".git");
    String storageId = "contract-" + token + "-events-service";
    gitHostRepositories.ensure(storageId, "main");
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", storageId,
            "repoName", "contract-events-service"),
        List.of(token));
  }

  /** A project and its wrapper, and nothing else: the create door adds the first component. */
  private Setup aProjectToCreateARepositoryIn() {
    String token = token();
    Project project = project(token, A_PROJECT_TO_CREATE_A_REPOSITORY_IN);
    return new Setup(params("projectId", project.id), List.of(token));
  }

  /**
   * contract-service with no open release request. The fold is the merger fake's, scripted to a
   * fixed sha, and a CI run is reported in flight so the gate holds the new request PENDING rather
   * than releasing it inside the call.
   */
  private Setup aRepositoryWithABranchToRelease() {
    String token = token();
    Project project = project(token, A_REPOSITORY_WITH_A_BRANCH_TO_RELEASE);
    String repoId = releasableRepository(project);
    return new Setup(params("projectId", project.id, "repositoryId", repoId), List.of(token));
  }

  /**
   * contract-service's open request for {@code feature/export}, opened through the domain as the
   * create door opens one. Adding {@code fix/rounding} re-folds to a second scripted sha.
   */
  private Setup aReleaseRequestOpenToAnotherBranch() {
    String token = token();
    Project project = project(token, A_RELEASE_REQUEST_OPEN_TO_ANOTHER_BRANCH);
    String repoId = releasableRepository(project);
    String requestId =
        releaseRequests.request(repoId, "feature/export", SEEDER, null).id();
    merger
        .get()
        .answer(
            eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
                SCRIPTED_REFOLD, List.of(SCRIPTED_FOLD)));
    return new Setup(
        params("projectId", project.id, "repositoryId", repoId, "requestId", requestId),
        List.of(token));
  }

  /** contract-service, the merger scripted and a CI run in flight; see the two states above. */
  private String releasableRepository(Project project) {
    String repoId =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE).repository().id;
    requestRepos.add(repoId);
    mergerTouched = true;
    merger
        .get()
        .answer(
            eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
                SCRIPTED_FOLD, List.of()));
    activeBuilds.get().answer(java.util.Optional.of(1));
    // The two branches the states' asks name are on the git host (qits-2365): a door asks it first,
    // and a branch it does not hold is answered with a sentence these recordings do not pin.
    for (String branch : List.of("feature/export", "fix/rounding")) {
      releaseGitHost.get().headOf(repoId, branch, SCRIPTED_FOLD);
    }
    return repoId;
  }

  /**
   * Three requests of contract-service, rows written straight to the table at fixed minutes: one
   * released and merged to main since (FINALIZED, its tag's {@code mergedAt} set), one RELEASED
   * whose tag has not reached main yet, and a WITHDRAWN one. {@code ?state=RELEASED} narrows to the
   * released one; {@code ?state=all} answers all three, newest first. Both states seed this.
   */
  private Setup aRepositoryWithReleases(String state) {
    String token = token();
    Project project = project(token, state);
    String repoId =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE).repository().id;
    seededRepos.add(repoId);
    String merged =
        releaseRow(
            project, repoId, "contract-service", "Release the CSV export", State.FINALIZED, 1,
            SCRIPTED_FOLD, row -> row.version = "2026.101.100100");
    mergedTag(repoId, merged, "2026.101.100100", "5eed5eed5eed5eed5eed5eed5eed5eed5eed0101", 2, 3);
    String released =
        releaseRow(
            project, repoId, "contract-service", "Release the rounding fix", State.RELEASED, 4,
            SCRIPTED_REFOLD, row -> row.version = "2026.101.100400");
    liveTag(repoId, released, "2026.101.100400", "5eed5eed5eed5eed5eed5eed5eed5eed5eed0104", null, 5);
    releaseRow(
        project, repoId, "contract-service", "Release the README", State.WITHDRAWN, 6, null,
        row -> row.detail = "Withdrawn: the README moves to the next release.");
    return new Setup(params("projectId", project.id, "repositoryId", repoId), List.of(token));
  }

  /**
   * qits-maintenance's history read (qits-1156): a release whose tag was cut and whose publish run
   * was still running when a new request overtook it. The overtaken request is OBSOLETE, names its
   * successor, keeps its version and its mirrored runs (QA green, publish still RUNNING), and its
   * tag row is abandoned as {@code ReleaseRequests.obsolete} leaves it. The successor is still
   * pending. No git is read: the shas are made up.
   */
  private Setup aTaggedReleaseObsoletedMidPublish() {
    String token = token();
    Project project =
        project(token, A_REPOSITORY_WITH_A_TAGGED_RELEASE_WHOSE_REQUEST_WENT_OBSOLETE_MID_PUBLISH);
    String repoId =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE).repository().id;
    seededRepos.add(repoId);
    String successor =
        releaseRow(
            project, repoId, "contract-service", "Release the rounding fix", State.PENDING, 3,
            madeUpSha(3), row -> {});
    String successorQualifiedId =
        QuarkusTransaction.requiringNew().call(() -> ReleaseRequest.<ReleaseRequest>findById(successor).qualifiedId);
    String obsolete =
        releaseRow(
            project, repoId, "contract-service", "Release the CSV export", State.OBSOLETE, 1,
            madeUpSha(1),
            row -> {
              row.version = "2026.101.100100";
              row.supersededBy = successor;
              row.detail =
                  "Superseded by release request "
                      + successorQualifiedId
                      + ", which folds 2026.101.100100 in and releases past it";
            });
    phaseRun(obsolete, repoId, "RELEASE_REQUEST", "SUCCESS", 1, 1);
    String publishRun = phaseRun(obsolete, repoId, "RELEASE", "RUNNING", 2, null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var tag = new eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge();
              tag.id = UUID.randomUUID().toString();
              tag.repoId = repoId;
              tag.tagName = "2026.101.100100";
              tag.releasedSha = madeUpSha(10);
              tag.releaseRequestId = obsolete;
              tag.releasedAt = SEEDED_AT.plusSeconds(60L * 2);
              tag.publishState =
                  eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.PublishState.PENDING;
              tag.publishRunId = publishRun;
              tag.abandonedAt = SEEDED_AT.plusSeconds(60L * 3);
              tag.persist();
            });
    // qits-2039: the ticket both requests carry, so each names its work item; the successor took
    // the branch over when it overtook the obsolete request.
    String ticketBranch =
        "ticket/" + qualified(project, ticket(project, "Export the invoices as CSV"));
    source(obsolete, ticketBranch, eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 1, true);
    source(successor, ticketBranch, eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 3, true);
    String obsoleteQualifiedId =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>findById(obsolete).qualifiedId);
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", repoId,
            "requestId", obsolete,
            "requestQualifiedId", obsoleteQualifiedId),
        List.of(token));
  }

  /** See {@link #A_RELEASED_REQUEST_WHOSE_DEPLOY_IS_HELD_FOR_A_TICKET}. */
  private Setup aReleasedRequestWhoseDeployIsHeldForATicket() {
    String token = token();
    Project project = project(token, A_RELEASED_REQUEST_WHOSE_DEPLOY_IS_HELD_FOR_A_TICKET);
    String repoId =
        projectService
            .createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE)
            .repository()
            .id;
    seededRepos.add(repoId);
    String ticket = qualified(project, ticket(project, "Export the invoices as CSV"));
    String released =
        releaseRow(
            project, repoId, "contract-service", "Release the CSV export", State.RELEASED, 4,
            SCRIPTED_FOLD,
            row -> {
              row.version = "2026.101.100400";
              row.deployHold = true;
              row.deployHoldBy = PERSON;
              row.deployHoldAt = SEEDED_AT.plusSeconds(60L * 3);
              row.deployHoldReason = "Waiting for the owner to try it first.";
            });
    source(released, "ticket/" + ticket, eu.wohlben.qits.projects.entity.ReleasePriority.MEDIUM, 2);
    liveTag(repoId, released, "2026.101.100400", "5eed5eed5eed5eed5eed5eed5eed5eed5eed0104", null, 5);
    String releasedQualifiedId =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>findById(released).qualifiedId);
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", repoId,
            "requestId", released,
            "requestQualifiedId", releasedQualifiedId,
            "qualifiedId", ticket),
        List.of(token));
  }

  /** A released tag that reached main at the given minute. */
  private void mergedTag(
      String repoId, String requestId, String version, String releasedSha, int minute, int mergedMinute) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var tag = new eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge();
              tag.id = UUID.randomUUID().toString();
              tag.repoId = repoId;
              tag.tagName = version;
              tag.releasedSha = releasedSha;
              tag.releaseRequestId = requestId;
              tag.releasedAt = SEEDED_AT.plusSeconds(60L * minute);
              tag.publishState =
                  eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge.PublishState.PASSED;
              tag.mergedAt = SEEDED_AT.plusSeconds(60L * mergedMinute);
              tag.persist();
            });
  }

  /**
   * A REPORTED ticket an agent works on: the agent-waiting frame is keyed by {@code ticketId}, the
   * entity id the workspace holds, and {@code qualifiedId} names the same ticket.
   */
  private Setup aTicketWithADispatchedAgent() {
    String token = token();
    Project project = project(token, A_TICKET_WITH_A_DISPATCHED_AGENT);
    String ticket = ticket(project, "Export waits on a question nobody answered");
    return new Setup(
        params("projectId", project.id, "qualifiedId", qualified(project, ticket), "ticketId", ticket),
        List.of(token));
  }

  /**
   * One project whose contract-service carries six release tags on six commits of 2026-01-01:
   * {@code 2026.101.110000} is older than the five newest, pinned by nothing and in no gitlink (the
   * wrapper pins the template commit the seeded history replaced), so a run takes it.
   *
   * <p><b>This state empties the projects tables first</b>, as {@code PlatformStateReset} does
   * before every test method: the collection judges every repository in the database, and its
   * answer counts them, so only an otherwise empty database makes it the same on every run.
   */
  private Setup repositoriesWithDecommissionableTags() {
    new eu.wohlben.qits.projects.testsupport.PlatformStateReset().beforeEach(null);
    String token = token();
    Project project = project(token, REPOSITORIES_WITH_DECOMMISSIONABLE_TAGS);
    String repoId =
        projectService.createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE).repository().id;
    try {
      SeededGit repo = SeededGit.init(gitWork, gitHost.fetchUrl(repoId));
      for (int i = 1; i <= 6; i++) {
        repo.write(Map.of("CHANGELOG.md", "Release " + i + ".\n"));
        repo.commit(i, "Release " + i);
        repo.tag("2026.101.1" + i + "0000");
      }
      repo.push("main");
      goCold(repoId);
    } catch (Exception e) {
      throw new IllegalStateException("Could not seed the tagged repository", e);
    }
    return new Setup(params("projectId", project.id, "repositoryId", repoId), List.of(token));
  }

  /** The backup twins {@link #aRepositoryWhoseBackupTwinHoldsUnrelatedHistory} made, by repository. */
  private final Map<String, java.nio.file.Path> backupTwins = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * See {@link #A_REPOSITORY_WHOSE_BACKUP_TWIN_HOLDS_UNRELATED_HISTORY}. Both sides are written by
   * {@link SeededGit}, so our main and the twin's seed are the same shas on every run, and the
   * recorded {@code twinShaBefore} and {@code pushedSha} are fixed values rather than frozen ones.
   * The twin's path is the row's {@code url}, which no recorded answer carries.
   */
  private Setup aRepositoryWhoseBackupTwinHoldsUnrelatedHistory() {
    String token = token();
    Project project = project(token, A_REPOSITORY_WHOSE_BACKUP_TWIN_HOLDS_UNRELATED_HISTORY);
    String repoId =
        projectService
            .createRepository(project.id, null, "contract-javalib", RepositoryArchetype.LIBRARY)
            .repository()
            .id;
    try {
      SeededGit ours = SeededGit.init(gitWork, gitHost.fetchUrl(repoId));
      ours.write(Map.of("README.md", "# contract-javalib\n\nShared invoice types.\n"));
      ours.commit(1, "Import the invoice types");
      ours.push("main");
      goCold(repoId);

      java.nio.file.Path twin =
          java.nio.file.Files.createTempDirectory("contract-backup-twin").resolve("contract-javalib.git");
      backupTwins.put(repoId, twin);
      gitWork.exec(twin.getParent().toFile(), "git", "init", "-q", "--bare", twin.toString());
      SeededGit forge = SeededGit.init(gitWork, twin.toString());
      forge.write(Map.of("README.md", "# contract-javalib\n"));
      forge.commit(2, "Initial commit");
      forge.push("main");
    } catch (Exception e) {
      throw new IllegalStateException("Could not seed the repository and its backup twin", e);
    }
    java.nio.file.Path twin = backupTwins.get(repoId);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Repository row = Repository.findById(repoId);
              row.url = twin.toString();
              row.mainBranch = "main";
            });
    bearers.grantPerson(PERSON_CLI_BEARER, "dev");
    return new Setup(
        params(
            "projectId", project.id,
            "repositoryId", repoId,
            "authorization", PERSON_CLI_BEARER),
        List.of(token));
  }

  /** Deletes the twins and the reset rows {@link #aRepositoryWhoseBackupTwinHoldsUnrelatedHistory} left. */
  private void deleteBackupTwins() {
    if (backupTwins.isEmpty()) {
      return;
    }
    Map<String, java.nio.file.Path> twins = Map.copyOf(backupTwins);
    backupTwins.clear();
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eu.wohlben.qits.projects.entity.RepositoryBackupReset.delete(
                    "repositoryId in ?1", List.copyOf(twins.keySet())));
    for (java.nio.file.Path twin : twins.values()) {
      try (var paths = java.nio.file.Files.walk(twin.getParent())) {
        for (java.nio.file.Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
          java.nio.file.Files.deleteIfExists(path);
        }
      } catch (java.io.IOException e) {
        // A twin left behind is litter in the temp directory, never a failed state.
      }
    }
  }

  // --- qits-1934: every remaining operation recorded -------------------------------------------

  /**
   * Seeds nothing: {@code slug} is {@code contract-<token>}, a slug no project holds, for the
   * create door. The project the door creates is deleted again by {@link #cleanUp()}.
   */
  private Setup aProjectSlugThatNamesNoProject() {
    String token = token();
    String slug = "contract-" + token;
    createdSlugs.add(slug);
    return new Setup(params("slug", slug), List.of(token));
  }

  /**
   * A project, with the edge's domain configured for the desk's spec and qits-system's lease fake
   * and the desk token fake fresh: the ensure door creates the desk and its lease answers QUEUED.
   * The pinned daemon version moves with every bump, so it is a unique token. {@link #cleanUp()}
   * removes the desk and resets both fakes and the domain.
   */
  private Setup aProjectWhoseFrontDeskCanBeLeased() {
    String token = token();
    Project project = project(token, A_PROJECT_WHOSE_FRONT_DESK_CAN_BE_LEASED);
    systemLeases.get().reset();
    frontDeskTokens.get().reset();
    agentContainers.domainOverride(FRONT_DESK_DOMAIN);
    leasedDesk = project.id;
    List<String> tokens = new ArrayList<>(List.of(token));
    String version = agentContainers.imageVersion();
    if (version != null && !version.isBlank()) {
      tokens.add(version);
    }
    return new Setup(params("projectId", project.id), tokens);
  }

  /** {@link #UNKNOWN_REFINEMENT_ID}: deliberately not a sequence param, it is no room's. */
  private Setup noRefinementWithTheGivenId() {
    return new Setup(params("refinementId", UNKNOWN_REFINEMENT_ID), List.of());
  }

  /**
   * A REPORTED ticket whose refinement room holds one saved prompt draft: its content a small
   * well-formed JSON document, no serialized prompt. The room is the {@code refinementId} sequence
   * param, as in {@link #aTicketWithADesign}.
   */
  private Setup aRefinementRoomWithAPromptDraft() {
    resetDispatchPorts();
    String token = token();
    Project project = project(token, A_REFINEMENT_ROOM_WITH_A_PROMPT_DRAFT);
    String ticket =
        create(
            Archetype.TICKET,
            project,
            EntityWrite.ticket(
                    "Export invoices as CSV",
                    "The accountants copy every invoice by hand at the quarter's close.",
                    "Add a CSV export to the invoice list.",
                    "IMPROVEMENT",
                    null)
                .withAcceptanceCriteria(TestCriteria.CRITERIA));
    long room = refinements.findOrCreate(ticket).id;
    drafts.save(
        room,
        "{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\",\"text\":\"Add the CSV export.\"}]}",
        null);
    return new Setup(
        params(
            "projectId", project.id,
            "qualifiedId", qualified(project, ticket),
            "refinementId", Long.toString(room),
            "ticketId", ticket),
        List.of(token),
        List.of("refinementId"));
  }

  /**
   * {@link #aRepositoryExists}'s repository, whose main's {@code .config/qits/repository.yml}
   * already says {@code archived: true} (the release git host fake, staged for this repository
   * alone): the archive door answers 200 {@code unchanged} and opens nothing.
   */
  private Setup aRepositoryWhoseMainAlreadySaysItIsArchived() {
    String token = token();
    Project project = project(token, A_REPOSITORY_WHOSE_MAIN_ALREADY_SAYS_IT_IS_ARCHIVED);
    String repoId =
        projectService
            .createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE)
            .repository()
            .id;
    releaseGitHost
        .get()
        .gatedTreeFor(
            repoId,
            "refs/heads/main",
            Map.of(".config/qits/repository.yml", "repository:\n  archived: true\n"));
    return new Setup(
        params("projectId", project.id, "repositoryId", repoId, "repoName", "contract-service"),
        List.of(token));
  }

  /**
   * {@link #aRepositoryExists}'s repository with one {@code repository_backup_reset} row: an
   * UNRELATED_RESET between two fixed shas, decided by {@code dev} at a fixed instant. Deleted by
   * {@link #cleanUp()}.
   */
  private Setup aRepositoryWhoseBackupTwinWasReset() {
    String token = token();
    Project project = project(token, A_REPOSITORY_WHOSE_BACKUP_TWIN_WAS_RESET);
    String repoId =
        projectService
            .createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE)
            .repository()
            .id;
    seededResets.add(repoId);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var reset = new eu.wohlben.qits.projects.entity.RepositoryBackupReset();
              reset.id = UUID.randomUUID().toString();
              reset.repositoryId = repoId;
              reset.decidedBy = DEV_USER;
              reset.decidedAt = SEEDED_AT;
              reset.reason = "The forge seeded the twin with a README commit of its own.";
              reset.kind = eu.wohlben.qits.projects.entity.BackupResetKind.UNRELATED_RESET;
              reset.twinShaBefore = madeUpSha(1885);
              reset.pushedSha = madeUpSha(1886);
              reset.persist();
            });
    return new Setup(params("projectId", project.id, "repositoryId", repoId), List.of(token));
  }

  /**
   * contract-service holding two branches pushed by {@link SeededGit} — {@code main} and {@code
   * feature/export}, one seeded commit each — with its mirror cloned afresh from them: the branch
   * delete and the main-branch doors' repository.
   */
  private Setup aRepositoryWithASecondBranch() {
    String token = token();
    Project project = project(token, A_REPOSITORY_WITH_A_SECOND_BRANCH);
    String repoId =
        projectService
            .createRepository(project.id, null, "contract-service", RepositoryArchetype.SERVICE)
            .repository()
            .id;
    try {
      SeededGit repo = SeededGit.init(gitWork, gitHost.fetchUrl(repoId));
      repo.write(Map.of("README.md", "# contract-service\n\nInvoices.\n"));
      repo.commit(1, "Import the invoice service");
      repo.branch("feature/export", "main");
      repo.write(Map.of("src/export.txt", "CSV export\n"));
      repo.commit(2, "Add the CSV export");
      repo.checkout("main");
      repo.push("main", "feature/export");
      // The mirror cloned afresh from what was just pushed: the branch delete pushes from it.
      goCold(repoId);
      mirrors.of(repoId).refreshNow();
    } catch (Exception e) {
      throw new IllegalStateException("Could not seed the repository's two branches", e);
    }
    return new Setup(
        params("projectId", project.id, "repositoryId", repoId, "branch", "feature/export"),
        List.of(token));
  }

  /** {@link #UNKNOWN_TECHNICAL_PROCESS_ID}, which no process holds. */
  private Setup noTechnicalProcessWithTheGivenId() {
    return new Setup(params("technicalProcessId", UNKNOWN_TECHNICAL_PROCESS_ID), List.of());
  }

  private Setup aContainerReportedItsHarnessCapabilities() {
    resetAgentConfiguration();
    agentConfigurationTouched = true;
    eu.wohlben.qits.projects.api.AgentCapabilityController.CapabilityReportRequest report;
    try {
      report =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .readValue(
                  CAPABILITY_REPORT,
                  eu.wohlben.qits.projects.api.AgentCapabilityController.CapabilityReportRequest
                      .class);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("The seeded capability report does not parse", e);
    }
    capabilityCatalogue.record(report.reportedBy(), report.imageVersion(), report.reports());
    return new Setup(params(), List.of());
  }

  private Setup everyAgentSurfaceAtItsShippedDefault() {
    resetAgentConfiguration();
    agentConfigurationTouched = true;
    return new Setup(params("surface", CONTRACT_SURFACE), List.of());
  }

  private Setup anAgentSurfaceWithASavedRevision() {
    resetAgentConfiguration();
    agentConfigurationTouched = true;
    // The boot seed's revision goes, so the trail is this one save and its order cannot tie.
    QuarkusTransaction.requiringNew()
        .run(() -> revisionRows.delete("surfaceKey", CONTRACT_SURFACE));
    surfaceConfigurations.save(
        CONTRACT_SURFACE,
        eu.wohlben.qits.projects.control.AgentSurfaceDefaults.shippedDefault(CONTRACT_SURFACE),
        SEEDER);
    return new Setup(params("surface", CONTRACT_SURFACE), List.of());
  }

  /**
   * The catalog entry takes no credential (qits-3436): a credential an entry names cannot be
   * deleted, and the state's credential is the one the {@code qits} CLI's pact deletes with a 204.
   * {@link #AN_MCP_CREDENTIAL_A_CATALOG_ENTRY_NAMES} is the entry that names it.
   */
  private Setup anExternalMcpServerInTheCatalog() {
    resetAgentConfiguration();
    agentConfigurationTouched = true;
    mcpCredentials.set(CONTRACT_MCP_CREDENTIAL, CONTRACT_MCP_CREDENTIAL_VALUE, SEEDER);
    mcpCatalog.save(
        CONTRACT_MCP_KEY,
        "Weather",
        "https://mcp.weather.example.test/sse",
        "",
        "",
        List.of("forecast"),
        SEEDER);
    return new Setup(
        params("catalogKey", CONTRACT_MCP_KEY, "credentialKey", CONTRACT_MCP_CREDENTIAL),
        List.of());
  }

  private Setup anMcpCredentialACatalogEntryNames() {
    resetAgentConfiguration();
    agentConfigurationTouched = true;
    mcpCredentials.set(CONTRACT_MCP_CREDENTIAL, CONTRACT_MCP_CREDENTIAL_VALUE, SEEDER);
    mcpCatalog.save(
        CONTRACT_MCP_KEY,
        "Weather",
        "https://mcp.weather.example.test/sse",
        "Authorization",
        CONTRACT_MCP_CREDENTIAL,
        List.of("forecast"),
        SEEDER);
    return new Setup(
        params("catalogKey", CONTRACT_MCP_KEY, "credentialKey", CONTRACT_MCP_CREDENTIAL),
        List.of());
  }

  /**
   * The estate-wide agent configuration as a boot leaves it, whatever a test stored before: no
   * capability report, an empty MCP catalog with no credentials, and every surface's row, built-in
   * attachments and revisions written afresh by the boot seed. The development guide's rows share
   * the surface table and are left alone: {@link #THE_DEVELOPMENT_GUIDE_SHIPS} owns them.
   */
  private void resetAgentConfiguration() {
    List<String> guide = eu.wohlben.qits.projects.control.DevelopmentGuideDefaults.KEYS;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              capabilityRows.deleteAll();
              externalAttachmentRows.deleteAll();
              mcpEntryRows.deleteAll();
              mcpCredentialRows.deleteAll();
              builtInAttachmentRows.delete("surfaceKey not in ?1", guide);
              revisionRows.delete("surfaceKey not in ?1", guide);
              surfaceRows.delete("surfaceKey not in ?1", guide);
            });
    surfaceSeed.seed();
  }

  /**
   * Waits for every git walk the pull, push and sync doors started on a state's repository to
   * settle, so none outlives its state into the next one. A walk that never settles is a failure.
   */
  private void settleProcesses() {
    if (settleRepos.isEmpty()) {
      return;
    }
    List<String> repos = List.copyOf(settleRepos);
    settleRepos.clear();
    if (!processes.isResolvable()) {
      return;
    }
    var registry = processes.get();
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    for (String repoId : repos) {
      while (registry
          .activeForRepository(repoId)
          .flatMap(registry::find)
          .filter(process -> !process.isTerminal())
          .isPresent()) {
        if (System.nanoTime() > deadline) {
          throw new IllegalStateException(
              "The git walk on repository " + repoId + " did not settle within 60s");
        }
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /** Removes the desk {@link #aProjectWhoseFrontDeskCanBeLeased} let be leased, and its fakes. */
  private void removeLeasedDesk() {
    if (leasedDesk == null) {
      return;
    }
    String projectId = leasedDesk;
    leasedDesk = null;
    try {
      frontDesks.removeDesk(projectId);
    } finally {
      agentContainers.domainOverride(null);
      systemLeases.get().reset();
      frontDeskTokens.get().reset();
    }
  }

  /** Deletes the projects the create door made from {@link #aProjectSlugThatNamesNoProject}. */
  private void deleteCreatedProjects() {
    if (createdSlugs.isEmpty()) {
      return;
    }
    List<String> slugs = List.copyOf(createdSlugs);
    createdSlugs.clear();
    for (String slug : slugs) {
      projectService.findBySlug(slug).ifPresent(project -> projectService.delete(project.id));
    }
  }

  /** Deletes the reset rows {@link #aRepositoryWhoseBackupTwinWasReset} wrote. */
  private void deleteSeededResets() {
    if (seededResets.isEmpty()) {
      return;
    }
    List<String> repos = List.copyOf(seededResets);
    seededResets.clear();
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eu.wohlben.qits.projects.entity.RepositoryBackupReset.delete(
                    "repositoryId in ?1", repos));
  }

  // --- seeding ---------------------------------------------------------------------------------

  /**
   * A project with a fixed name and description and a unique slug — {@code contract-<token>}. The
   * name is free to repeat (only the slug is unique), so it stays fixed seed data.
   */
  private Project project(String token, String state) {
    return project("Contract project", "contract-" + token, state);
  }

  private Project project(String name, String slug, String state) {
    return projectService.create(
        name, slug, "Seeded by the provider state '" + state + "'.", null, DNS);
  }

  /** Eight random hex characters — enough to keep slugs apart, short enough to fit one. */
  private static String token() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
  }

  private static Map<String, String> params(String... keysAndValues) {
    Map<String, String> out = new TreeMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      out.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return Collections.unmodifiableMap(out);
  }

  /**
   * The seeder as the participant of a seeded request (qits-1673): a request asked for through a
   * door has its caller as a participant, and a seeded row says the same as its {@code requester}.
   * Inside the caller's transaction.
   */
  private static void seededParticipant(String requestId, Instant when) {
    ReleaseRequestParticipant participant = new ReleaseRequestParticipant();
    participant.requestId = requestId;
    participant.principal = SEEDER;
    participant.firstSeenAt = when;
    participant.persist();
  }

}
