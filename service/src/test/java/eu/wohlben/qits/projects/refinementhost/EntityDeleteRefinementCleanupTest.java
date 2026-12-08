package eu.wohlben.qits.projects.refinementhost;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.entities.api.PersonGateIdpTenant;
import eu.wohlben.qits.projects.api.ProjectController;
import eu.wohlben.qits.projects.api.ProjectRequests;
import eu.wohlben.qits.projects.contracts.ContractBearers;
import eu.wohlben.qits.projects.persistence.RefinementRepository;
import eu.wohlben.qits.projects.security.FakeSessionIntrospection;
import eu.wohlben.qits.projects.security.PersonCheck;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A refinement room does not outlive its work entity (qits-3219). The room's row is keyed by the
 * entity id with no foreign key, and every entity-addressed refinement door resolves the entity
 * first — so a room left behind by a delete answered 404 everywhere and could be neither stopped nor
 * discarded. The delete door now discards the room first, after its own refusals; the {@link
 * OrphanedRefinementSweep} clears what earlier deletes left.
 *
 * <p>An orphan is made here the way it happened in production: a room whose {@code entity_id} names
 * no entity any more (the row is repointed rather than the entity deleted behind the door's back).
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
@WithTestResource(PersonGateIdpTenant.class)
class EntityDeleteRefinementCleanupTest {

  @Inject RefinementRepository rows;

  @Inject OrphanedRefinementSweep sweep;

  // ---- fixtures ------------------------------------------------------------------------------

  private static RequestSpecification person() {
    return given()
        .header("Authorization", ContractBearers.caller("ada", "qits:admin"))
        .cookie(PersonCheck.SESSION_COOKIE, FakeSessionIntrospection.admin("ada"))
        .contentType(ContentType.JSON);
  }

  /** The project's delivery desk, its token as this service commissions it. */
  private static RequestSpecification desk(String projectId) {
    String subject = "desk-of-" + projectId;
    String token =
        MockIdp.attach()
            .token()
            .subject(subject)
            .audience("qits-platform")
            .groups("qits:agent", "qits:desk", "clients/" + subject)
            .claim("context_kind", "desk-delivery")
            .claim("project", projectId)
            .mint();
    return given().header("Authorization", "Bearer " + token).contentType(ContentType.JSON);
  }

  private static String project(String name) {
    return person()
        .body(new ProjectController.CreateProjectRequest(name, null, null, null, ProjectRequests.DNS))
        .when()
        .post("/projects/api/projects")
        .then()
        .statusCode(200)
        .extract()
        .path("project.id");
  }

  private static String epic(String projectId) {
    return person()
        .body(
            Map.of(
                "archetype", "EPIC",
                "project", projectId,
                "title", "Refined then deleted",
                "acceptanceCriteria", List.of("It is planned.")))
        .when()
        .post("/projects/api/work")
        .then()
        .statusCode(201)
        .extract()
        .path("id");
  }

  private static String ticket(String projectId) {
    return person()
        .body(
            Map.of(
                "archetype", "TICKET",
                "project", projectId,
                "title", "Filed then deleted",
                "ticketType", "BUG",
                "impetus", "it occurs",
                "acceptanceCriteria", List.of("It no longer occurs.")))
        .when()
        .post("/projects/api/work")
        .then()
        .statusCode(201)
        .extract()
        .path("id");
  }

  private static long open(String entityId) {
    Number id =
        person()
            .body(Map.of())
            .when()
            .post("/projects/api/work/" + entityId + "/refinement")
            .then()
            .statusCode(200)
            .extract()
            .path("refinement.id");
    return id.longValue();
  }

  private boolean exists(long roomId) {
    return QuarkusTransaction.requiringNew().call(() -> rows.findByIdOptional(roomId).isPresent());
  }

  /** Repoints the room at an entity id nothing holds — what a delete before qits-3219 left. */
  private void orphan(long roomId, String projectId) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var row = rows.findById(roomId);
              row.entityId = UUID.randomUUID().toString();
              if (projectId != null) {
                row.projectId = projectId;
              }
            });
  }

  // ---- the delete door -----------------------------------------------------------------------

  @Test
  void deletingAnEpicDiscardsItsRoom() {
    String projectId = project("Delete discards epic room");
    String epic = epic(projectId);
    long room = open(epic);

    person().when().delete("/projects/api/work/" + epic).then().statusCode(200);

    assertFalse(exists(room));
  }

  @Test
  void theDeskDeletingATicketDiscardsItsRoom() {
    String projectId = project("Desk delete discards ticket room");
    String ticket = ticket(projectId);
    long room = open(ticket);

    desk(projectId).when().delete("/projects/api/work/" + ticket).then().statusCode(200);

    assertFalse(exists(room));
  }

  @Test
  void aRefusedDeleteLeavesTheRoom() {
    String projectId = project("Refused delete keeps room");
    String otherId = project("Refused delete other desk");
    String epic = epic(projectId);
    long room = open(epic);

    desk(otherId).when().delete("/projects/api/work/" + epic).then().statusCode(403);

    assertTrue(exists(room));
    person().when().get("/projects/api/work/" + epic).then().statusCode(200);
  }

  // ---- the bulk transition and the PUT (qits-3441) -------------------------------------------

  /** The ticket {@link #ticket} files, restated whole at {@code status}. */
  private static Map<String, Object> ticketAt(String status) {
    Map<String, Object> row = new java.util.LinkedHashMap<>();
    row.put("archetype", "TICKET");
    row.put("title", "Filed then deleted");
    row.put("impetus", "it occurs");
    row.put("ticketType", "BUG");
    row.put("acceptanceCriteria", List.of("It no longer occurs."));
    row.put("status", status);
    if (status.equals("DROPPED")) {
      row.put("outcome", "WONT_DO");
    }
    row.put("membership", java.util.Collections.singletonMap("parent", null));
    return row;
  }

  @Test
  void theBulkTransitionResolvingATicketDiscardsItsRoom() {
    String projectId = project("Bulk drop discards ticket room");
    String ticket = ticket(projectId);
    long room = open(ticket);

    person()
        .body(Map.of(ticket, ticketAt("DROPPED")))
        .when()
        .post("/projects/api/work/transition")
        .then()
        .statusCode(200);

    assertFalse(exists(room));
  }

  @Test
  void thePutResolvingATicketDiscardsItsRoom() {
    String projectId = project("PUT drop discards ticket room");
    String ticket = ticket(projectId);
    long room = open(ticket);

    person()
        .body(ticketAt("DROPPED"))
        .when()
        .put("/projects/api/work/" + ticket)
        .then()
        .statusCode(200);

    assertFalse(exists(room));
  }

  @Test
  void aBulkTransitionThatResolvesNothingOrIsRefusedLeavesTheRoom() {
    String projectId = project("Bulk reshape keeps room");
    String ticket = ticket(projectId);
    long room = open(ticket);

    person()
        .body(Map.of(ticket, ticketAt("REPORTED")))
        .when()
        .post("/projects/api/work/transition")
        .then()
        .statusCode(200);
    person()
        .body(Map.of(ticket, ticketAt("DONE")))
        .when()
        .post("/projects/api/work/transition")
        .then()
        .statusCode(409);

    assertTrue(exists(room));
  }

  // ---- the sweep -----------------------------------------------------------------------------

  @Test
  void theSweepDiscardsARoomWhoseEntityIsGoneAndKeepsTheRest() {
    String projectId = project("Sweep orphan");
    long orphaned = open(epic(projectId));
    long kept = open(epic(projectId));
    orphan(orphaned, null);

    sweep.sweep();

    assertFalse(exists(orphaned));
    assertTrue(exists(kept));
  }

  @Test
  void theSweepLeavesAnOrphanOfAProjectHoldingNoEntityAtAll() {
    String projectId = project("Sweep source");
    String empty = project("Sweep empty project");
    long room = open(epic(projectId));
    orphan(room, empty);

    sweep.sweep();

    assertTrue(exists(room));
    QuarkusTransaction.requiringNew().run(() -> rows.deleteById(room));
  }
}
