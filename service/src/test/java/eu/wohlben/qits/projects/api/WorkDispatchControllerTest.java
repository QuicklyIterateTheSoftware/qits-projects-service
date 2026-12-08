package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.entities.api.PlatformDone;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.contracts.ContractBearers;
import eu.wohlben.qits.projects.security.PersonCheck;
import eu.wohlben.qits.projects.security.FakeSessionIntrospection;
import eu.wohlben.qits.entities.api.TestCriteria;
import eu.wohlben.qits.entities.api.WorkRequests;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.projects.bus.EntityTransitioned;
import eu.wohlben.qits.projects.bus.RecordingEntityTransitionAnnouncer;
import eu.wohlben.qits.projects.control.WorkspaceAgentDispatch;
import eu.wohlben.qits.projects.control.WorkspaceAgentTurns;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentDispatch;
import eu.wohlben.qits.projects.testsupport.RecordingWorkspaceAgentTurns;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The one dispatch path (qits-394), end to end through {@code POST /work/{qualifiedId}/dispatch}
 * ({@link WorkDispatchController}, the {@code /entities/{id}/dispatch} door's home since qits-976)
 * and the status door {@code POST /work/{qualifiedId}/status}, against the recording ports.
 *
 * <p>What it pins: <b>the status picks the phase for every archetype</b> and nothing starts past the
 * work; <b>an epic and a ticket at the same status take the same path</b> with their own words;
 * <b>FLOW pushes the next prompt</b> on the agent's transition and <b>PHASE does not</b>, because the
 * bit rides on the entity row across the two requests; a second PHASE press continues from the new
 * status; and <b>both modes ask for the release at VERIFIED</b>. The ticket door this one replaced
 * left its refusal cases behind in {@link TicketFlowDispatchTest}, pointed at this door.
 *
 * <p>No profile of its own: the default {@code @QuarkusTest} application, the one every door suite
 * shares, so this class costs no boot (the test-profile budget rule).
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class WorkDispatchControllerTest {

  @Inject RecordingWorkspaceAgentDispatch dispatch;

  @Inject RecordingWorkspaceAgentTurns turns;

  /** Where a pushed branch is staged as present, so a VERIFIED ask asks for it (qits-1220). */
  @Inject eu.wohlben.qits.projects.releasehost.RecordingReleaseGitHost gitHost;

  @Inject RecordingEntityTransitionAnnouncer transitions;

  @Inject eu.wohlben.qits.projects.control.ProjectService projects;

  @Inject eu.wohlben.qits.entities.control.WorkEntityService workEntities;

  /** The row read the dispatch path itself uses, fresh and patient — for reading a number back. */
  @Inject eu.wohlben.qits.entities.control.EntityDispatchService dispatchEntities;

  /** The bearers granted with a {@code project} claim (qits-3459), reset after every test. */
  @Inject ContractBearers bearers;

  /** The refinement rooms a test opened by hand (qits-3459), deleted after it. */
  @Inject eu.wohlben.qits.projects.persistence.RefinementRepository rooms;

  private final List<Long> roomIds = new ArrayList<>();

  /** Every project this class made, so the requests its releases opened can be taken away again. */
  private final List<String> projectIds = new ArrayList<>();

  @BeforeEach
  void resetThePorts() {
    dispatch.reset();
    turns.reset();
    transitions.reset();
  }

  /** Open requests must not outlive this class: the release sweep walks every open row. */
  @AfterEach
  void dropTheRequestsTheEntitiesAskedFor() {
    QuarkusTransaction.requiringNew()
        .run(() -> projectIds.forEach(id -> ReleaseRequest.delete("projectId = ?1", id)));
    projectIds.clear();
    QuarkusTransaction.requiringNew().run(() -> roomIds.forEach(rooms::deleteById));
    roomIds.clear();
    bearers.reset();
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private RequestSpecification asAdmin(String user) {
    return given()
        // A person behind the press: the session the edge keeps, as a browser sends it (qits-887).
        .cookie(PersonCheck.SESSION_COOKIE, FakeSessionIntrospection.admin(user))
        .contentType(ContentType.JSON)
        .header("Authorization", ContractBearers.caller(user, "qits:admin"));
  }

  private String createProject(String name) {
    String id =
        asAdmin("setup")
            .body(
                new ProjectController.CreateProjectRequest(
                    name, null, null, null, ProjectRequests.DNS))
            .when()
            .post("/projects/api/projects")
            .then()
            .statusCode(200)
            .extract()
            .path("project.id");
    projectIds.add(id);
    return id;
  }

  private String createTicket(String projectId, String title) {
    return TestCriteria.give(
        WorkRequests.ticket(
            () -> asAdmin("setup"), projectId, title, "BUG", "something occurs here"));
  }

  private String createEpic(String projectId, String title) {
    return TestCriteria.give(
        WorkRequests.create(
                () -> asAdmin("setup"),
                WorkRequests.map(
                    "archetype", "EPIC",
                    "project", projectId,
                    "title", title,
                    "description", "The pitch."))
            .path("id"));
  }

  private String addFeature(String epicId, String title) {
    return WorkRequests.create(
            () -> asAdmin("setup"),
            WorkRequests.map(
                "archetype", "FEATURE",
                "parent", epicId,
                "title", title,
                "description", "a slice"))
        .path("id");
  }

  private void transitionTicket(String ticketId, String target) {
    WorkRequests.status(() -> asAdmin("dana"), ticketId, target).then().statusCode(200);
  }

  private void transitionEpic(String epicId, String target) {
    WorkRequests.status(() -> asAdmin("dana"), epicId, target).then().statusCode(200);
  }

  /** The press, answered 200, and the phase it started. */
  private String press(String entityId, String mode) {
    return asAdmin("mallory")
        .body(Map.of("mode", mode))
        .when()
        .post("/projects/api/work/" + entityId + "/dispatch")
        .then()
        .statusCode(200)
        .body("dispatch.entityId", equalTo(entityId))
        .body("dispatch.mode", equalTo(mode))
        .extract()
        .path("dispatch.phase");
  }

  private void pressRefused(String entityId, String mode, String says) {
    asAdmin("mallory")
        .body(Map.of("mode", mode))
        .when()
        .post("/projects/api/work/" + entityId + "/dispatch")
        .then()
        .statusCode(409)
        .body("message", containsString(says));
  }

  /**
   * An admin workspace's agent (qits-628): it opens the press, and asserted headers are never a
   * person (qits-891), so it presses as a machine (qits-1075).
   */
  private RequestSpecification asAdminAgent() {
    return given()
        .contentType(ContentType.JSON)
        .header("Authorization", ContractBearers.caller("admin-agent", "qits:admin-agent"));
  }

  private void pressRefusedForAMachine(String entityId, String mode, String says) {
    asAdminAgent()
        .body(Map.of("mode", mode))
        .when()
        .post("/projects/api/work/" + entityId + "/dispatch")
        .then()
        .statusCode(409)
        .body("message", containsString(says));
  }

  private String preApprovedByOf(String entityId) {
    return dispatchEntities.fresh(entityId).preApprovedBy;
  }

  /** The ACTIVE agent of {@code workId}, having pushed {@code branch} in the wrapper. */
  private WorkspaceAgentDispatch.Agent pushed(
      long rowId, String wrapperId, String workId, String branch) {
    // Pushed, so on the git host — the check a VERIFIED ask makes first (qits-1220).
    gitHost.headOf(wrapperId, branch, "head-of-" + wrapperId + "-" + branch);
    return RecordingWorkspaceAgentDispatch.active(
        "agent-" + rowId,
        rowId,
        wrapperId,
        workId,
        branch,
        new WorkspaceAgentDispatch.Branch(wrapperId, branch));
  }

  /** The bodies on an entity's thread, oldest first — the thread every archetype has (qits-551). */
  private List<String> threadOf(String entityId) {
    return asAdmin("dana")
        .when()
        .get("/projects/api/work/" + entityId + "/comments")
        .then()
        .statusCode(200)
        .extract()
        .path("entries.comment.body");
  }

  private String wrapperIdOf(String projectId) {
    return projects.findWrapper(projectId).orElseThrow().id;
  }

  private List<Map<String, Object>> releaseRequestsOf(String repoId) {
    return asAdmin("dana")
        .when()
        .get("/projects/api/repositories/" + repoId + "/release-requests")
        .then()
        .statusCode(200)
        .extract()
        .path("requests");
  }

  @SuppressWarnings("unchecked")
  private static List<String> sourceNamesOf(Map<String, Object> request) {
    return ((List<Map<String, Object>>) request.get("sources"))
        .stream().map(source -> (String) source.get("name")).toList();
  }

  // ---- the status picks the phase, for every archetype ------------------------------------------

  @Test
  public void dispatchingATicketAtEachStatusStartsItsPhaseAndNothingPastTheWork() {
    String projectId = createProject("Dispatch Walk Ticket");
    String ticketId = createTicket(projectId, "Walk the ticket");

    assertEquals("refine", press(ticketId, "FLOW"));
    assertTrue(dispatch.lastCall().instruction().contains("Refine ticket \""));
    assertEquals("mallory", preApprovedByOf(ticketId), "a person's Dispatch pre-approves (qits-1075)");
    transitionTicket(ticketId, "REFINED");
    // qits-1075: the refine claim is scheduled on mallory's pre-approval; no agent stood on the
    // branch to take the implement turn, so the ticket waits at READY_FOR_DEV for the next press.
    assertEquals("READY_FOR_DEV", statusOf(Archetype.TICKET, ticketId));
    assertNull(preApprovedByOf(ticketId), "the pre-approval is spent");
    assertEquals("implement", press(ticketId, "FLOW"));
    assertTrue(dispatch.lastCall().instruction().contains("Implement ticket \""));
    transitionTicket(ticketId, "IMPLEMENTED");
    assertEquals("verify", press(ticketId, "FLOW"));
    assertTrue(dispatch.lastCall().instruction().contains("Verify ticket \""));
    int dispatched = dispatch.calls().size();

    transitionTicket(ticketId, "VERIFIED");
    pressRefused(ticketId, "FLOW", "is VERIFIED");
    PlatformDone.of(ticketId); // a ticket's DONE is the platform's (qits-150)
    pressRefused(ticketId, "PHASE", "is DONE");
    String dropped = createTicket(projectId, "Decided against");
    transitionTicket(dropped, "DROPPED");
    pressRefused(dropped, "FLOW", "is DROPPED");

    assertEquals(dispatched, dispatch.calls().size(), "nothing past the work stands a workspace up");
  }

  @Test
  public void dispatchingAnEpicAtEachStatusStartsItsPhaseAndNothingPastTheWork() {
    String projectId = createProject("Dispatch Walk Epic");
    String epicId = createEpic(projectId, "Walk the epic");

    assertEquals("refine", press(epicId, "PHASE"));
    RecordingWorkspaceAgentDispatch.Dispatched refine = dispatch.lastCall();
    assertTrue(refine.instruction().contains("Refine epic \""), refine.instruction());
    assertEquals("epic/" + qualifiedIdOf(projectId, epicId), refine.wrapperBranch());
    assertEquals(epicId, refine.subject().epicId(), "the workspace names the epic it is for");
    assertNull(refine.subject().ticketId());
    // The press is recorded on the epic's own thread, as a ticket's always was (qits-551).
    assertEquals(
        List.of(
            "Dispatched a coding agent onto `epic/"
                + qualifiedIdOf(projectId, epicId)
                + "` for the refine phase."
                + " Assignee: `ws-agent-41`."
                + " This run stops after that phase: the next one starts when somebody presses"
                + " again."),
        threadOf(epicId));

    transitionEpic(epicId, "REFINED");
    pressRefused(epicId, "PHASE", "Epic " + epicId + " is REFINED");
    pressRefusedForAMachine(epicId, "FLOW", "waits for a person to schedule it (READY_FOR_DEV)");
    // qits-1075: a person's Dispatch at REFINED is the scheduling itself, and goes on into
    // implement exactly as a press at READY_FOR_DEV does.
    assertEquals("implement", press(epicId, "FLOW"));
    assertTrue(dispatch.lastCall().instruction().contains("Implement epic \""));
    assertEquals("IMPLEMENTING", statusOf(Archetype.EPIC, epicId));
    transitionEpic(epicId, "IMPLEMENTED");
    assertEquals("verify", press(epicId, "PHASE"));
    assertTrue(dispatch.lastCall().instruction().contains("Verify epic \""));
    int dispatched = dispatch.calls().size();

    transitionEpic(epicId, "VERIFIED");
    pressRefused(epicId, "PHASE", "Epic " + epicId + " is VERIFIED");
    transitionEpic(epicId, "DONE");
    pressRefused(epicId, "FLOW", "is DONE");
    String dropped = createEpic(projectId, "Never happening");
    transitionEpic(dropped, "DROPPED");
    pressRefused(dropped, "FLOW", "is DROPPED");

    assertEquals(dispatched, dispatch.calls().size(), "nothing past the work stands a workspace up");
  }

  /**
   * <b>Same status, same path, different words.</b> Both stand on the project's wrapper, both start
   * the refine phase, and each is told what refining it means.
   */
  @Test
  public void anEpicAndATicketAtTheSameStatusTakeTheSamePathWithDifferentPromptText() {
    String projectId = createProject("Dispatch Same Path");
    String ticketId = createTicket(projectId, "Same path ticket");
    String epicId = createEpic(projectId, "Same path epic");

    assertEquals("refine", press(ticketId, "FLOW"));
    RecordingWorkspaceAgentDispatch.Dispatched ticketRun = dispatch.lastCall();
    assertEquals("refine", press(epicId, "FLOW"));
    RecordingWorkspaceAgentDispatch.Dispatched epicRun = dispatch.lastCall();

    assertEquals(wrapperIdOf(projectId), ticketRun.repositoryId());
    assertEquals(ticketRun.repositoryId(), epicRun.repositoryId(), "both stand on the wrapper");
    assertEquals("ticket/" + qualifiedIdOf(projectId, ticketId), ticketRun.wrapperBranch());
    assertEquals("epic/" + qualifiedIdOf(projectId, epicId), epicRun.wrapperBranch());
    assertEquals(ticketId, ticketRun.subject().ticketId());
    assertEquals(epicId, epicRun.subject().epicId());
    // Each also named as a person names it, <project-slug>-<number> (qits-614): the label the far
    // side's daemon names the agent's sessions by, resolved here from the project row and the number.
    assertEquals(qualifiedIdOf(projectId, ticketId), ticketRun.subject().qualifiedId());
    assertEquals(qualifiedIdOf(projectId, epicId), epicRun.subject().qualifiedId());
    assertTrue(
        ticketRun.subject().qualifiedId().matches(".+-[1-9][0-9]*"),
        ticketRun.subject().qualifiedId());
    // And the rest of the session name, `<status square> <id> <title>` (qits-617): the row's title,
    // its status as the enum's name and its block flag, as they stand at the press.
    assertEquals("Same path ticket", ticketRun.subject().title());
    assertEquals("Same path epic", epicRun.subject().title());
    assertEquals("REPORTED", ticketRun.subject().status());
    assertEquals("REPORTED", epicRun.subject().status());
    assertFalse(ticketRun.subject().blocked());
    assertFalse(epicRun.subject().blocked());
    assertNotEquals(ticketRun.instruction(), epicRun.instruction(), "the words are per archetype");
    assertTrue(
        ticketRun.instruction().contains("ticket's description with work_update"),
        ticketRun.instruction());
    assertTrue(epicRun.instruction().contains("(work_create)"), epicRun.instruction());
    // The first turn names the entity by the same qualified id the workspace is named by (qits-301),
    // so the commit subjects it asks for and the session label cannot disagree.
    assertTrue(
        ticketRun.instruction().contains("(BUG, " + ticketRun.subject().qualifiedId() + ", slug "),
        ticketRun.instruction());
    assertTrue(
        epicRun.instruction().contains("(" + epicRun.subject().qualifiedId() + ", slug "),
        epicRun.instruction());
  }

  // ---- the continue-or-stop bit ----------------------------------------------------------------

  /**
   * FLOW: the agent's claim delivers the next phase's prompt, for a ticket and for an epic. Since
   * qits-1075 a person's Dispatch also pre-approves the scheduling, so the refine claim (REFINED) is
   * scheduled as that person and the implement turn follows in the same session — one press,
   * REPORTED to VERIFIED. A run without a pre-approval still waits at REFINED ({@link
   * #aMachinesPressGrantsNoPreApprovalAndItsFlowStopsAtRefined}).
   */
  @Test
  public void theFlowVariantPushesTheNextPromptOnTransition() {
    String projectId = createProject("Dispatch Flow");
    String ticketId = createTicket(projectId, "Flow ticket");
    String epicId = createEpic(projectId, "Flow epic");
    press(ticketId, "FLOW");
    press(epicId, "FLOW");
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");
    String wrapperId = wrapperIdOf(projectId);
    dispatch.willFind(
        RecordingWorkspaceAgentDispatch.active("agent-11", 11L, wrapperId, ticketId, "ticket/t"),
        RecordingWorkspaceAgentDispatch.active("agent-12", 12L, wrapperId, epicId, "epic/e"));
    transitions.reset();

    transitionTicket(ticketId, "REFINED");
    assertEquals(1, turns.calls().size(), "the pre-approved refine claim hands implement on");
    assertTrue(turns.lastCall().text().contains("Implement ticket \""), turns.lastCall().text());
    assertEquals("IMPLEMENTING", statusOf(Archetype.TICKET, ticketId));
    List<EntityTransitioned.Entity> moved =
        transitions.published().stream().flatMap(event -> event.entities().stream()).toList();
    assertEquals(
        List.of(
            "REPORTED->REFINED by dana",
            "REFINED->READY_FOR_DEV by mallory",
            "READY_FOR_DEV->IMPLEMENTING by dana"),
        moved.stream()
            .map(e -> e.statusBefore() + "->" + e.status() + " by " + e.changedBy())
            .toList(),
        "the scheduling is mallory's, who pressed Dispatch");

    transitionTicket(ticketId, "IMPLEMENTED");
    assertEquals(2, turns.calls().size(), "the flow carried the ticket on");
    assertEquals(ticketId, turns.lastCall().workId());
    // The verify turn was spoken, so the verification started (qits-749): the ticket is moved on
    // to VERIFYING with no second turn.
    assertEquals("VERIFYING", statusOf(Archetype.TICKET, ticketId));
    assertTrue(turns.lastCall().text().contains("Verify ticket \""), turns.lastCall().text());
    // A later phase's turn names the entity by its qualified id too (qits-301): the advance renders
    // it, not the press, so it is pinned on the advance's own delivery.
    String ticketQualified = qualifiedIdOf(projectId, ticketId);
    assertTrue(
        turns.lastCall().text().contains(ticketQualified + ", slug flow-ticket, id " + ticketId),
        turns.lastCall().text());

    transitionEpic(epicId, "REFINED");
    assertEquals(3, turns.calls().size(), "the epic's pre-approved refine claim hands on too");
    assertTrue(turns.lastCall().text().contains("Implement epic \""), turns.lastCall().text());
    assertEquals("IMPLEMENTING", statusOf(Archetype.EPIC, epicId));
    transitionEpic(epicId, "IMPLEMENTED");
    assertEquals(4, turns.calls().size(), "and the epic, through the epic's own transition door");
    assertEquals("VERIFYING", statusOf(Archetype.EPIC, epicId));
    assertEquals(epicId, turns.lastCall().workId());
    assertTrue(turns.lastCall().text().contains("Verify epic \""), turns.lastCall().text());
    String epicQualified = qualifiedIdOf(projectId, epicId);
    assertTrue(
        turns.lastCall().text().contains("(" + epicQualified + ", slug flow-epic, id " + epicId),
        turns.lastCall().text());
  }

  /**
   * <b>A machine's Dispatch grants no pre-approval</b> (qits-1075): an admin workspace's agent's FLOW
   * press runs the refine phase as before, and the refine claim stops at REFINED and says it waits
   * for a person — as does a ticket's or an epic's machine press at REFINED, still a 409.
   */
  @Test
  public void aMachinesPressGrantsNoPreApprovalAndItsFlowStopsAtRefined() {
    String projectId = createProject("Dispatch Machine Flow");
    String ticketId = createTicket(projectId, "Machine flow ticket");
    String epicId = createEpic(projectId, "Machine flow epic");
    for (String id : List.of(ticketId, epicId)) {
      asAdminAgent()
          .body(Map.of("mode", "FLOW"))
          .when()
          .post("/projects/api/work/" + id + "/dispatch")
          .then()
          .statusCode(200)
          .body("dispatch.phase", equalTo("refine"));
      assertNull(preApprovedByOf(id), "a machine pre-approves nothing");
    }
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");
    String wrapperId = wrapperIdOf(projectId);
    dispatch.willFind(
        RecordingWorkspaceAgentDispatch.active("agent-21", 21L, wrapperId, ticketId, "ticket/t"),
        RecordingWorkspaceAgentDispatch.active("agent-22", 22L, wrapperId, epicId, "epic/e"));

    transitionTicket(ticketId, "REFINED");
    transitionEpic(epicId, "REFINED");

    assertEquals(0, turns.calls().size(), "no implement turn without a pre-approval");
    assertEquals("REFINED", statusOf(Archetype.TICKET, ticketId));
    assertEquals("REFINED", statusOf(Archetype.EPIC, epicId));
    assertTrue(
        threadOf(ticketId).stream().anyMatch(body -> body.contains("schedule it (READY_FOR_DEV)")),
        "the flow does not end silently: " + threadOf(ticketId));
    pressRefusedForAMachine(ticketId, "FLOW", "REFINED waits for a person to schedule it");
    pressRefusedForAMachine(epicId, "FLOW", "REFINED waits for a person to schedule it");
  }

  /** PHASE: the same claim delivers nothing — the bit survived the round trip on the row. */
  @Test
  public void theOneShotVariantDoesNotPushTheNextPromptOnTransition() {
    String projectId = createProject("Dispatch One Shot");
    String ticketId = createTicket(projectId, "One shot ticket");
    String epicId = createEpic(projectId, "One shot epic");
    press(ticketId, "PHASE");
    press(epicId, "PHASE");
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");

    transitionTicket(ticketId, "REFINED");
    transitionEpic(epicId, "REFINED");

    assertTrue(turns.calls().isEmpty(), "a one-phase run stops: " + turns.calls());
    // Nothing was delivered, so nothing started: both stay REFINED until a person schedules them.
    assertEquals("REFINED", statusOf(Archetype.TICKET, ticketId));
    assertEquals("REFINED", statusOf(Archetype.EPIC, epicId));
  }

  /**
   * <b>A second "next phase" continues from the new status</b> and keeps the run stopping — the way
   * an entity is stepped through by hand. A later FLOW press turns it back into a flow.
   */
  @Test
  public void aSecondPhasePressContinuesFromTheNewStatusAndStillStops() {
    String projectId = createProject("Dispatch Step");
    String ticketId = createTicket(projectId, "Step me");
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");

    assertEquals("refine", press(ticketId, "PHASE"));
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    assertTrue(turns.calls().isEmpty());

    assertEquals("implement", press(ticketId, "PHASE"));
    assertTrue(dispatch.lastCall().instruction().contains("Implement ticket \""));
    transitionTicket(ticketId, "IMPLEMENTED");
    assertTrue(turns.calls().isEmpty(), "the second press recorded PHASE again");

    assertEquals("verify", press(ticketId, "FLOW")); // moves it to VERIFYING (qits-749)
    transitionTicket(ticketId, "IMPLEMENTED"); // a claim that turned out wrong, moved back
    assertEquals(1, turns.calls().size(), "a FLOW press turns the run back into a flow");
    assertTrue(turns.lastCall().text().contains("Verify ticket \""), turns.lastCall().text());
  }

  // ---- the press starts the implementation (qits-749) -----------------------------------------

  /**
   * <b>A press on a READY_FOR_DEV entity moves it to IMPLEMENTING, in FLOW and PHASE alike</b>: one
   * implement prompt (the dispatch's own), no turn pushed by the move, one {@code EntityTransitioned}
   * READY_FOR_DEV → IMPLEMENTING, and the one dispatch comment on the thread.
   */
  @Test
  public void aPressOnAScheduledEntityMovesItToImplementingOnceWithOnePrompt() {
    String projectId = createProject("Dispatch Implementing");
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");
    for (String mode : List.of("FLOW", "PHASE")) {
      String ticketId = createTicket(projectId, "Implementing ticket " + mode);
      String epicId = createEpic(projectId, "Implementing epic " + mode);
      // PHASE to REFINED, so the claim itself pushes nothing and the press is the only prompt.
      press(ticketId, "PHASE");
      press(epicId, "PHASE");
      transitionTicket(ticketId, "REFINED");
      transitionEpic(epicId, "REFINED");
      transitionTicket(ticketId, "READY_FOR_DEV");
      transitionEpic(epicId, "READY_FOR_DEV");
      dispatch.reset();
      turns.reset();
      transitions.reset();
      int commentsBefore = threadOf(ticketId).size();

      assertEquals("implement", press(ticketId, mode));
      assertEquals("implement", press(epicId, mode));

      assertEquals(2, dispatch.calls().size(), mode + ": one implement prompt each");
      assertTrue(dispatch.calls().get(0).instruction().contains("Implement ticket \""));
      assertTrue(dispatch.calls().get(1).instruction().contains("Implement epic \""));
      assertEquals("IMPLEMENTING", dispatch.calls().get(0).subject().status());
      assertTrue(turns.calls().isEmpty(), mode + ": the move pushes no second prompt");
      assertEquals("IMPLEMENTING", statusOf(Archetype.TICKET, ticketId));
      assertEquals("IMPLEMENTING", statusOf(Archetype.EPIC, epicId));
      List<EntityTransitioned.Entity> moved =
          transitions.published().stream().flatMap(event -> event.entities().stream()).toList();
      assertEquals(2, moved.size(), mode + ": one EntityTransitioned each: " + moved);
      for (EntityTransitioned.Entity entity : moved) {
        assertEquals("READY_FOR_DEV", entity.statusBefore());
        assertEquals("IMPLEMENTING", entity.status());
      }
      assertEquals(
          commentsBefore + 1, threadOf(ticketId).size(), "the dispatch comment and nothing more");
    }
  }

  // ---- an agent already running (qits-1559) ----------------------------------------------------

  private static WorkspaceAgentDispatch.Dispatch skippedRunning() {
    return new WorkspaceAgentDispatch.Dispatch("agent-1", 1L, null, false, "SKIPPED_RUNNING", null);
  }

  /**
   * qits-1559: a person's FLOW press at REFINED schedules and starts implement; the agent already
   * running dropped the turn, so the press hands it on.
   */
  @Test
  public void aPersonsSchedulingPressOnARunningAgentHandsItTheImplementTurn() {
    String projectId = createProject("Dispatch Running Refined");
    String ticketId = createTicket(projectId, "Refined, running");
    press(ticketId, "PHASE");
    transitionTicket(ticketId, "REFINED");
    dispatch.willAnswer(skippedRunning());
    turns.reset();
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");

    assertEquals("implement", press(ticketId, "FLOW"));

    assertEquals("IMPLEMENTING", statusOf(Archetype.TICKET, ticketId));
    assertEquals(1, turns.calls().size());
    assertEquals(ticketId, turns.lastCall().workId());
    assertTrue(turns.lastCall().text().contains("Implement ticket \""), turns.lastCall().text());
    List<String> thread = threadOf(ticketId);
    String comment = thread.get(thread.size() - 1);
    assertFalse(comment.contains("left it to carry on"), comment);
    assertTrue(comment.contains("handed it the implement phase"), comment);
  }

  /** qits-1559: a press at READY_FOR_DEV moves into IMPLEMENTING and hands the running agent on. */
  @Test
  public void aScheduledPressOnARunningAgentMovesItAndHandsItTheImplementTurn() {
    String projectId = createProject("Dispatch Running Scheduled");
    String ticketId = createTicket(projectId, "Scheduled, running");
    press(ticketId, "PHASE");
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    dispatch.willAnswer(skippedRunning());
    turns.reset();
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");

    assertEquals("implement", press(ticketId, "PHASE"));

    assertEquals("IMPLEMENTING", statusOf(Archetype.TICKET, ticketId));
    assertEquals(1, turns.calls().size());
    assertTrue(turns.lastCall().text().contains("Implement ticket \""), turns.lastCall().text());
    List<String> thread = threadOf(ticketId);
    String comment = thread.get(thread.size() - 1);
    assertFalse(comment.contains("left it to carry on"), comment);
    assertTrue(comment.contains("This run stops after that phase"), comment);
  }

  /**
   * qits-1559: a re-press at IMPLEMENTING moves nothing, so the running agent is already on that
   * phase and is left to carry on — no turn handed on.
   */
  @Test
  public void aRePressOnARunningImplementingAgentHandsNothingOn() {
    String projectId = createProject("Dispatch Running Implementing");
    String ticketId = createTicket(projectId, "Implementing, running");
    press(ticketId, "PHASE");
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    transitionTicket(ticketId, "IMPLEMENTING");
    dispatch.willAnswer(skippedRunning());
    turns.reset();
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");

    assertEquals("implement", press(ticketId, "FLOW"));

    assertEquals("IMPLEMENTING", statusOf(Archetype.TICKET, ticketId));
    assertTrue(turns.calls().isEmpty(), turns.calls().toString());
    List<String> thread = threadOf(ticketId);
    assertTrue(thread.get(thread.size() - 1).contains("left it to carry on"), thread.toString());
  }

  /** <b>A press on an IMPLEMENTING entity resumes the implement phase</b> and moves nothing. */
  @Test
  public void aPressOnAnImplementingEntityResumesImplementWithoutMovingIt() {
    String projectId = createProject("Dispatch Resume Implementing");
    String ticketId = createTicket(projectId, "Resume me");
    press(ticketId, "PHASE");
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    transitionTicket(ticketId, "IMPLEMENTING");
    transitions.reset();

    assertEquals("implement", press(ticketId, "FLOW"));

    assertTrue(dispatch.lastCall().instruction().contains("Implement ticket \""));
    assertEquals("IMPLEMENTING", statusOf(Archetype.TICKET, ticketId));
    assertEquals(List.of(), transitions.published(), "no move, so nothing announced");
  }

  /** <b>A refine press moves nothing</b>: REPORTED has no "-ING" status. */
  @Test
  public void aRefinePressMovesNothing() {
    String projectId = createProject("Dispatch No Move");
    String ticketId = createTicket(projectId, "Leave me where I am");
    assertEquals("refine", press(ticketId, "PHASE"));
    assertEquals("REPORTED", statusOf(Archetype.TICKET, ticketId));
    assertEquals(List.of(), transitions.published());
  }

  /**
   * <b>A verify press on an IMPLEMENTED entity moves it to VERIFYING</b> (qits-749), FLOW and PHASE
   * alike, with one verify prompt and one {@code EntityTransitioned} — the mirror of IMPLEMENTING.
   */
  @Test
  public void aVerifyPressOnAnImplementedEntityMovesItToVerifyingOnceWithOnePrompt() {
    String projectId = createProject("Dispatch Verifying");
    turns.willAnswer(WorkspaceAgentTurns.Outcome.DELIVERED, "told it");
    for (String mode : List.of("FLOW", "PHASE")) {
      String ticketId = createTicket(projectId, "Verifying ticket " + mode);
      String epicId = createEpic(projectId, "Verifying epic " + mode);
      press(ticketId, "PHASE");
      press(epicId, "PHASE");
      for (String target : List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTED")) {
        transitionTicket(ticketId, target);
        transitionEpic(epicId, target);
      }
      dispatch.reset();
      turns.reset();
      transitions.reset();

      assertEquals("verify", press(ticketId, mode));
      assertEquals("verify", press(epicId, mode));

      assertEquals(2, dispatch.calls().size(), mode + ": one verify prompt each");
      assertTrue(dispatch.calls().get(0).instruction().contains("Verify ticket \""));
      assertTrue(dispatch.calls().get(1).instruction().contains("Verify epic \""));
      assertTrue(turns.calls().isEmpty(), mode + ": the move pushes no second prompt");
      assertEquals("VERIFYING", statusOf(Archetype.TICKET, ticketId));
      assertEquals("VERIFYING", statusOf(Archetype.EPIC, epicId));
      List<EntityTransitioned.Entity> moved =
          transitions.published().stream().flatMap(event -> event.entities().stream()).toList();
      assertEquals(2, moved.size(), mode + ": one EntityTransitioned each: " + moved);
      for (EntityTransitioned.Entity entity : moved) {
        assertEquals("IMPLEMENTED", entity.statusBefore());
        assertEquals("VERIFYING", entity.status());
      }
    }
  }

  /** <b>A press on a VERIFYING entity resumes the verify phase</b> and moves nothing. */
  @Test
  public void aPressOnAVerifyingEntityResumesVerifyWithoutMovingIt() {
    String projectId = createProject("Dispatch Resume Verifying");
    String ticketId = createTicket(projectId, "Resume my check");
    press(ticketId, "PHASE");
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    transitionTicket(ticketId, "IMPLEMENTED");
    transitionTicket(ticketId, "VERIFYING");
    transitions.reset();

    assertEquals("verify", press(ticketId, "FLOW"));

    assertTrue(dispatch.lastCall().instruction().contains("Verify ticket \""));
    assertEquals("VERIFYING", statusOf(Archetype.TICKET, ticketId));
    assertEquals(List.of(), transitions.published(), "no move, so nothing announced");
  }

  private String statusOf(Archetype archetype, String id) {
    return dispatchEntities.fresh(id).status;
  }

  /**
   * <b>Both modes ask for the release at VERIFIED</b> — the bit governs the next prompt and nothing
   * else, because the branch is finished whoever pressed what.
   */
  @Test
  public void bothVariantsReleaseTheWorkspaceAtVerified() {
    String projectId = createProject("Dispatch Release Ticket");
    String wrapperId = wrapperIdOf(projectId);
    String oneShot = createTicket(projectId, "Released one shot");
    String flow = createTicket(projectId, "Released flow");
    press(oneShot, "PHASE");
    press(flow, "FLOW");
    dispatch.willFind(
        pushed(7L, wrapperId, oneShot, "ticket/" + qualifiedIdOf(projectId, oneShot)),
        pushed(8L, wrapperId, flow, "ticket/" + qualifiedIdOf(projectId, flow)));

    for (String ticketId : List.of(oneShot, flow)) {
      transitionTicket(ticketId, "REFINED");
      if (ticketId.equals(oneShot)) {
        // The flow's refine claim was scheduled on its person's pre-approval (qits-1075).
        transitionTicket(ticketId, "READY_FOR_DEV");
      }
      transitionTicket(ticketId, "IMPLEMENTED");
      transitionTicket(ticketId, "VERIFIED");
    }

    List<Map<String, Object>> requests = releaseRequestsOf(wrapperId);
    assertEquals(1, requests.size(), "the wrapper's one open request carries both: " + requests);
    List<String> sources = sourceNamesOf(requests.get(0));
    assertTrue(
        sources.contains("ticket/" + qualifiedIdOf(projectId, oneShot)), "the one-phase run: " + sources);
    assertTrue(sources.contains("ticket/" + qualifiedIdOf(projectId, flow)), "and the flow: " + sources);
  }

  /** An epic reaching VERIFIED asks for its own branch, titled as the epic, in PHASE mode too. */
  @Test
  public void anEpicReachingVerifiedAsksForTheReleaseOfItsBranch() {
    String projectId = createProject("Dispatch Release Epic");
    String wrapperId = wrapperIdOf(projectId);
    String epicId = createEpic(projectId, "Released epic");
    transitionEpic(epicId, "REFINED");
    transitionEpic(epicId, "READY_FOR_DEV");
    press(epicId, "PHASE");
    dispatch.willFind(
        pushed(9L, wrapperId, epicId, "epic/" + qualifiedIdOf(projectId, epicId)));

    transitionEpic(epicId, "IMPLEMENTED");
    transitionEpic(epicId, "VERIFIED");

    List<Map<String, Object>> requests = releaseRequestsOf(wrapperId);
    assertEquals(1, requests.size(), requests.toString());
    String branch = "epic/" + qualifiedIdOf(projectId, epicId);
    assertTrue(sourceNamesOf(requests.get(0)).contains(branch));
    // Derived from the sources (qits-1673): the epic's branch names it, so its id and title.
    assertEquals(
        List.of(qualifiedIdOf(projectId, epicId) + " Released epic"),
        ((List<?>) requests.get(0).get("items"))
            .stream().map(item -> ((Map<?, ?>) item).get("label")).toList());
    assertTrue(
        threadOf(epicId).stream()
            .anyMatch(
                body ->
                    body.startsWith(
                        "Asked for the release of `"
                            + branch
                            + "` (release request ")),
        "the epic's thread names the request it now waits on: " + threadOf(epicId));
    assertTrue(
        dispatch.lookups().stream().anyMatch(looked -> looked.workIds().contains(epicId)),
        "the epic is looked up at the workspaces port by its work id");
  }

  // ---- the door itself ------------------------------------------------------------------------

  /** The read the SPA draws the two actions from: the server's status→phase rule, per row. */
  @Test
  public void theReadNamesTheNextPhaseAndTheRecordedModeWithoutStartingAnything() {
    String projectId = createProject("Dispatch Read");
    String ticketId = createTicket(projectId, "Read me");
    String epicId = createEpic(projectId, "Read epic");
    String featureId = addFeature(epicId, "A slice");

    asAdmin("mallory")
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(200)
        .body("state.archetype", equalTo("TICKET"))
        .body("state.status", equalTo("REPORTED"))
        .body("state.nextPhase", equalTo("refine"))
        .body("state.dispatchable", equalTo(true))
        .body("state.mode", equalTo("FLOW"))
        .body("state.preApprovedBy", nullValue());

    press(epicId, "PHASE");
    assertNull(preApprovedByOf(epicId), "a PHASE press pre-approves nothing");
    transitionEpic(epicId, "REFINED");
    // qits-887: REFINED starts no phase of its own, so nothing is next — but a person's Dispatch
    // there schedules it and starts implement (qits-1075), so a FLOW press would run something.
    asAdmin("mallory")
        .when()
        .get("/projects/api/work/" + epicId + "/dispatch")
        .then()
        .statusCode(200)
        .body("state.status", equalTo("REFINED"))
        .body("state.nextPhase", nullValue())
        .body("state.dispatchable", equalTo(true))
        .body("state.preApprovedBy", nullValue());
    transitionEpic(epicId, "READY_FOR_DEV");
    asAdmin("mallory")
        .when()
        .get("/projects/api/work/" + epicId + "/dispatch")
        .then()
        .statusCode(200)
        .body("state.nextPhase", equalTo("implement"))
        .body("state.dispatchable", equalTo(true))
        .body("state.mode", equalTo("PHASE"));

    asAdmin("mallory")
        .when()
        .get("/projects/api/work/" + featureId + "/dispatch")
        .then()
        .statusCode(200)
        .body("state.archetype", equalTo("FEATURE"))
        .body("state.nextPhase", nullValue())
        .body("state.dispatchable", equalTo(false))
        .body("state.mode", nullValue());

    assertEquals(1, dispatch.calls().size(), "reading starts nothing; only the one press did");
  }

  @Test
  public void aFeatureIsRefusedAndAMissingOrUnknownModeIsA400() {
    String projectId = createProject("Dispatch Refusals");
    String epicId = createEpic(projectId, "Holds a feature");
    String featureId = addFeature(epicId, "Not dispatchable");
    String ticketId = createTicket(projectId, "Say how");

    pressRefused(featureId, "FLOW", "runs no phase of its own");
    asAdmin("mallory")
        .body(Map.of())
        .when()
        .post("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(400)
        .body("message", containsString("mode is required"));
    asAdmin("mallory")
        .body(Map.of("mode", "SIDEWAYS"))
        .when()
        .post("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(400)
        .body("message", containsString("Unknown mode SIDEWAYS"));
    asAdmin("mallory")
        .body(Map.of("mode", "FLOW"))
        .when()
        .post("/projects/api/work/no-such-entity/dispatch")
        .then()
        .statusCode(404);

    assertTrue(dispatch.calls().isEmpty(), "no refused press stood a workspace up");
  }

  /**
   * The press is refused to a plain agent; the read admits one, bound to its token's {@code project}
   * claim (qits-3459): its own project's item answers, another project's — or a caller with no claim
   * at all — is a 403, and an unknown item is still a 404.
   */
  @Test
  public void anAgentMayReadItsOwnProjectButNotPress() {
    String projectId = createProject("Dispatch Roles");
    String otherId = createProject("Dispatch Roles Other");
    String ticketId = createTicket(projectId, "Not for agents");
    String own = agentOf(projectId);
    String other = agentOf(otherId);
    given()
        .contentType(ContentType.JSON)
        .header("Authorization", own)
        .body(Map.of("mode", "FLOW"))
        .when()
        .post("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(403);
    given()
        .header("Authorization", own)
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(200)
        .body("state.nextPhase", equalTo("refine"));
    given()
        .header("Authorization", other)
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(403)
        .body("message", containsString("its own project's items only"));
    given()
        .header("Authorization", ContractBearers.caller("agent", "qits:agent"))
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(403);
    given()
        .header("Authorization", other)
        .when()
        .get("/projects/api/work/no-such-entity/dispatch")
        .then()
        .statusCode(404);
    // The desk's coordinator rights are bound the same way; the admin-agent reads every project.
    given()
        .header("Authorization", ContractBearers.caller("desk-admin", "qits:desk-admin"))
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(403);
    asAdminAgent()
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(200);
    assertTrue(dispatch.calls().isEmpty());

    // qits-1075: at REFINED neither may an agent press, and its read says nothing is next.
    transitionTicket(ticketId, "REFINED");
    given()
        .contentType(ContentType.JSON)
        .header("Authorization", own)
        .body(Map.of("mode", "FLOW"))
        .when()
        .post("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(403);
    given()
        .header("Authorization", own)
        .when()
        .get("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(200)
        .body("state.nextPhase", nullValue())
        .body("state.preApprovedBy", nullValue());
    assertTrue(dispatch.calls().isEmpty());
    assertEquals("REFINED", statusOf(Archetype.TICKET, ticketId), "nothing scheduled it");
  }

  /**
   * {@code qits:desk-admin} presses only beside {@code qits:desk} (qits-3459): alone, or with only
   * {@code qits:agent} beside it, it is a 403 before anything is read; the desk's own token, which
   * carries all three, passes it and meets the desk's refusals.
   */
  @Test
  public void aDeskAdminWithoutTheDeskMayNotPress() {
    String projectId = createProject("Dispatch Desk Admin");
    String ticketId = createTicket(projectId, "Not the coordinator's");
    for (String alone :
        List.of(
            ContractBearers.caller("desk-admin", "qits:desk-admin"),
            ContractBearers.caller("desk-admin", "qits:agent", "qits:desk-admin"))) {
      given()
          .contentType(ContentType.JSON)
          .header("Authorization", alone)
          .body(Map.of("mode", "PHASE"))
          .when()
          .post("/projects/api/work/" + ticketId + "/dispatch")
          .then()
          .statusCode(403)
          .body("message", containsString("only beside qits:desk"));
    }
    // The desk's token: past this refusal, to the desk's own (no claim here, so another project's).
    given()
        .contentType(ContentType.JSON)
        .header(
            "Authorization",
            ContractBearers.caller("desk", "qits:agent", "qits:desk", "qits:desk-admin"))
        .body(Map.of("mode", "PHASE", "rule", "backlog-order"))
        .when()
        .post("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(403)
        .body("message", equalTo(EntityDispatch.DESK_OTHER_PROJECT));
    assertTrue(dispatch.calls().isEmpty());
    assertEquals("REPORTED", statusOf(Archetype.TICKET, ticketId));
  }

  /**
   * A refine press onto an item whose refinement room is open is a 409 (qits-3459), and its read
   * says it is not dispatchable; the room stays open past REFINED, and a press there is not refused
   * for it. Discarding the room lets the refine press through.
   */
  @Test
  public void anOpenRoomRefusesTheRefinePress() {
    String projectId = createProject("Dispatch Room");
    String ticketId = createTicket(projectId, "Being refined");
    String epicId = createEpic(projectId, "Being planned");
    long ticketRoom = openRoom(projectId, ticketId);
    openRoom(projectId, epicId);

    pressRefused(ticketId, "PHASE", "has a refinement room open (refinement " + ticketRoom + ")");
    pressRefused(ticketId, "FLOW", "two authors on one draft");
    pressRefusedForAMachine(epicId, "PHASE", "has a refinement room open");
    assertFalse(dispatchableOf(ticketId));
    assertFalse(dispatchableOf(epicId));
    assertTrue(dispatch.calls().isEmpty(), "no refused press stood a workspace up");
    assertNull(preApprovedByOf(ticketId), "a refused FLOW press pre-approved nothing");

    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    assertTrue(dispatchableOf(ticketId), "the room refuses the refine phase only");
    assertEquals("implement", press(ticketId, "PHASE"));

    QuarkusTransaction.requiringNew().run(() -> rooms.deleteById(roomIds.remove(1)));
    assertTrue(dispatchableOf(epicId));
    assertEquals("refine", press(epicId, "PHASE"));
  }

  /** A refinement room on {@code entityId}, as its open leaves the row; deleted after the test. */
  private long openRoom(String projectId, String entityId) {
    long id =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  var room = new eu.wohlben.qits.projects.entity.Refinement();
                  room.entityId = entityId;
                  room.projectId = projectId;
                  room.repositoryId = "wrap-" + entityId;
                  room.label = "refining-" + entityId;
                  room.createdAt = java.time.Instant.now();
                  rooms.persist(room);
                  return room.id;
                });
    roomIds.add(id);
    return id;
  }

  /** An agent's bearer bound to {@code projectId}, as qits-idp commissions one. */
  private String agentOf(String projectId) {
    String bearer = "Bearer agent-of-" + projectId;
    bearers.grant(
        bearer,
        "agent-of-" + projectId,
        Map.of("context_kind", "agent", "project", projectId, "groups", List.of("qits:agent")),
        "qits:agent");
    return bearer;
  }

  // ---- the assignee is the dispatched agent (qits-887) ---------------------------------------

  /** Who the dispatch path itself reads as the row's assignee, fresh. */
  private String assigneeOf(String entityId) {
    return dispatchEntities.fresh(entityId).assignee;
  }

  /**
   * <b>A person's press writes the agent onto the row</b>, for an epic as for a ticket and at every
   * phase: the identity qits-workspaces names, never the person who pressed. The answer carries it,
   * the entity reads it back, and the thread's comment names it.
   */
  @Test
  public void aPersonsPressMakesTheDispatchedAgentTheAssignee() {
    String projectId = createProject("Dispatch Assignee");
    String ticketId = createTicket(projectId, "Assigned ticket");
    String epicId = createEpic(projectId, "Assigned epic");

    asAdmin("mallory")
        .body(Map.of("mode", "PHASE"))
        .when()
        .post("/projects/api/work/" + epicId + "/dispatch")
        .then()
        .statusCode(200)
        .body("dispatch.assignee", equalTo(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT));
    assertEquals(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT, assigneeOf(epicId));
    asAdmin("dana")
        .when()
        .get("/projects/api/work/" + epicId)
        .then()
        .statusCode(200)
        .body("assignee", equalTo(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT));
    assertTrue(
        threadOf(epicId).get(0).contains("Assignee: `" + RecordingWorkspaceAgentDispatch.DEFAULT_AGENT + "`"),
        threadOf(epicId).toString());

    // Every press writes it, whatever the phase: a later one onto another agent replaces it.
    press(ticketId, "PHASE");
    assertEquals(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT, assigneeOf(ticketId));
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    dispatch.willAnswer(
        new WorkspaceAgentDispatch.Dispatch("agent-52", 52L, null, false, "SCHEDULED", "ws-agent-52"));
    assertEquals("implement", press(ticketId, "PHASE"));
    assertEquals("ws-agent-52", assigneeOf(ticketId), "the implement press's agent, not mallory");
  }

  /**
   * <b>No identity, the agent id instead</b>: a fresh agent may answer before it is commissioned,
   * so the field says which agent is on it rather than nothing.
   */
  @Test
  public void aDispatchNamingNoIdentityFallsBackToTheAgentId() {
    String projectId = createProject("Dispatch Assignee Fallback");
    String epicId = createEpic(projectId, "Uncommissioned");
    dispatch.willAnswer(
        new WorkspaceAgentDispatch.Dispatch("agent-77", 77L, null, true, "SCHEDULED", null));

    press(epicId, "FLOW");

    assertEquals("agent agent-77", assigneeOf(epicId));
    assertTrue(
        threadOf(epicId).get(0).contains("Assignee: `agent agent-77`"), threadOf(epicId).toString());
  }

  /** <b>A refused press writes nothing</b>, and neither does one whose far side failed. */
  @Test
  public void aRefusedOrFailedPressLeavesTheAssigneeAsItWas() {
    String projectId = createProject("Dispatch Assignee Refused");
    String ticketId = createTicket(projectId, "Hold still");
    press(ticketId, "PHASE");
    transitionTicket(ticketId, "REFINED");
    dispatch.willAnswer(
        new WorkspaceAgentDispatch.Dispatch("agent-88", 88L, null, true, "SCHEDULED", "ws-agent-88"));

    pressRefused(ticketId, "PHASE", "waits for a person to schedule it");
    assertEquals(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT, assigneeOf(ticketId));

    transitionTicket(ticketId, "READY_FOR_DEV");
    dispatch.willFailWith(
        new eu.wohlben.qits.projects.error.DomainException(502, "qits-workspaces is down"));
    asAdmin("mallory")
        .body(Map.of("mode", "FLOW"))
        .when()
        .post("/projects/api/work/" + ticketId + "/dispatch")
        .then()
        .statusCode(502);
    assertEquals(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT, assigneeOf(ticketId));
  }

  // ---- an assignee a person wrote is their claim (qits-2259) -----------------------------------

  /** A JSON merge patch of {@code entityId} by a person, answered 200. */
  private void patch(String entityId, String json) {
    asAdmin("dana")
        .body(json)
        .when()
        .patch("/projects/api/work/" + entityId)
        .then()
        .statusCode(200);
  }

  private boolean dispatchableOf(String entityId) {
    return asAdmin("mallory")
        .when()
        .get("/projects/api/work/" + entityId + "/dispatch")
        .then()
        .statusCode(200)
        .extract()
        .path("state.dispatchable");
  }

  private String statusOf(String entityId) {
    return dispatchEntities.fresh(entityId).status;
  }

  /**
   * <b>A claimed READY_FOR_DEV ticket refuses the press</b>, naming the assignee and saying how to
   * hand it over; nothing moves (it stays READY_FOR_DEV, not IMPLEMENTING), nothing is dispatched,
   * and the claim is not overwritten by an agent. The read says it is not dispatchable.
   */
  @Test
  public void aClaimedTicketRefusesThePressAndReadsNotDispatchable() {
    String projectId = createProject("Dispatch Claimed");
    String ticketId = createTicket(projectId, "Dana has it");
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    patch(ticketId, "{\"assignee\": \"dana\"}");

    assertFalse(dispatchableOf(ticketId), "a person's claim is not dispatchable");
    pressRefused(ticketId, "FLOW", "is assigned to `dana`");
    pressRefused(ticketId, "PHASE", "Clear its assignee to hand it to an agent");
    pressRefusedForAMachine(ticketId, "FLOW", "is assigned to `dana`");

    assertEquals("READY_FOR_DEV", statusOf(ticketId), "a refused press moves nothing");
    assertEquals("dana", assigneeOf(ticketId), "and writes no agent over the claim");
    assertTrue(dispatch.calls().isEmpty(), "no agent was asked for");
  }

  /**
   * <b>A person's FLOW press at REFINED is refused on a claimed item before it schedules</b>: the
   * scheduling is the press, and a refused press moves nothing, so the ticket stays REFINED.
   */
  @Test
  public void aClaimedRefinedTicketIsNotScheduledByAPersonsFlowPress() {
    String projectId = createProject("Dispatch Claimed Refined");
    String ticketId = createTicket(projectId, "Dana plans it");
    transitionTicket(ticketId, "REFINED");
    patch(ticketId, "{\"assignee\": \"dana\"}");

    assertFalse(dispatchableOf(ticketId));
    pressRefused(ticketId, "FLOW", "is assigned to `dana`");

    assertEquals("REFINED", statusOf(ticketId), "the scheduling did not happen");
    assertNull(preApprovedByOf(ticketId));
    assertTrue(dispatch.calls().isEmpty());
  }

  /** <b>Clearing the assignee hands it to an agent</b>: dispatchable again, and the press goes. */
  @Test
  public void clearingTheAssigneeMakesAClaimedTicketDispatchable() {
    String projectId = createProject("Dispatch Claim Cleared");
    String ticketId = createTicket(projectId, "Dana lets go");
    patch(ticketId, "{\"assignee\": \"dana\"}");
    assertFalse(dispatchableOf(ticketId));

    patch(ticketId, "{\"assignee\": null}");

    assertTrue(dispatchableOf(ticketId));
    assertEquals("refine", press(ticketId, "PHASE"));
    assertEquals(RecordingWorkspaceAgentDispatch.DEFAULT_AGENT, assigneeOf(ticketId));
  }

  /**
   * <b>The assignee a dispatch wrote is no claim</b>: the next phase's press (a re-press at
   * IMPLEMENTING) still resumes it — and so does one after a save restating that same assignee,
   * which the SPA sends with every edit. A different assignee written then is a claim.
   */
  @Test
  public void anAssigneeADispatchWroteStillResumesEvenWhenASaveRestatesIt() {
    String projectId = createProject("Dispatch Agent Assignee");
    String ticketId = createTicket(projectId, "The agent has it");
    transitionTicket(ticketId, "REFINED");
    transitionTicket(ticketId, "READY_FOR_DEV");
    dispatch.willAnswer(
        new WorkspaceAgentDispatch.Dispatch("agent-61", 61L, null, true, "SCHEDULED", "claude"));
    assertEquals("implement", press(ticketId, "PHASE"));
    assertEquals("IMPLEMENTING", statusOf(ticketId));
    assertEquals("claude", assigneeOf(ticketId));

    assertTrue(dispatchableOf(ticketId), "the agent's own assignee is not a claim");
    assertEquals("implement", press(ticketId, "PHASE"), "the re-press resumes implement");

    patch(ticketId, "{\"title\": \"The agent has it, retitled\", \"assignee\": \"claude\"}");
    assertTrue(dispatchableOf(ticketId), "restating the agent's assignee claims nothing");
    assertEquals("implement", press(ticketId, "FLOW"));

    patch(ticketId, "{\"assignee\": \"dana\"}");
    assertFalse(dispatchableOf(ticketId), "a different assignee is a person's claim");
    pressRefused(ticketId, "FLOW", "is assigned to `dana`");
  }

  /** {@code <project-slug>-<number>}, read back from the two rows rather than trusted. */
  private String qualifiedIdOf(String projectId, String entityId) {
    String slug = QuarkusTransaction.requiringNew().call(() -> projects.get(projectId).slug);
    return slug + "-" + dispatchEntities.fresh(entityId).number;
  }
}
